package com.actionmental.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.actionmental.core.action.ActionResult
import com.actionmental.core.http.ResponsePage
import com.actionmental.platform.HttpReply
import com.actionmental.ui.components.AmSegmented
import com.actionmental.ui.components.combinedClickableCompat
import com.actionmental.ui.i18n.Text
import com.actionmental.ui.i18n.localize
import com.actionmental.ui.theme.AmShape
import com.actionmental.ui.theme.AmSpace
import com.actionmental.ui.theme.AmType
import com.actionmental.ui.theme.amColors
import kotlinx.serialization.json.JsonElement
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import androidx.compose.material3.Text as RawText

/** 结论一行：成败带图形标记不只靠颜色，状态码与耗时等宽。 */
@Composable
fun ResponseStatus(result: ActionResult, modifier: Modifier = Modifier) {
    val c = amColors
    val ok = result.succeeded
    val tone = if (ok) c.ok else c.accent
    Row(modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
        Icon(if (ok) Icons.Filled.Check else Icons.Filled.ErrorOutline, null, tint = tone, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        when (result) {
            is ActionResult.Ok -> RawText(result.detail, style = AmType.data, color = c.inkMid)
            is ActionResult.Failed -> Text(result.message, style = AmType.secondary, color = tone)
        }
    }
}

/**
 * 响应的正文，结果页与编辑器的「测试请求」共用：图片直接显示，JSON 排成结构（可切原文），其余是文本。
 * 接口的原话一律不过界面翻译。
 */
@Composable
fun ResponseBody(reply: HttpReply, wide: Boolean, modifier: Modifier = Modifier) {
    val c = amColors
    val output = reply.result.output
    val image = remember(reply) { reply.image?.let(::decode) }
    when {
        image != null -> Image(
            image,
            contentDescription = localize("响应图片"),
            contentScale = ContentScale.Fit,
            modifier = modifier.padding(AmSpace.s3),
        )
        output == null -> Text(
            "没有可显示的响应内容",
            style = AmType.secondary,
            color = c.inkMuted,
            modifier = modifier.padding(AmSpace.s3),
        )
        else -> {
            val root = remember(output) { ResponsePage.parse(output) }
            if (root == null) RawBlock(output, modifier) else JsonView(root, wide, modifier)
        }
    }
}

/** 大图按 2048 像素的长边降采样：只是给人看一眼，不必按原始分辨率占内存。 */
private fun decode(bytes: ByteArray) = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}.getOrNull()

@Composable
private fun JsonView(root: JsonElement, wide: Boolean, modifier: Modifier) {
    val c = amColors
    // 点进嵌套结构是同一种页面；返回键一层层退出来
    val trail = remember(root) { mutableStateListOf<Pair<String, JsonElement>>() }
    val current = trail.lastOrNull()?.second ?: root
    val page = remember(current) { ResponsePage.of(current) }
    var raw by remember { mutableStateOf(false) }
    BackHandler(trail.isNotEmpty()) { trail.removeAt(trail.lastIndex) }

    Column(modifier) {
        if (trail.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = AmSpace.rowMin)
                    .clickable(onClickLabel = localize("返回上一层")) { trail.removeAt(trail.lastIndex) }
                    .padding(horizontal = AmSpace.s3),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = c.inkMid, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(AmSpace.s1))
                RawText(
                    trail.joinToString(" › ") { it.first },
                    style = AmType.body,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
            }
        }
        AmSegmented(
            listOf("结构", "原文"),
            if (raw) 1 else 0,
            Modifier.padding(horizontal = AmSpace.s3, vertical = AmSpace.s1),
        ) { raw = it == 1 }
        if (raw) {
            RawBlock(remember(current) { ResponsePage.pretty(current) }, Modifier.weight(1f))
        } else {
            PageView(page, wide, Modifier.weight(1f)) { name, element -> trail += name to element }
        }
    }
}

@Composable
private fun RawBlock(text: String, modifier: Modifier) {
    SelectionContainer(modifier) {
        RawText(
            text,
            style = AmType.data,
            color = amColors.inkMid,
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
                .padding(AmSpace.s3),
        )
    }
}

/** 窄屏一列到底；宽屏且有列表时分两栏，字段在左、列表在右，各滚各的。 */
@Composable
private fun PageView(page: ResponsePage, wide: Boolean, modifier: Modifier, open: (String, JsonElement) -> Unit) {
    var allFacts by remember(page) { mutableStateOf(false) }
    val padding = PaddingValues(start = AmSpace.s3, end = AmSpace.s3, bottom = AmSpace.s3)
    val head: LazyListScope.() -> Unit = { head(page, allFacts, { allFacts = !allFacts }, open) }
    val list = page.list
    if (wide && list != null) {
        Row(modifier) {
            LazyColumn(Modifier.width(280.dp).fillMaxHeight(), contentPadding = padding) { head() }
            VerticalDivider(color = amColors.line)
            LazyColumn(Modifier.weight(1f).fillMaxHeight(), contentPadding = padding) { rows(list, open) }
        }
    } else {
        LazyColumn(modifier.fillMaxWidth(), contentPadding = padding) {
            head()
            list?.let { rows(it, open) }
        }
    }
}

private fun LazyListScope.head(
    page: ResponsePage,
    allFacts: Boolean,
    toggleFacts: () -> Unit,
    open: (String, JsonElement) -> Unit,
) {
    val lead = page.facts.take(page.lead)
    val rest = page.facts.drop(page.lead)
    lead.firstOrNull()?.let { first -> item { Hero(first) } }
    items(lead.drop(1)) { FactRow(it) }
    page.text?.let { text ->
        item {
            SelectionContainer {
                RawText(
                    text,
                    style = AmType.body.copy(fontWeight = FontWeight.Normal, lineHeight = 22.sp),
                    color = amColors.ink,
                    modifier = Modifier.padding(vertical = AmSpace.s1),
                )
            }
        }
    }
    // 有结论时其余字段先收着：多半是状态码这类信封字段
    val folded = page.lead > 0 || page.text != null
    if (folded && rest.isNotEmpty()) {
        item { Disclosure(if (allFacts) "收起其余字段" else "其余字段", rest.size.takeIf { !allFacts }, onClick = toggleFacts) }
    }
    if (!folded || allFacts) items(rest) { FactRow(it) }
    items(page.more) { branch ->
        Disclosure(branch.key, branch.element.size, chevron = true) { open(branch.key, branch.element) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun LazyListScope.rows(list: ResponsePage.RowList, open: (String, JsonElement) -> Unit) {
    item {
        RawText(
            listOf(list.key, "× " + list.rows.size).filter { it.isNotEmpty() }.joinToString(" "),
            style = AmType.label,
            color = amColors.inkMuted,
            modifier = Modifier.padding(top = AmSpace.s2, bottom = 4.dp).semantics { heading() },
        )
    }
    if (!list.timed) {
        items(list.rows) { row -> RowItem(row, timed = false, newest = false) { open(row.title, it) } }
        return
    }
    val newest = list.rows.firstOrNull()
    list.rows.groupBy { it.time?.toLocalDate() }.forEach { (day, rows) ->
        stickyHeader {
            RawText(
                day?.let(::dayLabel).orEmpty(),
                style = AmType.label,
                color = amColors.inkMuted,
                modifier = Modifier.fillMaxWidth().background(amColors.surface).padding(top = AmSpace.s1, bottom = 4.dp),
            )
        }
        items(rows) { row -> RowItem(row, timed = true, newest = row === newest) { open(row.title, it) } }
    }
}

private val DAY = DateTimeFormatter.ofPattern("MM-dd EEE")
private val DAY_WITH_YEAR = DateTimeFormatter.ofPattern("yyyy-MM-dd EEE")
private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")

private fun dayLabel(day: LocalDate): String =
    day.format(if (day.year == LocalDate.now().year) DAY else DAY_WITH_YEAR)

@Composable
private fun Hero(fact: ResponsePage.Fact) {
    val c = amColors
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxWidth()
            .combinedClickableCompat(onClick = { act(context, fact) }, onLongClick = { copy(context, fact) })
            .padding(vertical = AmSpace.s1),
    ) {
        RawText(fact.key, style = AmType.label, color = c.inkMuted)
        RawText(fact.value, style = AmType.pageTitle, color = c.ink)
    }
}

/** 轻点：网址就打开，其余复制；长按一律复制。 */
@Composable
private fun FactRow(fact: ResponsePage.Fact) {
    val c = amColors
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = AmSpace.rowMin)
            .combinedClickableCompat(onClick = { act(context, fact) }, onLongClick = { copy(context, fact) })
            .drawBehind { drawLine(c.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RawText(fact.key, style = AmType.secondary, color = c.inkMuted, modifier = Modifier.widthIn(max = 140.dp))
        Spacer(Modifier.width(AmSpace.s2))
        RawText(
            fact.value,
            style = AmType.data.copy(fontSize = 13.sp, lineHeight = 18.sp),
            color = if (fact.link) c.accentInk else c.ink,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun Disclosure(label: String, count: Int?, chevron: Boolean = false, onClick: () -> Unit) {
    val c = amColors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = AmSpace.rowMin)
            .clickable(onClick = onClick)
            .drawBehind { drawLine(c.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 键名是接口的原话，「其余字段」是界面的话：只有后者要翻译
        if (chevron) RawText(label, style = AmType.body, color = c.ink) else Text(label, style = AmType.body, color = c.inkMid)
        count?.let { RawText(" × $it", style = AmType.data, color = c.inkMuted) }
        Spacer(Modifier.weight(1f))
        if (chevron) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = c.inkFaint)
    }
}

/**
 * 列表的一行。有嵌套结构的点进去，没有的点开看其余字段。
 * 时间线的竖线与圆点画在整行背后，行多高线就多长；时间那一栏按字号算宽，放大字体时不折行。
 */
@Composable
private fun RowItem(row: ResponsePage.Row, timed: Boolean, newest: Boolean, open: (JsonElement) -> Unit) {
    val c = amColors
    var expanded by remember(row) { mutableStateOf(false) }
    val clock = with(LocalDensity.current) { 44.sp.toDp() }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = AmSpace.rowMin)
            .clip(RoundedCornerShape(AmShape.key))
            .clickable { row.child?.let(open) ?: run { expanded = !expanded } }
            .drawBehind {
                if (!timed) return@drawBehind
                val x = (clock + 12.dp).toPx()
                val dot = Offset(x, 16.dp.toPx())
                drawLine(c.line, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
                drawCircle(if (newest) c.ok else c.surface, 5.dp.toPx(), dot)
                if (!newest) drawCircle(c.inkFaint, 5.dp.toPx(), dot, style = Stroke(2.dp.toPx()))
            }
            .padding(vertical = 6.dp),
    ) {
        if (timed) {
            RawText(row.time?.format(CLOCK).orEmpty(), style = AmType.data, color = c.inkMid, modifier = Modifier.width(clock + 24.dp))
        }
        Column(Modifier.weight(1f)) {
            RawText(
                row.title.ifEmpty { row.extras.firstOrNull()?.value ?: "—" },
                style = AmType.body.copy(fontWeight = if (newest) FontWeight.SemiBold else FontWeight.Normal),
                color = c.ink,
            )
            if (expanded) row.extras.forEach {
                RawText(it.key + "  " + it.value, style = AmType.data, color = c.inkMuted)
            }
        }
        if (row.child != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = c.inkFaint)
    }
}

private fun copy(context: Context, fact: ResponsePage.Fact) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(fact.key, fact.value))
}

private fun act(context: Context, fact: ResponsePage.Fact) {
    if (!fact.link) return copy(context, fact)
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fact.value)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
