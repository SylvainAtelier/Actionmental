package com.actionmental.ui

import com.actionmental.core.translate.TranslationException
import com.actionmental.core.translate.TranslationFailure

/** Present only known, sanitized failures; never display server bodies or credential errors. */
fun translationFailureMessage(error: Throwable): String = when ((error as? TranslationException)?.kind) {
    TranslationFailure.MISSING_TOKEN -> "请先填写当前模型服务的 API Key"
    TranslationFailure.AUTH -> "API Key 无效或已失效，请重新填写"
    TranslationFailure.RATE_LIMIT -> "请求过于频繁，请稍后重试"
    TranslationFailure.TIMEOUT -> "连接超时，请重试"
    TranslationFailure.NETWORK -> "网络连接失败，请检查网络"
    TranslationFailure.INCOMPLETE -> "模型返回不完整，请重试"
    TranslationFailure.EMPTY_RESPONSE -> "模型未返回译文，请重试"
    TranslationFailure.INVALID_REQUEST -> "请求被拒绝，请检查模型、思考强度与语言预设"
    TranslationFailure.MODELS_UNSUPPORTED -> "该服务不提供模型列表，请直接填写模型名"
    TranslationFailure.RESPONSES_UNSUPPORTED -> "该地址不支持 Responses API，或模型不存在"
    else -> "模型服务暂不可用，请稍后重试"
}
