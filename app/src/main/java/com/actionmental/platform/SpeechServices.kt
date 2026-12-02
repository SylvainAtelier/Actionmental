package com.actionmental.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope

/** A shortcut a spoken request matched; it only runs after the user confirms it. */
data class SpeechCommand(val shortcutId: String, val name: String, val combo: String)

/** Choices that outlive one session; tiny, so read on demand from one preferences file. */
class SpeechPreferences(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("speech", Context.MODE_PRIVATE)

    /** Deliver a transcript without a review step. */
    var autoDeliver: Boolean
        get() = prefs.getBoolean("auto_deliver", true)
        set(value) = prefs.edit { putBoolean("auto_deliver", value) }

    /** Tidy transcripts with the text model; off by default, since it is a second request. */
    var tidy: Boolean
        get() = prefs.getBoolean("tidy", false)
        set(value) = prefs.edit { putBoolean("tidy", value) }

    /** Dictation or command, so the page opens the way it was last used. */
    var commandMode: Boolean
        get() = prefs.getBoolean("command_mode", false)
        set(value) = prefs.edit { putBoolean("command_mode", value) }
}

/** What the speech page needs from the rest of the app; all of it outlives any one panel. */
class SpeechServices(
    val recognizer: MiniMaxSpeechRecognizer,
    val preferences: SpeechPreferences,
    val tidy: suspend (String) -> String?,
    val matchCommand: suspend (String) -> SpeechCommand?,
    val hasCommands: () -> Boolean,
    val scope: CoroutineScope,
    /** The speech shortcut's keys, named in the hints; null when none is bound. */
    val shortcutCombo: () -> String? = { null },
)

