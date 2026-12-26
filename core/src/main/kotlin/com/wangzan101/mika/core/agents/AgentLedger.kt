package com.wangzan101.mika.core.agents

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.takeWhole
import com.wangzan101.mika.core.run.ChildAgentRunner
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.miniapp.SqlDb
import com.wangzan101.mika.core.run.ChildPhase
import com.wangzan101.mika.core.run.ChildRecord
import com.wangzan101.mika.core.run.ChildRunStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class AgentDefinition(val name: String, val role: String, val instructions: String, val model: String? = null)

/** One instance per process. A wake is committed with its result, never sent before it. */
class AgentLedger(private val db: SqlDb, legacy: File? = null) : ChildRunStore {
    val controls = AgentControls()

    init {
        db.tx {
            db.exec("""CREATE TABLE IF NOT EXISTS agents(
                id TEXT PRIMARY KEY, parent TEXT NOT NULL, phase TEXT NOT NULL, result TEXT,
                at_ms INTEGER NOT NULL, goal TEXT NOT NULL, profile TEXT, background INTEGER NOT NULL DEFAULT 0,
                pending INTEGER NOT NULL DEFAULT 0)""")
            db.exec("CREATE INDEX IF NOT EXISTS agent_parent ON agents(parent, at_ms)")
            db.exec("CREATE TABLE IF NOT EXISTS agent_definitions(owner TEXT, name TEXT, body TEXT, PRIMARY KEY(owner,name))")
            db.exec("CREATE TABLE IF NOT EXISTS agent_migrations(version INTEGER PRIMARY KEY)")
            if (db.query("SELECT version FROM agent_migrations WHERE version=3").rows.isEmpty()) {
                val prior = if (legacy?.isFile == true) {
                    try {
                        Json.decodeFromString<List<ChildRecord>>(legacy.readText())
                    } catch (_: kotlinx.serialization.SerializationException) {
                        // Leave the original intact. A repaired file can be imported on next startup.
                        null
                    }
                } else emptyList()
                if (prior != null) {
                    prior.forEach { if (get(it.id) == null) save(it) }
                    db.exec("INSERT INTO agent_migrations VALUES(3)")
                }
            }
            // Never replay an interrupted action. The prior owner may already have performed it.
            db.exec("UPDATE agents SET phase='Unknown', pending=background WHERE phase IN ('Running','Queued','Waiting')")
        }
    }

    /** Front desk keeps the saved conversation and its normal interaction channel. */
    fun observeDesk(owner: String, run: String, conversation: String, state: TaskState) {
        val result = (state as? TaskState.Terminal)?.let { ChildAgentRunner.childOutcome(RunId(run), it, null) }
        val phase = when (state) {
            TaskState.Idle -> ChildPhase.Queued
            is TaskState.Held -> if (state.reason.queued) ChildPhase.Queued else ChildPhase.Waiting
            is TaskState.Running -> ChildPhase.Running
            is TaskState.Terminal -> checkNotNull(result).phase
            else -> ChildPhase.Waiting
        }
        if (get(run)?.phase != phase) save(ChildRecord(run, owner, phase,
            result?.text?.takeWhole(ChildAgentRunner.MAX_RESULT_CHARS), System.currentTimeMillis(), conversation))
    }

    override fun save(record: ChildRecord) {
        db.tx {
            db.exec("""INSERT OR IGNORE INTO agents(id,parent,phase,result,at_ms,goal) VALUES(?,?,?,?,?,?)""",
                listOf(record.id, record.parentId, record.phase.name, record.result, record.atMs, record.goal))
            db.exec("""UPDATE agents SET phase=?, result=?, at_ms=?, goal=?,
                pending=CASE WHEN background=1 AND phase IN ('Running','Queued','Waiting') AND ? NOT IN ('Running','Queued','Waiting') THEN 1 ELSE pending END
                WHERE id=? AND parent=?""",
                listOf(record.phase.name, record.result, record.atMs, record.goal, record.phase.name, record.id, record.parentId))
            db.exec("""DELETE FROM agents WHERE id IN (SELECT id FROM agents
                WHERE pending=0 AND phase NOT IN ('Running','Queued','Waiting') AND id<>?
                ORDER BY at_ms DESC,rowid DESC LIMIT -1 OFFSET 499)""", listOf(record.id))
        }
    }

    fun register(record: ChildRecord, profile: AgentDefinition) = db.tx {
        db.exec("""INSERT INTO agents(id,parent,phase,at_ms,goal,profile,background) VALUES(?,?,?,?,?,?,1)""",
            listOf(record.id, record.parentId, record.phase.name, record.atMs, record.goal, Json.encodeToString(profile)))
        Unit
    }

    fun define(owner: String, definition: AgentDefinition) {
        db.exec("INSERT OR REPLACE INTO agent_definitions VALUES(?,?,?)",
            listOf(owner, definition.name, Json.encodeToString(definition)))
    }

    fun definitions(owner: String) = db.query("SELECT body FROM agent_definitions WHERE owner=? ORDER BY name",
        listOf(owner)).rows.map { Json.decodeFromString<AgentDefinition>(it.single() as String) }

    fun profile(id: String): AgentDefinition? =
        (db.query("SELECT profile FROM agents WHERE id=?", listOf(id)).rows.singleOrNull()?.single() as? String)
            ?.let { Json.decodeFromString(it) }

    private fun records(where: String, vararg args: String) =
        db.query("SELECT id,parent,phase,result,at_ms,goal FROM agents $where ORDER BY at_ms,id", args.toList()).rows.map {
            ChildRecord(it[0] as String, it[1] as String, ChildPhase.valueOf(it[2] as String), it[3] as String?,
                it[4] as Long, it[5] as String)
        }

    override fun get(id: String) = records("WHERE id=?", id).singleOrNull()
    override fun all() = records("")
    fun children(parent: String) = records("WHERE parent=?", parent)
    fun pending(parent: String) = records("WHERE parent=? AND pending=1", parent)
    fun acknowledge(parent: String, id: String) {
        db.exec("UPDATE agents SET pending=0 WHERE parent=? AND id=?", listOf(parent, id))
    }
}
