package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.screen.observation.Untrusted
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class DeviceAccess(val node: String, val key: String)
@Serializable data class RemoteDevice(val node: String, val label: String, val kind: String)
class SwarmHttpError(op: String, val status: Int) : IOException("swarm $op failed (HTTP $status)")

data class WorkInput(val member: Member, val checkpoint: String?, val messages: List<String>)

/** One lease, one committed turn. No client wall-clock values enter the protocol. */
class RemoteWorker(
    private val store: RemoteSwarmStore,
    private val node: String,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    suspend fun runNext(id: String, run: suspend (WorkInput) -> WorkerTurn): Boolean =
        runAssigned(id, false, run)

    /** Only the owner can explicitly spend a coordinator turn. Worker polling never triggers one. */
    suspend fun coordinate(id: String, run: suspend (WorkInput) -> WorkerTurn): Boolean =
        runAssigned(id, true, run)

    private suspend fun runAssigned(id: String, lead: Boolean, run: suspend (WorkInput) -> WorkerTurn): Boolean = withContext(Dispatchers.IO) {
        val member = store.members(id).firstOrNull {
            it.spec.node == node && !it.stopped && if (lead)
                it.spec.role == MemberRole.coordinator && it.phase != MemberPhase.working
            else it.spec.role != MemberRole.coordinator && it.phase == MemberPhase.queued
        } ?: return@withContext false
        val name = member.spec.name
        val start = elapsedMs()
        val lease = try {
            store.call(id, "acquire") { put("actor", name) }
        } catch (e: SwarmHttpError) {
            if (e.status == 409) return@withContext false
            throw e
        }
        val epoch = lease.getValue("epoch").jsonPrimitive.long
        val deadline = AtomicLong(start + lease.getValue("leaseMs").jsonPrimitive.long)
        fun checkTime() {
            if (elapsedMs() >= deadline.get()) throw IOException("worker lease expired")
        }
        val heartbeat = launch {
            while (isActive) {
                delay(8_000)
                val sent = elapsedMs()
                try {
                    val renewal = store.call(id, "renew") { put("actor", name); put("epoch", epoch) }
                    checkTime()
                    deadline.set(sent + renewal.getValue("leaseMs").jsonPrimitive.long)
                } catch (e: IOException) {
                    if (e is SwarmHttpError && e.status in listOf(403, 409)) throw e
                }
            }
        }
        val watchdog = launch {
            while (isActive) {
                checkTime()
                delay((deadline.get() - elapsedMs()).coerceIn(1, 1000))
            }
        }
        try {
            val current = store.members(id).singleOrNull { it.spec.name == name && it.spec.node == node && !it.stopped }
                ?: throw IOException("member no longer assigned")
            val latest = store.call(id, "latest") { put("actor", name) }
            val log = store.read(id, current.lastRead)
            val work = WorkInput(current, latest["body"]?.jsonPrimitive?.content?.let { Untrusted.wrap(it) },
                log.map { Untrusted.wrap(it.post.body, it.post.author) })
            checkTime()
            val result = run(work)
            val request = UUID.randomUUID().toString()
            val turn = latest.getValue("turn").jsonPrimitive.long + 1
            fun commit() = store.call(id, "save") {
                put("actor", name)
                put("epoch", epoch)
                put("turn", turn)
                put("requestId", request)
                put("kind", if (result.text.isBlank()) "error" else result.kind.name)
                put("body", Redactor.text(result.text.ifBlank { "empty result" }))
                put("model", result.model)
                put("through", log.lastOrNull()?.seq ?: current.lastRead)
                put("input", result.input)
                put("output", result.output)
            }
            ensureActive()
            checkTime()
            // The final save releases the lease. A concurrent renew could otherwise mistake success for a lost lease.
            heartbeat.cancelAndJoin()
            checkTime()
            try {
                commit()
            } catch (e: IOException) {
                if (e is SwarmHttpError && e.status < 500) throw e
                ensureActive()
                checkTime()
                commit()
            }
            true
        } finally {
            heartbeat.cancel()
            watchdog.cancel()
            // An uncertain outcome is reconciled from the server on the next poll.
            // Expiry requeues unfinished work. Releasing it as idle would lose the brief.
        }
    }
}
