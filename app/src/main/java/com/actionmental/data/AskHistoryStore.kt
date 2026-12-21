package com.actionmental.data

import android.content.Context
import com.actionmental.core.translate.AskConversation
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Q&A conversations, newest first, kept on this device only: noBackupFilesDir is excluded from
 * cloud backup and device transfer, like the translation history.
 */
class AskHistoryStore internal constructor(private val file: File) {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, "ask_history.json"))

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    private data class Snapshot(val conversations: List<AskConversation> = emptyList())

    suspend fun recent(): List<AskConversation> = withContext(Dispatchers.IO) { mutex.withLock { load() } }

    /** Inserts or replaces by id and moves it to the top. */
    suspend fun save(conversation: AskConversation): Unit = withContext(Dispatchers.IO) {
        require(conversation.turns.isNotEmpty()) { "Only conversations with turns are saved" }
        mutex.withLock { write(listOf(conversation) + load().filterNot { it.id == conversation.id }) }
    }

    suspend fun delete(id: Long): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = load()
            val next = previous.filterNot { it.id == id }
            if (next.size != previous.size) write(next)
        }
    }

    suspend fun clear(): Unit = withContext(Dispatchers.IO) { mutex.withLock { if (load().isNotEmpty()) write(emptyList()) } }

    // Malformed history fails loudly instead of being silently replaced by an empty one.
    private fun load(): List<AskConversation> =
        if (file.exists()) json.decodeFromString(Snapshot.serializer(), file.readText(Charsets.UTF_8)).conversations else emptyList()

    private fun write(conversations: List<AskConversation>) =
        file.writeAtomically(json.encodeToString(Snapshot.serializer(), Snapshot(conversations.take(MAX_CONVERSATIONS))))

    private companion object {
        const val MAX_CONVERSATIONS = 30
    }
}
