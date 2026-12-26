package com.wangzan101.mika.core.learn.memory

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class MemoryHistoryTest {
    private var bytes = "[]"
    private var full = false
    private var seq = 0L
    private val source = MemorySource("manual", atMs = 1)
    private fun reopen() = MemoryStore(object : MemoryPersistence {
        override fun load() = Json.decodeFromString<List<MemoryItem>>(bytes)
        override fun save(items: List<MemoryItem>) {
            if (full) throw IOException("disk full")
            bytes = Json.encodeToString(items)
        }
    }, { ++seq }, { (++seq).toString() })

    @Test fun tidyIsOptInAtomicAndReversibleWithoutReapplyingOrChangingTheSource() {
        val store = reopen()
        val original = store.add(MemoryKind.fact, "My city", listOf("Rome", "ROME"), source).getOrThrow().item
        store.tidy()
        assertEquals(original, store.items.value.single())
        store.historyEnabled = true
        full = true
        assertThrows(IOException::class.java) { store.tidy() }
        assertEquals(original, store.items.value.single())
        full = false
        store.tidy()
        val next = reopen().apply { historyEnabled = true }
        val clean = next.items.value.single()
        assertEquals(listOf("Rome"), clean.keywords)
        next.markUsed(listOf(clean.id))
        next.setPinned(clean.id, true)
        assertTrue(next.restore(clean, clean.history.single()))
        next.tidy()
        val restored = reopen().items.value.single()
        assertEquals(original.keywords, restored.keywords)
        assertEquals(source, restored.source)
        assertEquals(1, restored.useCount)
        assertTrue(restored.pinned)
    }

    @Test fun staleRestoreCannotOverwriteNewerEditsAndForgetErasesVersions() {
        val store = reopen().apply { historyEnabled = true }
        val id = store.add(MemoryKind.preference, "first", emptyList(), source).getOrThrow().item.id
        val shown = store.update(id, "second", null, null).getOrThrow().item
        repeat(10) { store.update(id, "new $it", null, null).getOrThrow() }
        assertFalse(store.restore(shown, shown.history.single()))
        assertEquals(8, reopen().items.value.single().history.size)
        assertFalse(bytes.contains("first"))
        store.forget(id).getOrThrow()
        assertEquals("[]", bytes)
        assertFalse(store.restore(shown, shown.history.single()))
    }
}
