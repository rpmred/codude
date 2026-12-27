package com.wangzan101.mika.task

import com.wangzan101.mika.core.trigger.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScheduledConversationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun queuedRetryReopensItsConversationAndNextOccurrenceStartsFresh() {
        val file = folder.root.resolve("triggers-v3.json")
        val plan = TriggerDefinition("daily", "original", "read the news", 100, intervalMs = 60000,
            conditionGoal = "check for new items", newChatPerRun = true)
        val store = FileTriggerStore(file)
        store.upsert(plan)
        val first = store.claimDue(100).single()
        val thread = plan.conversationFor(first.key)
        assertNotEquals("original", thread)
        assertFalse(file.readText().contains("newChatPerRun"))
        val restarted = FileTriggerStore(file)
        val restored = checkNotNull(restarted.get(plan.id))
        assertTrue(restored.toPlanDraft().newChatPerRun)
        assertEquals(thread, restored.conversationFor(restarted.windows().single().key))
        restarted.mark(first.key, TriggerWindowState.Dispatched)
        restarted.mark(first.key, TriggerWindowState.Delivered)
        val next = restarted.claimDue(60100).single()
        assertNotEquals(thread, restored.conversationFor(next.key))
        assertEquals("original", restored.copy(newChatPerRun = false).conversationFor(next.key))
    }
}
