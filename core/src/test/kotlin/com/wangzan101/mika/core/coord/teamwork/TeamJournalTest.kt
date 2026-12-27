package com.wangzan101.mika.core.coord.teamwork

import com.wangzan101.mika.core.miniapp.JdbcSqlDb
import com.wangzan101.mika.core.swarm.WorkerTurn
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TeamJournalTest {
    @get:Rule val folder = TemporaryFolder()
    private fun db() = JdbcSqlDb(folder.root.resolve("teams"), false)
    private fun reply(text: String) = WorkerTurn(text, "test", 4, 2)
    private fun decision(revision: Long, approval: Boolean) =
        reply("""{"approve":$approval,"revision":$revision,"feedback":"check source"}""")

    @Test fun approvalsAreBoundToIndependentAuthorsAndSpecificRevisions() = runTest {
        assertThrows(IllegalArgumentException::class.java) {
            TeamPlan(listOf(Stage("a", "write"), Stage("a", "review", true)))
        }
        db().use { sql ->
            val journal = TeamJournal(sql)
            val team = journal.create(TeamTemplates.all.getValue("document"), "revise", 100)
            val draft = journal.step(team) { _, _ -> reply("v1") }
            val accepted = journal.step(draft) { _, _ -> decision(1, true) }
            assertTrue(accepted.complete)
            val revised = journal.revise(accepted, "owner", "v2")
            assertFalse(revised.complete)
            assertNull(revised.approvedRevision)
            val stale = journal.step(revised) { _, _ -> decision(1, true) }
            assertFalse(stale.complete)
            assertTrue(journal.step(stale) { _, _ -> decision(2, true) }.complete)
        }
    }

    @Test fun coordinatorReplacementRejectsInFlightWritesAndFailureLimitSurvivesReopen() = runTest {
        val id = db().use { sql ->
            val journal = TeamJournal(sql)
            val team = journal.create(TeamTemplates.all.getValue("light"), "fix", 100)
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val late = async { runCatching { journal.step(team) { _, _ ->
                entered.complete(Unit); finish.await(); reply("old draft")
            } } }
            entered.await()
            val active = journal.takeover(team)
            finish.complete(Unit)
            assertTrue(late.await().isFailure)
            val revised = journal.step(active) { _, _ -> reply("new draft") }
            val rejected = journal.step(revised) { _, _ -> decision(revised.revision, false) }
            val next = journal.step(rejected) { _, prompt ->
                assertTrue(prompt.contains("check source"))
                reply("corrected")
            }
            assertEquals(1, next.failures)
            journal.step(next) { _, _ -> reply("invalid") }.id
        }
        db().use { sql ->
            val journal = TeamJournal(sql)
            val stopped = journal.step(journal.read(id)) { _, _ -> reply("invalid") }
            assertTrue(stopped.blocked)
            assertEquals(3, stopped.failures)
            assertEquals(30L, stopped.used)
            assertFalse(stopped.complete)
        }
    }
}
