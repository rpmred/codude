package com.wangzan101.mika.core.agents

import com.wangzan101.mika.core.model.takeWhole
import com.wangzan101.mika.core.run.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.UUID

/** Device-wide admission. Reducing the cap never interrupts an admitted turn. */
class AgentSlots(initial: Int) {
    private val lock = Any()
    private var limit = initial.also { require(it > 0) }
    private var active = 0
    private val changes = MutableStateFlow(0L)

    fun resize(value: Int) = synchronized(lock) {
        require(value > 0)
        limit = value
        changes.value++
    }

    suspend fun <T> working(block: suspend () -> T): T {
        while (true) {
            currentCoroutineContext().ensureActive()
            val wait = synchronized(lock) {
                if (active < limit) { active++; null } else changes.value
            } ?: break
            changes.first { it != wait }
        }
        try {
            return block()
        } finally {
            synchronized(lock) { active--; changes.value++ }
        }
    }
}

/** Scoped to one parent run. No lookup by a model-supplied conversation or owner. */
class AgentSession(
    private val parent: RunSpec,
    private val inbox: RunInbox,
    private val runner: ChildAgentRunner,
    private val scope: CoroutineScope,
    private val ledger: AgentLedger,
    private val slots: AgentSlots,
    val models: Set<String>,
    private val clock: () -> Long = System::currentTimeMillis,
) : ChildRunHost {
    var swarm: com.wangzan101.mika.core.swarm.SwarmSession? = null
        private set
    var backgroundEnabled = true
        private set

    fun withSwarm(
        store: com.wangzan101.mika.core.swarm.SqliteSwarmStore,
        limits: com.wangzan101.mika.core.swarm.Limits,
        background: Boolean,
        opened: (com.wangzan101.mika.core.swarm.SwarmSession) -> Unit = {},
    ): AgentSession = apply {
        check(swarm == null)
        backgroundEnabled = background
        swarm = com.wangzan101.mika.core.swarm.SwarmSession(
            parent, inbox, runner, scope, ledger.controls, slots, models, store, limits, opened)
    }

    private val owner = parent.id.value
    private class Worker(val inbox: RunInbox) {
        var job: Job? = null
    }
    private val live = mutableMapOf<String, Worker>()

    init {
        require(parent.parent == null && !parent.readOnly && !parent.guest && parent.provenance.ownerTask)
        deliver()
    }

    override suspend fun spawn(spec: RunSpec, format: String?): ChildResult {
        require(spec.parent == parent.id)
        val child = RunInbox()
        ledger.controls.attach(owner, spec.id.value) { child.cancel() }
        try {
            return slots.working { runner.runWithInbox(spec, format, child) }
        } finally {
            ledger.controls.detach(spec.id.value)
        }
    }

    internal fun nameOf(id: String) = ledger.profile(id)?.name
    var pluginDefinitions: () -> List<AgentDefinition> = { emptyList() }
    fun definitions() = (ledger.definitions(parent.threadId) + pluginDefinitions()).distinctBy { it.name }
    fun children() = ledger.children(owner)
    fun define(profile: AgentDefinition) {
        validate(profile)
        ledger.define(parent.threadId, profile)
    }

    private fun validate(profile: AgentDefinition) {
        require(profile.name.isNotBlank() && profile.name.length <= 64)
        require(profile.model == null || profile.model in models) { "model unavailable" }
    }

    fun start(goal: String, profile: AgentDefinition, format: String?): String {
        validate(profile)
        require(goal.isNotBlank() && goal.length <= 4000)
        require(format in listOf(null, "text", "json"))
        scope.ensureActive()
        val id = UUID.randomUUID().toString()
        val allowed = setOf("web", "sandbox", "miniapp")
        // The role belongs in the assignment itself. Sent separately, models tend to set it aside as someone else's words.
        val guidance = listOf(profile.role.takeIf { it.isNotBlank() }?.let { "Your role: $it" }.orEmpty(), profile.instructions,
            if (format == "json") "Return a single JSON value." else "").filter { it.isNotBlank() }
        val assignment = if (guidance.isEmpty()) goal else "$goal\n\n${guidance.joinToString("\n")}"
        val spec = RunSpec(RunId(id), assignment, parent.threadId, parent = parent.id,
            provenance = RunProvenance(RunOrigin.Child, Attendance.Unattended, ownerParent = parent.provenance.ownerTask),
            capabilities = parent.capabilities?.intersect(allowed) ?: allowed, parallelChild = true, stepBudget = 15,
            miniappScope = parent.miniappScope, miniappFeed = parent.miniappFeed)
        val record = ChildRecord(id, owner, ChildPhase.Queued, atMs = clock(), goal = goal.takeWhole(200))
        val child = RunInbox()
        ledger.register(record, profile)
        inbox.expectAgent(id)
        val worker = Worker(child)
        synchronized(live) { live[id] = worker }
        ledger.controls.attach(owner, id) {
            child.cancel()
            synchronized(live) { worker.job }?.cancel()
        }
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                yield()
                slots.working {
                    if (child.wasCancelled) throw CancellationException("stopped before start")
                    runner.runWithInbox(spec, format, child, label = goal)
                }
                deliver()
            } catch (e: CancellationException) {
                try {
                    if (ledger.get(id)?.phase in setOf(ChildPhase.Queued, ChildPhase.Running))
                        ledger.save(record.copy(phase = ChildPhase.Interrupted, result = "interrupted", atMs = clock()))
                    deliver()
                } catch (storage: Exception) {
                    inbox.wake(id, "Could not persist interruption of agent $id")
                    e.addSuppressed(storage)
                }
                throw e
            } catch (e: Exception) {
                // A failed commit cannot be acknowledged. Never leave the parent asleep on a disk error.
                inbox.wake(id, "Agent $id stopped. The result could not be saved or delivered.")
                throw e
            } finally {
                ledger.controls.detach(id)
                synchronized(live) { live.remove(id) }
            }
        }
        synchronized(live) { worker.job = job }
        return id
    }

    internal fun deliver() {
        for (record in ledger.pending(owner)) {
            val text = "Agent ${record.id} ${record.phase.name}: ${record.result.orEmpty()}"
            inbox.wake(record.id, text) { ledger.acknowledge(owner, record.id) }
        }
    }

    fun message(id: String, text: String): Boolean {
        require(text.isNotBlank() && text.length <= 4000)
        val child = synchronized(live) { live[id] } ?: return false
        return child.inbox.agentMessage(UUID.randomUUID().toString(), text, assignment = true) == InputReceipt.Accepted
    }

    fun stop(id: String) = ledger.controls.stop(owner, id)
}
