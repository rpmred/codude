package com.wangzan101.mika.core.run

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.takeWhole
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.wangzan101.mika.core.agent.FailureCode
import com.wangzan101.mika.core.run.record.Redactor
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

@Serializable enum class ChildPhase { Running, Completed, Failed, Interrupted, Unknown, Empty, InvalidResult, Queued, Waiting }

@Serializable data class ChildRecord(val id: String, val parentId: String, val phase: ChildPhase,
    val result: String? = null, val atMs: Long,
    /** 派下去的问题;界面上一行字说清这个子任务在干什么。 */
    val goal: String = "")

interface ChildRunStore {
    fun save(record: ChildRecord)
    fun get(id: String): ChildRecord?
    fun all(): List<ChildRecord>
}

data class ChildResult(val id: RunId, val phase: ChildPhase, val text: String)

fun interface ChildRunHost { suspend fun spawn(spec: RunSpec, format: String?): ChildResult }

/** 子 Run 先保存结论预览再交给父 Run；父 Run 消失时保留 Unknown 记录，不自动重跑。 */
class ChildAgentRunner(
    private val create: suspend (RunSpec, ResourceScope) -> AgentLoop,
    private val store: ChildRunStore,
    private val ownerAlive: (RunId) -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) : ChildRunHost {
    constructor(
        create: (RunSpec) -> AgentLoop,
        store: ChildRunStore,
        ownerAlive: (RunId) -> Boolean = { true },
        clock: () -> Long = System::currentTimeMillis,
    ) : this({ spec, _ -> create(spec) }, store, ownerAlive, clock)

    private data class Active(val parent: RunId, val inbox: RunInbox)
    private val active = mutableMapOf<RunId, Active>()

    private fun inbox(parent: RunId, child: RunId) =
        synchronized(active) { active[child]?.takeIf { it.parent == parent }?.inbox }

    fun stop(parent: RunId, child: RunId) = inbox(parent, child)?.cancel() == InputReceipt.Accepted

    fun message(parent: RunId, child: RunId, messageId: String, text: String): Boolean {
        require(messageId.isNotBlank() && text.isNotBlank())
        return inbox(parent, child)?.agentMessage(messageId, text, assignment = true) == InputReceipt.Accepted
    }

    fun cancelAll(parent: RunId) {
        synchronized(active) { active.values.filter { it.parent == parent } }.forEach { it.inbox.cancel() }
    }

    override suspend fun spawn(spec: RunSpec, format: String?) = runWithInbox(spec, format, RunInbox())

    /** [label]:记录和界面上说明这个子任务在干什么的那一句;任务原文里另加了角色等要求时单独给。 */
    internal suspend fun runWithInbox(spec: RunSpec, format: String?, inbox: RunInbox, label: String = spec.goal): ChildResult {
        val resources = ResourceScope()
        try {
            return runChild(spec, format, resources, inbox, label)
        } finally {
            resources.close()
        }
    }

    private suspend fun runChild(spec: RunSpec, format: String?, resources: ResourceScope, inbox: RunInbox, label: String): ChildResult {
        require(spec.parent != null && spec.provenance.origin == com.wangzan101.mika.core.run.RunOrigin.Child)
        val parent = spec.parent
        val running = ChildRecord(spec.id.value, parent.value, ChildPhase.Running, atMs = clock(), goal = label.takeWhole(200))
        synchronized(active) {
            check(spec.id !in active) { "duplicate child id" }
            active[spec.id] = Active(parent, inbox)
        }
        try {
            store.save(running)
            val result = try {
                val end = create(spec, resources).run(spec, inbox)
                childOutcome(spec.id, end, format)
            } catch (e: CancellationException) {
                store.save(running.copy(phase = ChildPhase.Interrupted, result = INTERRUPTED, atMs = clock()))
                throw e
            } catch (e: Exception) {
                ChildResult(spec.id, ChildPhase.Failed, Redactor.text(e.message ?: "child failed"))
            }
            val saved = running.copy(phase = result.phase, result = result.text.takeWhole(MAX_RESULT_CHARS), atMs = clock())
            store.save(saved)
            if (ownerAlive(parent)) return result
            store.save(saved.copy(phase = ChildPhase.Unknown, atMs = clock()))
            return result.copy(phase = ChildPhase.Unknown)
        } finally {
            inbox.close()
            synchronized(active) { active.remove(spec.id) }
        }
    }

    companion object {
        const val MAX_RESULT_CHARS = 4000
        private const val INTERRUPTED = "interrupted"

        internal fun childOutcome(id: RunId, end: TaskState, format: String?): ChildResult = when (end) {
            is TaskState.Succeeded -> ChildResult(id, ChildPhase.Completed, end.answer).validated(format)
            is TaskState.Failed -> ChildResult(id,
                if (end.code == FailureCode.NoAnswer) ChildPhase.Empty else ChildPhase.Failed, end.reason)
            TaskState.Cancelled -> ChildResult(id, ChildPhase.Interrupted, INTERRUPTED)
            TaskState.Idle, is TaskState.Running, is TaskState.Held, is TaskState.WaitingConfirmation,
            is TaskState.WaitingInput, is TaskState.WaitingTakeover -> ChildResult(id, ChildPhase.Interrupted, "no terminal result")
        }
    }
}

/** 先校验原文再截断。JsonElement 允许未加引号的字面量，不能用它判断是否符合 JSON 语法。 */
internal fun ChildResult.validated(format: String?): ChildResult {
    if (phase != ChildPhase.Completed) return this
    if (text.isBlank()) return copy(phase = ChildPhase.Empty)
    if (format == "json" && !strictJson(text)) return copy(phase = ChildPhase.InvalidResult,
        text = "$text\n(the child run's JSON did not pass validation; the original text is kept)")
    return this
}

private fun strictJson(text: String): Boolean = try {
    JsonReader(text.reader()).use {
        it.strictness = Strictness.STRICT
        it.skipValue()
        it.peek() == JsonToken.END_DOCUMENT
    }
} catch (_: IOException) {
    false
}
