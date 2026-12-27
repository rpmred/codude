package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.miniapp.SqlDb
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** The same connection serializes a member's park decision with posts that wake it. */
class SqliteSwarmStore(private val db: SqlDb, val node: String) : SwarmStore {
    init {
        require(node.isNotBlank())
        db.tx {
            db.exec("""CREATE TABLE IF NOT EXISTS swarms(id TEXT PRIMARY KEY,title TEXT NOT NULL,coordinator TEXT NOT NULL,
                head INTEGER NOT NULL DEFAULT 0, limits TEXT NOT NULL, used INTEGER NOT NULL DEFAULT 0)""")
            db.exec("""CREATE TABLE IF NOT EXISTS members(swarm TEXT, name TEXT, spec TEXT NOT NULL, phase TEXT NOT NULL,
                last_read INTEGER DEFAULT 0, nudged INTEGER DEFAULT 0, stopped INTEGER DEFAULT 0,
                desired TEXT NOT NULL, applied TEXT DEFAULT '', PRIMARY KEY(swarm,name))""")
            db.exec("""CREATE TABLE IF NOT EXISTS messages(swarm TEXT, seq INTEGER, author TEXT, request_id TEXT,
                post TEXT NOT NULL, at INTEGER DEFAULT (strftime('%s','now')),
                PRIMARY KEY(swarm,seq), UNIQUE(swarm,author,request_id))""")
            db.exec("""CREATE TABLE IF NOT EXISTS usage(swarm TEXT,name TEXT,turn_id TEXT,input INTEGER,output INTEGER,
                PRIMARY KEY(swarm,name,turn_id))""")
        }
    }

    private fun insert(id: String, spec: MemberSpec, phase: MemberPhase) {
        checkName(spec.name)
        require(spec.node == node && spec.brief.isNotBlank())
        spec.channels.forEach(::checkName)
        db.exec("INSERT INTO members(swarm,name,spec,phase,desired) VALUES(?,?,?,?,?)",
            listOf(id, spec.name, Json.encodeToString(spec), phase.name, spec.model))
    }

    override fun create(id: String, title: String, coordinator: String, limits: Limits) = db.tx {
        require(id.isNotBlank() && title.isNotBlank())
        db.exec("INSERT INTO swarms(id,title,coordinator,limits) VALUES(?,?,?,?)",
            listOf(id, title, coordinator, Json.encodeToString(limits)))
        insert(id, MemberSpec(coordinator, title, node, MemberRole.coordinator), MemberPhase.idle)
    }

    fun limits(id: String) = Json.decodeFromString<Limits>(
        db.query("SELECT limits FROM swarms WHERE id=?", listOf(id)).rows.single().single() as String)

    private fun active(id: String, name: String) =
        members(id).single { it.spec.name == name && !it.stopped && it.spec.node == node }

    private fun coordinator(id: String, actor: String) {
        require(active(id, actor).spec.role == MemberRole.coordinator)
    }

    override fun add(id: String, actor: String, members: List<MemberSpec>) = db.tx {
        coordinator(id, actor)
        val current = members(id)
        require(members.isNotEmpty() && current.count { !it.stopped } + members.size <= limits(id).members)
        for (spec in members) {
            require(spec.role != MemberRole.coordinator && current.none { it.spec.name == spec.name })
            insert(id, spec, MemberPhase.queued)
        }
    }

    override fun members(id: String) = db.query("""SELECT spec,phase,last_read,nudged,stopped,desired,applied
        FROM members WHERE swarm=? ORDER BY name""", listOf(id)).rows.map {
        Member(Json.decodeFromString(it[0] as String), MemberPhase.valueOf(it[1] as String), it[2] as Long,
            it[3] as Long, it[4] == 1L, it[5] as String, it[6] as String)
    }

    override fun post(id: String, post: Post): Long = append(id, post, limited = true)

    private fun append(id: String, post: Post, limited: Boolean): Long = db.tx {
        require(post.body.isNotBlank() && post.body.length <= 16000 && post.requestId.isNotBlank())
        val author = active(id, post.author)
        require(post.channel.isEmpty() || post.channel in author.spec.channels || author.spec.role == MemberRole.coordinator)
        val previous = db.query("SELECT seq FROM messages WHERE swarm=? AND author=? AND request_id=?",
            listOf(id, post.author, post.requestId)).rows.singleOrNull()
        if (previous != null) return@tx previous.single() as Long
        val recent = db.query("SELECT count(*) FROM messages WHERE swarm=? AND at>strftime('%s','now')-60",
            listOf(id)).rows.single().single() as Long
        check(!limited || recent < 60) { "post rate exceeded" }
        db.exec("UPDATE swarms SET head=head+1 WHERE id=?", listOf(id))
        val seq = db.query("SELECT head FROM swarms WHERE id=?", listOf(id)).rows.single().single() as Long
        db.exec("INSERT INTO messages(swarm,seq,author,request_id,post) VALUES(?,?,?,?,?)",
            listOf(id, seq, post.author, post.requestId, Json.encodeToString(post)))
        for (target in post.targets(members(id))) {
            db.exec("""UPDATE members SET nudged=?, phase=CASE WHEN phase='idle' OR (phase IN ('stuck','error') AND ?=1) THEN 'queued' ELSE phase END
                WHERE swarm=? AND name=? AND stopped=0""", listOf(seq, if (author.spec.role == MemberRole.coordinator) 1 else 0, id, target))
        }
        val phase = when (post.kind) {
            PostKind.quota -> MemberPhase.quota
            PostKind.stuck -> MemberPhase.stuck
            PostKind.error, PostKind.failure -> MemberPhase.error
            else -> null
        }
        if (phase != null) db.exec("UPDATE members SET phase=? WHERE swarm=? AND name=?", listOf(phase.name, id, post.author))
        seq
    }

    override fun read(id: String, after: Long, count: Int): List<Message> {
        require(after >= 0 && count in 1..100)
        return db.query("SELECT seq,post FROM messages WHERE swarm=? AND seq>? ORDER BY seq LIMIT ?",
            listOf(id, after, count)).rows.map { Message(it[0] as Long, Json.decodeFromString(it[1] as String)) }
    }

    override fun acknowledge(id: String, member: String, through: Long) = db.tx {
        val cursor = active(id, member).lastRead
        if (through <= cursor) return@tx
        require(through - cursor <= 100 && read(id, cursor).lastOrNull()?.seq?.let { through <= it } == true)
        db.exec("UPDATE members SET last_read=? WHERE swarm=? AND name=?", listOf(through, id, member))
        Unit
    }

    override fun park(id: String, member: String): Boolean = db.tx {
        val current = active(id, member)
        if (current.phase !in listOf(MemberPhase.working, MemberPhase.queued, MemberPhase.idle)) return@tx false
        val unread = current.lastRead < current.lastNudged
        db.exec("UPDATE members SET phase=? WHERE swarm=? AND name=?",
            listOf(if (unread) "queued" else "idle", id, member))
        !unread
    }

    override fun control(id: String, actor: String, member: String, stop: Boolean, model: String) = db.tx {
        coordinator(id, actor)
        require(member != actor && (stop || model.isNotBlank()))
        val current = active(id, member)
        if (stop) {
            db.exec("""UPDATE members SET stopped=1, phase=CASE WHEN phase='working' THEN phase ELSE 'stopped' END
                WHERE swarm=? AND name=?""", listOf(id, member))
        } else {
            db.exec("UPDATE members SET desired=?,phase=? WHERE swarm=? AND name=?",
                listOf(model, if (current.phase in setOf(MemberPhase.quota, MemberPhase.error)) "queued" else current.phase.name, id, member))
        }
        Unit
    }

    internal fun interrupt(id: String, name: String) {
        db.exec("""UPDATE members SET phase=CASE WHEN stopped=1 THEN 'stopped' ELSE 'error' END
            WHERE swarm=? AND name=? AND phase='working'""", listOf(id, name))
    }

    fun used(id: String) = db.query("SELECT used FROM swarms WHERE id=?", listOf(id)).rows.single().single() as Long

    fun snapshot(id: String) = db.tx {
        val head = db.query("SELECT head FROM swarms WHERE id=?", listOf(id)).rows.single().single() as Long
        BoardState(members(id), limits(id), used(id), head)
    }

    fun archive() = db.query("SELECT id,title FROM swarms ORDER BY rowid DESC").rows.associate {
        it[0] as String to it[1] as String
    }

    /** Called once at process startup. A vanished worker may already have performed a side effect. */
    fun recover() {
        db.exec("""UPDATE members SET phase=CASE WHEN stopped=1 THEN 'stopped' ELSE 'error' END
            WHERE phase IN ('working','queued')""")
    }

    internal fun complete(id: String, name: String, turn: String, through: Long?, result: WorkerTurn) = db.tx {
        if (through != null) acknowledge(id, name, through)
        val kind = if (result.text.isBlank()) PostKind.error else result.kind
        // Finished work is already paid for and bounded by the token budget. The rate limit is only for extra posts.
        append(id, Post(name, turn, kind, result.text.ifBlank { "empty result" }), limited = false)
        finish(id, name, turn, result.input, result.output, result.model)
    }

    fun resize(id: String, limits: Limits) {
        db.exec("UPDATE swarms SET limits=? WHERE id=?", listOf(Json.encodeToString(limits), id))
    }

    fun begin(id: String, name: String): Boolean = db.tx {
        val limits = limits(id)
        val used = used(id)
        val all = members(id)
        if (used >= limits.tokens || all.count { it.phase == MemberPhase.working } >= limits.working) return@tx false
        val member = all.single { it.spec.name == name }
        if (member.stopped || member.phase != MemberPhase.queued) return@tx false
        db.exec("UPDATE members SET phase='working' WHERE swarm=? AND name=?", listOf(id, name))
        true
    }

    /** Once per turn. Returns false if this turn was already counted. */
    private fun spend(id: String, name: String, turn: String, input: Long, output: Long): Boolean {
        require(input >= 0 && output >= 0 && turn.isNotBlank())
        val key = listOf(id, name, turn)
        if (db.query("SELECT 1 FROM usage WHERE swarm=? AND name=? AND turn_id=?", key).rows.isNotEmpty()) return false
        db.exec("INSERT INTO usage VALUES(?,?,?,?,?)", key + listOf(input, output))
        db.exec("UPDATE swarms SET used=used+? WHERE id=?", listOf(Math.addExact(input, output), id))
        return true
    }

    /** Count a turn that ended without a result, such as one stopped halfway. */
    internal fun charge(id: String, name: String, turn: String, meter: TurnMeter) {
        if (meter.input + meter.output > 0) db.tx { spend(id, name, turn, meter.input, meter.output) }
    }

    fun finish(id: String, name: String, turn: String, input: Long, output: Long, model: String) = db.tx {
        if (!spend(id, name, turn, input, output)) return@tx
        val member = members(id).single { it.spec.name == name }
        require(member.phase == MemberPhase.working || member.phase in setOf(MemberPhase.stuck, MemberPhase.error, MemberPhase.quota))
        db.exec("UPDATE members SET applied=?,phase=? WHERE swarm=? AND name=?",
            listOf(model, if (member.stopped) "stopped" else member.phase.name, id, name))
        if (!member.stopped) park(id, name)
        Unit
    }
}
