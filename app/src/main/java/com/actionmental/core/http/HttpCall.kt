package com.actionmental.core.http

import com.actionmental.core.action.Action
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder

/** 一条 [Action.HttpRequest] 套上密钥之后真正发出去的样子。纯数据，便于校验与测试。 */
data class HttpCall(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: String?,
) {
    companion object {
        private const val MASK = "••••"

        /**
         * [input] 与 [clipboard] 代入占位符，按位置转义：网址与表单做 URL 编码，
         * JSON 请求体按字符串内容转义（引号由用户自己写在占位符两边），请求头去掉换行。
         */
        fun of(request: Action.HttpRequest, key: String?, input: String? = null, clipboard: String? = null): HttpCall {
            fun fill(text: String, escape: (String) -> String) = text
                .replace(Action.HttpRequest.INPUT, escape(input.orEmpty()))
                .replace(Action.HttpRequest.CLIPBOARD, escape(clipboard.orEmpty()))
            val type = request.contentType.lowercase()
            val headers = parseHeaders(fill(request.headers) { it.replace('\r', ' ').replace('\n', ' ') }).toMutableList()
            var url = fill(request.url.trim(), ::encode)
            if (key != null) when (request.auth) {
                Action.HttpRequest.Auth.NONE -> Unit
                Action.HttpRequest.Auth.BEARER -> headers += "Authorization" to "Bearer $key"
                Action.HttpRequest.Auth.HEADER -> headers += request.authName.trim() to key
                Action.HttpRequest.Auth.QUERY -> {
                    val pair = encode(request.authName.trim()) + "=" + encode(key)
                    val (base, fragment) = url.split('#', limit = 2).let { it[0] to it.getOrNull(1) }
                    url = base + (if ('?' in base) "&" else "?") + pair + (fragment?.let { "#$it" } ?: "")
                }
            }
            val body = request.body.takeIf { request.method.hasBody && it.isNotEmpty() }?.let { raw ->
                fill(raw) { value ->
                    when {
                        "json" in type -> JsonPrimitive(value).toString().removeSurrounding("\"")
                        "x-www-form-urlencoded" in type -> encode(value)
                        else -> value
                    }
                }
            }
            if (body != null && headers.none { it.first.equals("Content-Type", ignoreCase = true) }) {
                headers += "Content-Type" to request.contentType.ifBlank { Action.HttpRequest.JSON }
            }
            return HttpCall(request.method.name, url, headers, body)
        }

        /** 每行一条 `名称: 值`；空行与没有冒号的行跳过。 */
        fun parseHeaders(raw: String): List<Pair<String, String>> = raw.lines().mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) return@mapNotNull null
            val name = line.substring(0, colon).trim()
            if (name.isEmpty() || name.any { it.isWhitespace() }) null else name to line.substring(colon + 1).trim()
        }

        /** 配置里缺了什么，没有就是 null。表单与执行用同一条规则。 */
        fun problem(request: Action.HttpRequest): String? {
            val url = request.url.trim()
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                return "网址须以 http:// 或 https:// 开头"
            }
            if (request.host.isBlank()) return "网址缺少主机名"
            val needsName = request.auth == Action.HttpRequest.Auth.HEADER || request.auth == Action.HttpRequest.Auth.QUERY
            if (needsName && request.authName.isBlank()) return "请填写放密钥的名称"
            return null
        }

        /** 日志与提示里不出现密钥原文：异常信息有时会带上整条网址。 */
        fun redact(text: String, key: String?): String {
            if (key.isNullOrEmpty()) return text
            return text.replace(key, MASK).replace(encode(key), MASK)
        }

        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}
