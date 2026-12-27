package com.wangzan101.mika.core.coord.teamwork

import com.wangzan101.mika.core.miniapp.SqlDb
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.swarm.PostKind
import com.wangzan101.mika.core.swarm.WorkerTurn
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable data class Stage(val role: String, val assignment: String, val review: Boolean = false)

@Serializable data class TeamPlan(val stages: List<Stage>, val maxFailures: Int = 3) {
    init {
        require(maxFailures > 0 && stages.size >= 2 && stages.last().review && !stages.first().review)
        require(stages.all { it.role.isNotBlank() && it.assignment.isNotBlank() })
        require(stages.filter { it.review }.none { gate -> stages.any { !it.review && gate.role == it.role } })
    }
}

object TeamTemplates {
    private fun plan(writer: String, reviewer: String, initial: String? = null) = TeamPlan(buildList {
        if (initial != null) add(Stage("planner", initial))
        add(Stage("author", writer))
        add(Stage("reviewer", reviewer, true))
    })

    val all = mapOf(
        "goal" to plan("Work toward the owner's stated completion condition. Revise the prior draft using review feedback. " +
            "State unmet conditions honestly. Work only with supplied information.",
            "Approve only if the stated completion condition is fully satisfied. Otherwise identify what remains and how to revise."),
        "code" to plan("Develop the patch and explain the tests that would distinguish it from the original.",
            "Inspect the patch for incorrect behavior, data loss and missing boundary cases.",
            "Identify requirements, affected interfaces and reproducible failure cases."),
        "light" to plan("Propose the smallest corrective code change.", "Check whether the change actually corrects the example."),
        "document" to plan("Revise the supplied document without inventing facts.", "Check the revision against the supplied text for errors and omissions."),
        "research" to plan("Synthesize evidence, contradictions and unresolved questions, attributing each conclusion.",
            "Check every important claim against the supplied sources.", "Organize supplied research material by question, source and uncertainty."),
        "errands" to plan("Prepare an ordered phone errand checklist. Flag decisions for the owner. Never claim an action was taken.",
            "Check for missing authorization, recipients, payment or confirmation steps."),
    )
}

@Serializable data class TeamState(
    val id: String, val plan: TeamPlan, val brief: String, val limit: Long,
    val generation: Long = 1, val position: Int = 0, val failures: Int = 0, val used: Long = 0,
    val revision: Long = 0, val author: String = "", val draft: String = "", val feedback: String = "",
    val approvedRevision: Long? = null, val paused: Boolean = false,
) {
    val complete get() = position == plan.stages.size && revision == approvedRevision
    val blocked get() = paused || used >= limit || failures >= plan.maxFailures
    val stage get() = plan.stages.getOrNull(position)
}

/** The owner holds the coordinator handle. A model receives only a stage and its handover. */
class TeamJournal(private val db: SqlDb) {
    init { db.exec("CREATE TABLE IF NOT EXISTS teams(id TEXT PRIMARY KEY, state TEXT NOT NULL)") }

    fun create(plan: TeamPlan, brief: String, limit: Long): TeamState {
        require(brief.isNotBlank() && limit > 0)
        val state = TeamState(UUID.randomUUID().toString(), plan, brief, limit)
        db.exec("INSERT INTO teams VALUES(?,?)", listOf(state.id, Json.encodeToString(state)))
        return state
    }

    fun read(id: String): TeamState = Json.decodeFromString(
        db.query("SELECT state FROM teams WHERE id=?", listOf(id)).rows.single().single() as String)

    private fun update(previous: TeamState, next: TeamState): TeamState {
        check(db.exec("UPDATE teams SET state=? WHERE id=? AND state=?",
            listOf(Json.encodeToString(next), previous.id, Json.encodeToString(previous))) == 1) { "stale team turn" }
        return next
    }

    fun takeover(current: TeamState) = update(current, current.copy(generation = current.generation + 1))

    fun revise(current: TeamState, author: String, draft: String): TeamState {
        require(draft.isNotBlank() && author.isNotBlank() && current.plan.stages.none { it.review && it.role == author })
        return update(current, current.copy(author = author, revision = current.revision + 1, draft = draft,
            position = current.plan.stages.indexOfFirst { it.review }, approvedRevision = null, feedback = ""))
    }

    suspend fun step(state: TeamState, run: suspend (Stage, String) -> WorkerTurn): TeamState {
        check(!state.blocked && !state.complete && state == read(state.id))
        val stage = checkNotNull(state.stage)
        val prompt = buildString {
            appendLine(stage.assignment)
            appendLine(state.brief)
            if (state.draft.isNotBlank()) appendLine(Untrusted.wrap(state.draft, state.author))
            if (state.feedback.isNotBlank()) appendLine(Untrusted.wrap(state.feedback, "reviewer"))
            if (stage.review) appendLine("Return a JSON object with boolean approve, integer revision ${state.revision} and string feedback.")
        }
        val answer = run(stage, prompt)
        require(answer.input >= 0 && answer.output >= 0)
        val used = Math.addExact(state.used, Math.addExact(answer.input, answer.output))
        val next = state.copy(used = used)
        fun fail(reason: String, retryAt: Int = state.position) = update(state, next.copy(
            position = retryAt, feedback = reason, failures = state.failures + 1,
            paused = answer.kind == PostKind.quota || answer.kind == PostKind.stuck))
        if (answer.kind !in setOf(PostKind.fyi, PostKind.review) || answer.text.isBlank()) return fail(answer.text)
        if (!stage.review) return update(state, next.copy(draft = answer.text, revision = state.revision + 1,
            author = stage.role, position = state.position + 1, feedback = "", approvedRevision = null))
        check(stage.role != state.author)
        val decision = runCatching { Json.parseToJsonElement(answer.text).jsonObject }.getOrNull()
        val approve = decision?.get("approve") as? JsonPrimitive
        val version = decision?.get("revision") as? JsonPrimitive
        val note = decision?.get("feedback") as? JsonPrimitive
        if (version == null || version.isString || version.longOrNull != state.revision ||
            approve == null || approve.isString || approve.booleanOrNull == null || note?.isString != true)
            return fail("No valid decision for current revision.")
        if (!approve.boolean) return fail(note.content, state.plan.stages.take(state.position).indexOfLast { !it.review })
        return update(state, next.copy(position = state.position + 1, approvedRevision = state.revision, feedback = note.content))
    }
}
