package com.wangzan101.mika.core.agents

/** Controls are scoped to a direct parent. A stopped branch cannot attach new descendants. */
class AgentControls {
    private class Entry(val parent: String, val cancel: () -> Unit) {
        var stopping = false
    }
    private val entries = mutableMapOf<String, Entry>()

    fun attach(parent: String, id: String, cancel: () -> Unit) {
        val stopping = synchronized(entries) {
            require(parent != id && id !in entries)
            val stopped = entries[parent]?.stopping == true
            if (!stopped) entries[id] = Entry(parent, cancel)
            stopped
        }
        if (stopping) cancel()
    }

    fun detach(id: String) {
        synchronized(entries) { entries.remove(id) }
    }

    fun stop(parent: String, id: String): Boolean {
        val cancellations = synchronized(entries) {
            val root = entries[id]?.takeIf { it.parent == parent && !it.stopping } ?: return false
            val branch = mutableListOf(root)
            val queue = ArrayDeque(listOf(id))
            while (queue.isNotEmpty()) {
                val next = queue.removeFirst()
                for ((child, entry) in entries) {
                    if (entry.parent == next && entry !in branch && !entry.stopping) {
                        branch += entry
                        queue.addLast(child)
                    }
                }
            }
            branch.onEach { it.stopping = true }.map { it.cancel }
        }
        // Never call a host while holding the registry lock.
        cancellations.asReversed().forEach { it() }
        return true
    }
}
