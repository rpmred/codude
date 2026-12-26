package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.screen.observation.Untrusted
import kotlinx.coroutines.*
import java.util.UUID

/** One bounded worker turn. Agents get data only, never an owner control handle. */
data class WorkerTurn(val text: String, val model: String, val input: Long, val output: Long, val kind: PostKind = PostKind.fyi)

class SwarmScheduler(
    private val id: String,
    private val store: SqliteSwarmStore,
    private val scope: CoroutineScope,
    private val run: suspend (Member, List<String>) -> WorkerTurn,
) {
    private val jobs = mutableMapOf<String, Job>()

    /** Called on a state change. Idle members never get a coroutine or a model call. */
    @Synchronized fun dispatch() {
        if (!scope.isActive) return
        for (member in store.members(id)) {
            val name = member.spec.name
            if (member.stopped) {
                jobs[name]?.cancel()
                continue
            }
            if (member.spec.role == MemberRole.coordinator || member.phase != MemberPhase.queued || name in jobs) continue
            if (!store.begin(id, name)) continue
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val turn = UUID.randomUUID().toString()
                try {
                    val messages = store.read(id, member.lastRead)
                    val notes = messages.map { Untrusted.wrap(it.post.body, it.post.author) }
                    val result = run(member, notes)
                    ensureActive()
                    messages.lastOrNull()?.let { store.acknowledge(id, name, it.seq) }
                    val kind = if (result.text.isBlank()) PostKind.error else result.kind
                    store.post(id, Post(name, turn, kind, result.text.ifBlank { "empty result" }))
                    store.finish(id, name, turn, result.input, result.output, result.model)
                } catch (e: CancellationException) {
                    store.interrupt(id, name)
                    throw e
                } catch (e: Exception) {
                    store.interrupt(id, name)
                    throw e
                }
            }
            jobs[name] = job
            job.invokeOnCompletion {
                synchronized(this) {
                    jobs.remove(name)
                    if (it is CancellationException) store.interrupt(id, name)
                    if (scope.isActive) dispatch()
                }
            }
            job.start()
        }
    }

    fun resize(limits: Limits) {
        store.resize(id, limits)
        dispatch()
    }
}
