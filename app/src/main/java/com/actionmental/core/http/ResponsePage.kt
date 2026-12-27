package com.actionmental.core.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 任意 JSON 排成一页：[facts] 是标量字段，[list] 是元素最多的数组，[text] 是唯一的长文本，
 * [more] 是其余数组（点进去是同一种页面）。只有一个键的对象、只有一个元素的数组直接穿透。
 *
 * 不认字段名：[lead] 个「有内容的」字段排在最前当结论，其余照离主列表的远近排。
 * 没被认出来的数据仍在 [facts] / [more] 里，不丢。
 */
class ResponsePage(
    val facts: List<Fact>,
    val lead: Int,
    val text: String?,
    val list: RowList?,
    val more: List<Branch>,
) {
    class Fact(val key: String, val value: String) {
        val link: Boolean get() = (value.startsWith("http://") || value.startsWith("https://")) && value.none { it.isWhitespace() }
    }

    class Branch(val key: String, val element: JsonArray)

    class RowList(val key: String, val timed: Boolean, val rows: List<Row>)

    /** [child] 非空时这一行里还有嵌套结构，可以点进去。 */
    class Row(val time: LocalDateTime?, val title: String, val extras: List<Fact>, val child: JsonElement?)

    /** 提示条上的几行结论；什么都认不出来就是 null。不含汉字，免得被界面翻译表改写。 */
    fun summary(): String? {
        val lines = buildList {
            text?.let { addAll(it.lines().filter(String::isNotBlank).take(2)) }
            val shown = if (lead > 0) lead else if (list == null && text == null) 3 else 0
            facts.take(shown).forEach { add(it.key + " " + it.value) }
            list?.let { rows ->
                val newest = rows.rows.firstOrNull()?.time?.takeIf { rows.timed }?.format(SHORT)
                add(listOfNotNull(rows.key.ifEmpty { null }, "× " + rows.rows.size, newest?.let { "· $it" }).joinToString(" "))
            }
        }
        return lines.joinToString("\n").ifBlank { null }
    }

    companion object {
        private val pretty = Json { prettyPrint = true }
        private val SHORT = DateTimeFormatter.ofPattern("MM-dd HH:mm")
        private val FULL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val TEMPORAL_KEY = Regex("time|date|timestamp|created|updated|_at$|At$", RegexOption.IGNORE_CASE)
        private const val TEXT_MIN = 200

        /** 只认对象与数组：单个数字或字符串也是合法 JSON，但那就是一段文本。 */
        fun parse(body: String): JsonElement? {
            val trimmed = body.trimStart()
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return null
            return runCatching { Json.parseToJsonElement(body) }.getOrNull()
        }

        fun pretty(element: JsonElement): String = pretty.encodeToString(JsonElement.serializer(), element)

        fun of(root: JsonElement): ResponsePage {
            val scalars = mutableListOf<Pair<List<String>, JsonPrimitive>>()
            val arrays = mutableListOf<Pair<List<String>, JsonArray>>()
            fun walk(element: JsonElement, path: List<String>) {
                when (element) {
                    is JsonNull -> Unit
                    is JsonPrimitive -> scalars += path to element
                    is JsonObject -> element.forEach { (key, value) -> walk(value, path + key) }
                    is JsonArray -> when (element.size) {
                        0 -> Unit
                        1 -> walk(element[0], path)
                        else -> arrays += path to element
                    }
                }
            }
            walk(root, emptyList())

            val main = arrays.maxByOrNull { it.second.size }
            val text = scalars.map { it.second }
                .filter { it.isString && (it.content.length >= TEXT_MIN || '\n' in it.content.trim()) }
                .maxByOrNull { it.content.length }
            val mainPath = main?.first.orEmpty()
            val ordered = scalars.filter { it.second !== text }
                .sortedWith(
                    compareByDescending<Pair<List<String>, JsonPrimitive>> { informative(it.second) }
                        .thenByDescending { (path, _) -> path.zip(mainPath).takeWhile { it.first == it.second }.size },
                )
            val facts = ordered.map { (path, value) -> fact(path.lastOrNull().orEmpty(), value) }
                .distinctBy { it.key to it.value }
            return ResponsePage(
                facts = facts,
                lead = minOf(2, ordered.count { informative(it.second) }),
                text = text?.content?.trim(),
                list = main?.let { rows(it.first.lastOrNull().orEmpty(), it.second) },
                more = arrays.filter { it !== main }.map { Branch(it.first.lastOrNull().orEmpty(), it.second) },
            )
        }

        /** 数字、布尔、状态码这类短值说明不了结果，不当结论。 */
        private fun informative(value: JsonPrimitive): Boolean =
            value.isString && value.content.isNotBlank() && value.content.toDoubleOrNull() == null &&
                value.content.lowercase() !in setOf("true", "false", "null", "ok")

        private fun fact(key: String, value: JsonPrimitive): Fact {
            val time = if (TEMPORAL_KEY.containsMatchIn(key)) epoch(value.content) else null
            return Fact(key, time?.format(FULL) ?: value.content)
        }

        private fun rows(key: String, array: JsonArray): RowList {
            val objects = array.filterIsInstance<JsonObject>()
            val keys = objects.flatMap { it.keys }.distinct()
            fun cell(row: JsonObject, column: String): String? =
                (row[column] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            val complete = objects.size == array.size
            val timeKey = keys.firstOrNull { column -> complete && objects.all { cell(it, column)?.let(::dateTime) != null } }
                ?: keys.firstOrNull { column ->
                    complete && TEMPORAL_KEY.containsMatchIn(column) && objects.all { cell(it, column)?.let(::epoch) != null }
                }
            val titleKey = keys.filter { it != timeKey }
                .maxByOrNull { column -> objects.sumOf { row -> cell(row, column)?.takeIf { it.toDoubleOrNull() == null }?.length ?: 0 } }
            // 和正文逐行相同的列是重复信息（StatusDescription 之于 Details）
            val repeats = keys.filter { column ->
                column != titleKey && titleKey != null && objects.all { cell(it, column) == cell(it, titleKey) }
            }
            val rows = array.map { item ->
                when (item) {
                    is JsonObject -> Row(
                        time = timeKey?.let { cell(item, it) }?.let { dateTime(it) ?: epoch(it) },
                        title = titleKey?.let { cell(item, it) }.orEmpty(),
                        extras = keys.filter { it != titleKey && it !in repeats }
                            .mapNotNull { column -> cell(item, column)?.let { Fact(column, it) } },
                        child = item.takeIf { row -> row.values.any { it is JsonObject || (it is JsonArray && it.isNotEmpty()) } },
                    )
                    is JsonArray -> Row(null, "× " + item.size, emptyList(), item)
                    else -> Row(null, (item as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty(), emptyList(), null)
                }
            }
            val timed = timeKey != null
            return RowList(key, timed, if (timed) rows.sortedByDescending { it.time } else rows)
        }

        private fun dateTime(raw: String): LocalDateTime? {
            val text = raw.trim()
            if (text.length < 10 || !text[0].isDigit() || text.all(Char::isDigit)) return null
            val iso = text.replace('/', '-').replaceFirst(' ', 'T')
            return runCatching { LocalDateTime.parse(iso) }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime() }.getOrNull()
                ?: runCatching { LocalDate.parse(iso).atStartOfDay() }.getOrNull()
        }

        /** 10 位秒或 13 位毫秒。只在列名像时间时才用：光看数字分不清它和一个编号。 */
        private fun epoch(raw: String): LocalDateTime? {
            if (raw.length != 10 && raw.length != 13) return null
            val number = raw.toLongOrNull() ?: return null
            val instant = if (raw.length == 10) Instant.ofEpochSecond(number) else Instant.ofEpochMilli(number)
            return LocalDateTime.ofInstant(instant, ZoneId.systemDefault())
        }
    }
}
