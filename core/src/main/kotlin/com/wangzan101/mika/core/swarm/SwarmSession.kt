package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.agents.AgentControls
import com.wangzan101.mika.core.agents.AgentSlots
import com.wangzan101.mika.core.model.takeWhole
import com.wangzan101.mika.core.run.*
import com.wangzan101.mika.core.screen.observation.Untrusted
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

data class BoardState(
    val members: List<Member>, val limits: Limits, val used: Long, val head: Long,
) {
    val busy get() = members.any { it.spec.role != MemberRole.coordinator &&
        (it.phase == MemberPhase.working || (!it.stopped && it.phase == MemberPhase.queued && used < limits.tokens)) }
}

class SwarmSession internal constructor(
    private val parent: RunSpec,
    private val inbox: RunInbox,
    private val runner: ChildAgentRunner,
    private val scope: CoroutineScope,
    private val controls: AgentControls,
    slots: AgentSlots,
    val models: Set<String>,
    private val store: SqliteSwarmStore,
    private val defaults: Limits,
    private val opened: (SwarmSession) -> Unit,
) {
    val id = parent.id.value
    val title = parent.goal.takeWhole(200)
    private val actor = "lead"
    private val scheduler = SwarmScheduler(id, store, scope, slots, ::refresh) { member, messages -> turn(member, messages, this) }
    private val current = MutableStateFlow(BoardState(emptyList(), defaults, 0, 0))
    val state = current.asStateFlow()
    private var waiting: String? = null
    private var reading = false

    @Synchronized fun open() {
        scope.ensureActive()
        if (current.value.members.isNotEmpty()) return
        store.create(id, title, actor, defaults)
        refresh()
        opened(this)
    }

    fun onClose(action: () -> Unit) { scope.coroutineContext.job.invokeOnCompletion { action() } }

    @Synchronized private fun refresh() {
        val next = store.snapshot(id)
        if (next.busy && waiting == null) {
            val key = UUID.randomUUID().toString()
            inbox.expectAgent(key)
            waiting = key
        } else if (!next.busy) {
            waiting?.let {
                if (reading) inbox.releaseAgent(it) else inbox.wake(it, "Swarm paused or finished. Check read_board and member states before answering.")
                waiting = null
            }
        }
        current.value = next
    }

    // A fork is an owner action in the live board. Tools cannot request conversation history.
    private val forks = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val canFork get() = parent.priorTurns.isNotEmpty() && !parent.guest && !parent.readOnly

    fun fork(brief: String): String {
        require(canFork && brief.isNotBlank())
        val name = "fork-${UUID.randomUUID()}"
        forks.add(name)
        try {
            add(name, brief, MemberRole.worker, emptySet(), "")
        } catch (e: Exception) {
            forks.remove(name)
            throw e
        }
        return name
    }

    fun add(name: String, brief: String, role: MemberRole, channels: Set<String>, model: String) {
        open()
        require(model.isEmpty() || model in models)
        require(brief.isNotBlank() && brief.length <= 4000)
        store.add(id, actor, listOf(MemberSpec(name, brief, store.node, role, channels, model)))
        scheduler.dispatch()
    }

    fun control(name: String, stop: Boolean, model: String = "") {
        scope.ensureActive()
        require(stop || model in models)
        store.control(id, actor, name, stop, model)
        scheduler.dispatch()
    }

    fun post(request: String, kind: PostKind, body: String, channel: String = ""): Long {
        scope.ensureActive()
        val seq = store.post(id, Post(actor, request, kind, body, channel))
        scheduler.dispatch()
        return seq
    }

    fun resize(limits: Limits) {
        scope.ensureActive()
        scheduler.resize(limits)
    }

    suspend fun waitUntilChange() {
        val before = synchronized(this) {
            val board = current.value
            if (!board.busy || board.members.single { it.spec.name == actor }.lastRead < board.head) return
            reading = true
            board
        }
        try {
            state.first { !it.busy || it.head > before.head }
        } finally {
            synchronized(this) { reading = false }
        }
    }

    fun unread(): List<Message> {
        val lead = store.members(id).single { it.spec.name == actor }
        val log = store.read(id, lead.lastRead, 10)
        log.lastOrNull()?.let { store.acknowledge(id, actor, it.seq) }
        store.park(id, actor)
        refresh()
        return log
    }

    private suspend fun turn(member: Member, messages: List<Message>, meter: TurnMeter): WorkerTurn {
        val spec = member.spec
        val role = when (spec.role) {
            MemberRole.worker -> "Do your assignment."
            MemberRole.verifier -> "Check only the swarm work against its brief and evidence. Report discrepancies."
            MemberRole.monitor -> "Identify blocked, failing or missing work from the board."
            MemberRole.narrator -> "Summarize the swarm's progress and remaining uncertainties."
            MemberRole.coordinator -> error("coordinator cannot run as a worker")
        }
        val allowed = if (spec.role == MemberRole.worker) setOf("web", "sandbox") else emptySet()
        val child = RunSpec(RunId(UUID.randomUUID().toString()),
            "You are ${spec.name}. $role Return the result for the board. If you need user input, begin with STUCK: and explain why.\n${spec.brief}",
            parent.threadId,
            priorTurns = if (spec.name in forks) parent.priorTurns.map { turn ->
                // Keep the dialogue, never the run IDs, grants, tool traces, files or memory records.
                com.wangzan101.mika.core.agent.Turn(turn.userText, turn.outcome, turn.status)
            } else emptyList(),
            parent = parent.id, parallelChild = true, workerModel = member.desiredModel.ifBlank { null },
            provenance = RunProvenance(RunOrigin.Child, Attendance.Unattended, ownerParent = true),
            capabilities = parent.capabilities?.intersect(allowed) ?: allowed, stepBudget = 15,
            readOnly = spec.role != MemberRole.worker)
        var missingUsage = false
        val mailbox = RunInbox()
        mailbox.onUsage = { model, usage ->
            if (usage == null) missingUsage = true
            meter.add(model, usage?.inputTokens?.toLong() ?: 0, usage?.outputTokens?.toLong() ?: 0)
        }
        // Only the lead directs this member, and only in posts that address it. Everything else on the board is evidence.
        val everyone = store.members(id)
        val (directions, evidence) = messages.partition { it.post.author == actor && spec.name in it.post.targets(everyone) }
        if (evidence.isNotEmpty()) mailbox.agentMessage("board",
            evidence.joinToString("\n") { Untrusted.wrap(it.post.body, it.post.author) })
        if (directions.isNotEmpty()) mailbox.agentMessage("lead", directions.joinToString("\n") { it.post.body }, assignment = true)
        controls.attach(id, child.id.value) { mailbox.cancel() }
        val answer = try {
            runner.runWithInbox(child, null, mailbox)
        } finally {
            controls.detach(child.id.value)
        }
        val kind = when {
            answer.phase != ChildPhase.Completed -> PostKind.error
            missingUsage -> PostKind.quota
            answer.text.startsWith("STUCK:") -> PostKind.stuck
            spec.role == MemberRole.verifier -> PostKind.review
            else -> PostKind.fyi
        }
        val warning = if (missingUsage) "Model did not report token usage. Worker paused.\n" else ""
        return WorkerTurn(warning + answer.text.takeWhole(15000), meter.model, meter.input, meter.output, kind)
    }
}
