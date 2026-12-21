package com.actionmental.core.translate

import kotlinx.serialization.Serializable

/** One message of a question-and-answer conversation with the model. */
@Serializable
data class AskTurn(val fromUser: Boolean, val text: String)

/** A saved conversation; [id] is its creation time, so it also orders conversations started in one session. */
@Serializable
data class AskConversation(val id: Long, val turns: List<AskTurn>, val updatedAtMs: Long) {
    /** The first line of the opening question. */
    val title: String get() = turns.firstOrNull()?.text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(80).orEmpty()
}

/** A multi-turn question; [turns] alternate user/assistant and end with the user's question. */
data class AskRequest(val turns: List<AskTurn>, val model: String) {
    fun validate() {
        if (turns.size % 2 == 0 || turns.last().text.length > MAX_QUESTION || model.isBlank() || model.length > 128 ||
            model.any { it.isISOControl() } ||
            turns.withIndex().any { (i, turn) -> turn.text.isBlank() || turn.fromUser != (i % 2 == 0) }
        ) throw TranslationException(TranslationFailure.INVALID_REQUEST)
    }

    companion object {
        const val MAX_QUESTION = TranslationRequest.MAX_SOURCE
        /** Context budget in characters; the oldest exchanges are dropped first. */
        const val MAX_CONTEXT = 24_000
        const val SYSTEM = "You are a concise, accurate assistant. Answer in the language of the user's latest message. " +
            "Use Markdown where it helps: lists, code blocks and tables. Say so plainly when you are unsure."

        /**
         * The conversation sent for [question]: earlier turns trimmed from the oldest whole exchange,
         * so the request always starts with a user turn and fits [MAX_CONTEXT].
         */
        fun of(history: List<AskTurn>, question: String, model: String): AskRequest {
            var earlier = history
            while (earlier.isNotEmpty() && earlier.sumOf { it.text.length } + question.length > MAX_CONTEXT) {
                earlier = earlier.drop(2)
            }
            return AskRequest(earlier + AskTurn(true, question), model)
        }
    }
}
