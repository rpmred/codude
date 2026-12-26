package com.wangzan101.mika.core.coord.workflow

import com.wangzan101.mika.core.miniapp.JdbcSqlDb
import com.wangzan101.mika.core.swarm.WorkerTurn
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkflowJournalTest {
    @get:Rule val folder = TemporaryFolder()
    private fun db() = JdbcSqlDb(folder.root.resolve("workflow.db"), false)
    private val plan = Workflow("print(agent('first', 'read'))", setOf("agent"), 40)
    private fun args(step: String, prompt: String = "read", format: String = "text") = buildJsonObject {
        put("step", step); put("prompt", prompt); put("format", format)
    }

    @Test fun finishedStepSurvivesRestartAndBudgetStopsTheNextCall() = runTest {
        var calls = 0
        val id = db().use { sql ->
            val journal = WorkflowJournal(sql)
            val id = journal.approve(plan)
            val bridge = journal.bridge(id, plan) { WorkerTurn("answer-${++calls}", "test", 15, 5) }
            assertEquals("answer-1", bridge.call("workflow_agent", args("first"))["value"]!!.jsonPrimitive.content)
            id
        }
        db().use { sql ->
            val journal = WorkflowJournal(sql)
            val bridge = journal.bridge(id, plan) { WorkerTurn("answer-${++calls}", "test", 15, 5) }
            suspend fun step(name: String) = bridge.call("workflow_agent", args(name))
            assertEquals("answer-1", step("first")["value"]!!.jsonPrimitive.content)
            assertEquals("answer-2", step("second")["value"]!!.jsonPrimitive.content)
            assertEquals("budget_reached", step("third")["error"]!!.jsonPrimitive.content)
            assertEquals(40L, journal.used(id))
            assertEquals(2, calls)
            for (changed in listOf(plan.copy(script = "other"), plan.copy(tokens = 41), plan.copy(grants = emptySet()))) {
                assertThrows(IllegalArgumentException::class.java) { journal.bridge(id, changed) { error("unauthorized") } }
            }
        }
    }

    @Test fun malformedOutputAndCancelledReservationNeverSilentlyRepeatWork() = runTest {
        db().use { sql ->
            val journal = WorkflowJournal(sql)
            val id = journal.approve(plan)
            var calls = 0
            val bridge = journal.bridge(id, plan) {
                if (++calls == 1) WorkerTurn("not JSON", "test", 1, 2) else awaitCancellation()
            }
            assertEquals(JsonPrimitive("denied"), bridge.call("send", args("a"))["error"])
            assertEquals(JsonPrimitive("invalid_schema"), bridge.call("workflow_agent", args("../"))["error"])
            assertEquals(JsonPrimitive("invalid_result"), bridge.call("workflow_agent", args("a", format = "object"))["error"])
            assertEquals(JsonPrimitive("changed_step"), bridge.call("workflow_agent", args("a", "new"))["error"])
            val job = launch { bridge.call("workflow_agent", args("b")) }
            testScheduler.runCurrent()
            job.cancelAndJoin()
            assertEquals(JsonPrimitive("outcome_unknown"), bridge.call("workflow_agent", args("b"))["error"])
            assertEquals(JsonPrimitive("outcome_unknown"), bridge.call("workflow_agent", args("c"))["error"])
            assertEquals(2, calls)
        }
    }
}
