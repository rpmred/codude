package com.wangzan101.mika.core.coord.workflow

import com.wangzan101.mika.core.miniapp.SqlDb
import com.wangzan101.mika.core.swarm.PostKind
import com.wangzan101.mika.core.swarm.WorkerTurn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

/** Exactly the source, grants and budget the owner saw. Changing any of them invalidates approval. */
data class Workflow(val script: String, val grants: Set<String>, val tokens: Long) {
    init {
        require(script.isNotBlank() && script.length <= 24000 && '\u0000' !in script)
        require(tokens > 0 && grants.all { it == "agent" })
    }
    internal val identity: String get() = digest(buildJsonObject {
        put("script", script)
        put("grants", JsonArray(grants.sorted().map(::JsonPrimitive)))
        put("tokens", tokens)
    }.toString())
}

private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

fun interface WorkflowBridge {
    suspend fun call(tool: String, args: JsonObject): JsonObject
}

class WorkflowJournal(private val db: SqlDb) {
    private val lock = Mutex()

    init {
        db.exec("""CREATE TABLE IF NOT EXISTS workflows(
            id TEXT PRIMARY KEY,identity TEXT NOT NULL,used INTEGER NOT NULL DEFAULT 0,halted INTEGER NOT NULL DEFAULT 0)""")
        db.exec("""CREATE TABLE IF NOT EXISTS workflow_steps(
            owner TEXT,step TEXT,fingerprint TEXT NOT NULL,result TEXT,PRIMARY KEY(owner,step))""")
    }

    /** Only the owner UI calls this method. The script gets no approval or budget handle. */
    fun approve(plan: Workflow): String {
        val id = UUID.randomUUID().toString()
        db.exec("INSERT INTO workflows(id,identity) VALUES(?,?)", listOf(id, plan.identity))
        return id
    }

    fun used(id: String) = db.query("SELECT used FROM workflows WHERE id=?", listOf(id)).rows.single().single() as Long

    fun bridge(id: String, plan: Workflow, run: suspend (String) -> WorkerTurn): WorkflowBridge {
        val approval = db.query("SELECT identity FROM workflows WHERE id=?", listOf(id)).rows.singleOrNull()
        require(approval?.single() == plan.identity)
        return WorkflowBridge { tool, args ->
            lock.withLock {
                fun refuse(reason: String) = buildJsonObject { put("ok", false); put("error", reason) }
                if (tool != "workflow_agent" || "agent" !in plan.grants) return@withLock refuse("denied")
                fun string(field: String) = (args[field] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val step = string("step")
                val prompt = string("prompt")
                val schema = string("format")
                if (step == null || !step.matches(Regex("[a-zA-Z0-9_-]{1,64}")) ||
                    prompt.isNullOrBlank() || prompt.length > 4000 || schema !in setOf("text", "object") ||
                    args.keys != setOf("step", "prompt", "format")) return@withLock refuse("invalid_schema")
                val key = listOf(id, step)
                val fingerprint = digest(JsonArray(listOf(JsonPrimitive(prompt), JsonPrimitive(schema))).toString())
                val cached = db.tx {
                    val prior = db.query("SELECT fingerprint,result FROM workflow_steps WHERE owner=? AND step=?", key).rows.singleOrNull()
                    if (prior != null) {
                        if (prior[0] != fingerprint) return@tx refuse("changed_step")
                        val response = prior[1] as? String ?: return@tx refuse("outcome_unknown")
                        return@tx Json.parseToJsonElement(response).jsonObject
                    }
                    val state = db.query("SELECT used,halted FROM workflows WHERE id=?", listOf(id)).rows.single()
                    if (state[1] == 1L || (state[0] as Long) >= plan.tokens) return@tx refuse("budget_reached")
                    if (db.query("SELECT 1 FROM workflow_steps WHERE owner=? AND result IS NULL", listOf(id)).rows.isNotEmpty())
                        return@tx refuse("outcome_unknown")
                    db.exec("INSERT INTO workflow_steps(owner,step,fingerprint) VALUES(?,?,?)", key + fingerprint)
                    null
                }
                if (cached != null) return@withLock cached
                val result = try {
                    run(if (schema == "object") "$prompt\nReturn one JSON object." else prompt)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withLock refuse("outcome_unknown")
                }
                require(result.input >= 0 && result.output >= 0)
                val payload = when {
                    result.kind != PostKind.fyi || result.text.isBlank() -> refuse(result.kind.name)
                    schema == "object" && runCatching { Json.parseToJsonElement(result.text) }.getOrNull() !is JsonObject ->
                        refuse("invalid_result")
                    else -> buildJsonObject { put("ok", true); put("value", result.text) }
                }
                db.tx {
                    val total = Math.addExact(used(id), Math.addExact(result.input, result.output))
                    db.exec("UPDATE workflows SET used=?,halted=? WHERE id=?",
                        listOf(total, if (result.kind == PostKind.quota || total >= plan.tokens) 1 else 0, id))
                    check(db.exec("UPDATE workflow_steps SET result=? WHERE owner=? AND step=? AND result IS NULL",
                        listOf(payload.toString()) + key) == 1)
                }
                payload
            }
        }
    }

    companion object {
        /** Passed as a separate argv item to python3 -I. No temporary script that can change after approval. */
        fun python(plan: Workflow) = """
import json as _json, os as _os, socket as _socket
def agent(step, prompt, format='text'):
    params = {'tool':'workflow_agent','args':{'step':step,'prompt':prompt,'format':format}}
    req = {'token':_os.environ['MIKA_TOKEN'],'method':'phone','params':params}
    with _socket.socket(_socket.AF_UNIX, _socket.SOCK_STREAM) as s:
        s.connect(chr(0) + _os.environ['MIKA_BRIDGE'])
        s.sendall((_json.dumps(req) + chr(10)).encode())
        reply = _json.loads(s.makefile('rb').readline(131072))
    if not reply['ok']:
        raise RuntimeError(reply['error'])
    return _json.loads(reply['value']) if format == 'object' else reply['value']
""".trimIndent() + "\n" + plan.script
    }
}
