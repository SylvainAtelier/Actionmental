package com.actionmental

import com.actionmental.core.translate.AskConversation
import com.actionmental.core.translate.AskTurn
import com.actionmental.data.AskHistoryStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AskHistoryStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun conversation(id: Long, vararg texts: String) =
        AskConversation(id, texts.mapIndexed { i, text -> AskTurn(i % 2 == 0, text) }, id)

    @Test fun followUpReplacesItsConversationAndMovesItToTheTop() = runBlocking {
        val file = File(temporary.root, "no-backup/ask.json")
        val store = AskHistoryStore(file)
        store.save(conversation(1, "q1", "a1"))
        store.save(conversation(2, "q2", "a2"))
        store.save(conversation(1, "q1", "a1", "q1b", "a1b"))

        val restarted = AskHistoryStore(file).recent()
        assertEquals(listOf(1L, 2L), restarted.map { it.id })
        assertEquals(4, restarted.first().turns.size)
        assertEquals("q1", restarted.first().title)

        store.delete(1)
        assertEquals(listOf(2L), store.recent().map { it.id })
    }
}
