package com.actionmental.core.translate

import java.net.URI
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.contentOrNull

/** Reasoning depth sent with every request; a service without one omits the parameter, which some models reject. */
@Serializable
enum class ReasoningEffort(val wire: String, val label: String) {
    @SerialName("none") NONE("none", "不思考"),
    @SerialName("low") LOW("low", "轻度"),
    @SerialName("medium") MEDIUM("medium", "中度"),
    @SerialName("high") HIGH("high", "深度"),
}

/** One endpoint speaking the OpenAI Responses API with one model. The key lives in SecretStore, never here. */
@Serializable
data class ModelService(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    /** Everything before `/responses` and `/models`, without a trailing slash. */
    val baseUrl: String,
    val model: String,
    val effort: ReasoningEffort? = null,
) {
    /** For one line of text; the separator is not " · ", which translated copy splits on. */
    val label: String get() = if (name == model) name else "$name / $model"
    val builtIn: Boolean get() = id == MINIMAX_ID
    val secretKey: String get() = "translation.$id"

    /** A saved key belongs to this origin and must not follow the service to another one. */
    val origin: String get() = runCatching {
        URI(baseUrl).let { "${it.scheme}://${it.authority}".lowercase() }
    }.getOrDefault(baseUrl)

    val validAddress: Boolean get() = baseUrl.length <= 512 && runCatching {
        URI(baseUrl).let {
            it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() &&
                it.userInfo == null && it.query == null && it.fragment == null
        }
    }.getOrDefault(false)

    val valid: Boolean get() = name.isNotBlank() && name.length <= 40 && validAddress && validModel(model)

    companion object {
        /** Stable: it names the stored key, which speech to text also falls back to. */
        const val MINIMAX_ID = "minimax-cn"
        val MINIMAX = ModelService(MINIMAX_ID, "MiniMax", "https://api.minimaxi.com/v1", "MiniMax-M3.1-Flash", ReasoningEffort.LOW)

        fun validModel(model: String): Boolean =
            model.isNotBlank() && model.length <= 128 && model.none { it.isWhitespace() || it.isISOControl() }

        fun validKey(key: String): Boolean = key.length in 1..8192 && key.all { it.code in 33..126 }

        /** Accepts what providers print in their docs, including the full request URL. */
        fun cleanAddress(raw: String): String = raw.trim().trimEnd('/').removeSuffix("/responses").trimEnd('/')
    }
}

/** Settings saved before services existed held only a MiniMax model name. */
object TranslationSettingsSerializer : JsonTransformingSerializer<TranslationSettings>(TranslationSettings.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        val saved = element as? JsonObject ?: return element
        val model = (saved["model"] as? JsonPrimitive)?.contentOrNull
        // The M2 family is retired; those fall through to the default service.
        if ("services" in saved || model == null || !ModelService.validModel(model) || model.startsWith("MiniMax-M2")) return element
        val service = ModelService.MINIMAX.copy(model = model,
            // M3 has no reasoning depth and stays off when the parameter is omitted.
            effort = ModelService.MINIMAX.effort.takeIf { model != "MiniMax-M3" })
        return JsonObject(saved + ("services" to JsonArray(
            listOf(Json.encodeToJsonElement(ModelService.serializer(), service)))))
    }
}
