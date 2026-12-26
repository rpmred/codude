package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.agents.AgentSlots
import com.wangzan101.mika.core.screen.observation.Untrusted
import kotlinx.coroutines.*
import java.util.UUID

data class WorkerTurn(val text: String, val model: String, val input: Long, val output: Long, val kind: PostKind = PostKind.fyi)

class SwarmScheduler(
    private val id: String,
    private val store: SqliteSwarmStore,
    private val scope: CoroutineScope,
    private val slots: AgentSlots = AgentSlots(Int.MAX_VALUE),
    private val changed: () -> Unit = {},
    private val run: suspend (Member, List<String>) -> WorkerTurn,
) {
    private val jobs = mutableMapOf<String, Job>()

    /** A slot reservation does not mark a worker active. Recheck all limits after admission. */
    @Synchronized fun dispatch() {
        if (!scope.isActive) return
        val members = store.members(id)
        for (member in members.filter { it.stopped }) jobs[member.spec.name]?.cancel()
        for (member in members) {
            val name = member.spec.name
            if (member.stopped || member.spec.role == MemberRole.coordinator ||
                member.phase != MemberPhase.queued || name in jobs) continue
            val limits = store.limits(id)
            if (jobs.size >= limits.working || store.used(id) >= limits.tokens) break
            val job = scope.launch(start = CoroutineStart.LAZY) {
                slots.working {
                    if (!store.begin(id, name)) return@working
                    try {
                        changed()
                        val active = store.members(id).single { it.spec.name == name }
                        val messages = store.read(id, active.lastRead)
                        val notes = messages.map { Untrusted.wrap(it.post.body, it.post.author) }
                        val result = run(active, notes)
                        ensureActive()
                        store.complete(id, name, UUID.randomUUID().toString(), messages.lastOrNull()?.seq, result)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A failed post transaction must not advance the cursor or cancel siblings.
                    } finally {
                        store.interrupt(id, name)
                    }
                }
            }
            jobs[name] = job
            job.invokeOnCompletion {
                synchronized(this) {
                    jobs.remove(name)
                    if (scope.isActive) dispatch()
                }
            }
            job.start()
        }
        changed()
    }

    @Synchronized fun resize(limits: Limits) {
        store.resize(id, limits)
        dispatch()
    }
}
