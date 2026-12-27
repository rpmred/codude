package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.agents.AgentSlots
import kotlinx.coroutines.*
import java.util.UUID

data class WorkerTurn(val text: String, val model: String, val input: Long, val output: Long, val kind: PostKind = PostKind.fyi)

/** Tokens a turn has spent so far. Survives a stop or failure, when no [WorkerTurn] is returned. */
class TurnMeter {
    @Volatile var model = ""
        private set
    @Volatile var input = 0L
        private set
    @Volatile var output = 0L
        private set

    fun add(model: String, input: Long, output: Long) {
        this.model = model
        this.input += input
        this.output += output
    }
}

class SwarmScheduler(
    private val id: String,
    private val store: SqliteSwarmStore,
    private val scope: CoroutineScope,
    private val slots: AgentSlots = AgentSlots(Int.MAX_VALUE),
    private val changed: () -> Unit = {},
    private val run: suspend TurnMeter.(Member, List<Message>) -> WorkerTurn,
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
                    val turn = UUID.randomUUID().toString()
                    val meter = TurnMeter()
                    try {
                        changed()
                        val active = store.members(id).single { it.spec.name == name }
                        val messages = store.read(id, active.lastRead)
                        val result = meter.run(active, messages)
                        ensureActive()
                        store.complete(id, name, turn, messages.lastOrNull()?.seq, result)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A failed post transaction must not advance the cursor or cancel siblings.
                    } finally {
                        store.interrupt(id, name)
                        try {
                            // No-op when the turn was committed. A stopped turn still counts against the budget.
                            store.charge(id, name, turn, meter)
                        } catch (_: Exception) {
                            // The same storage failure already lost the result. Siblings must keep running.
                        }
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
