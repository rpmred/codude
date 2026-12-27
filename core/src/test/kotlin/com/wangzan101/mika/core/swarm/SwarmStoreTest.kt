package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.miniapp.JdbcSqlDb
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SwarmStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private fun db() = JdbcSqlDb(folder.root.resolve("local.db"), false)

    @Test fun concurrentPostsAndLostRepliesHaveExactlyOneSequenceEach() = runBlocking {
        db().use { sql ->
            val store = SqliteSwarmStore(sql, "local")
            store.create("one", "test", "lead", Limits(members = 51))
            store.add("one", "lead", List(50) { MemberSpec("w$it", "brief", "local") })
            val posts = List(50) { Post("w$it", "same-key", PostKind.fyi, "message-$it") }
            val replies = posts.map { post -> async(Dispatchers.IO) { store.post("one", post) } }.awaitAll()
            assertEquals((1L..50L).toList(), replies.sorted())
            assertEquals(replies, posts.map { store.post("one", it) })
        }
        db().use { sql ->
            val store = SqliteSwarmStore(sql, "local")
            val log = store.read("one", 0)
            assertEquals((1L..50L).toList(), log.map { it.seq })
            assertEquals(50, log.map { it.post.author }.toSet().size)
            assertEquals(log.first().seq, store.post("one", log.first().post))
            repeat(10) { store.post("one", Post("lead", "extra$it", PostKind.fyi, "test")) }
            assertThrows(IllegalStateException::class.java) {
                store.post("one", Post("lead", "overflow", PostKind.fyi, "test"))
            }
            assertEquals(60, store.read("one", 0).size)
        }
    }

    @Test fun unreadMentionBlocksParkingAndStoppedNamesRemainReserved() {
        db().use { sql ->
            val store = SqliteSwarmStore(sql, "local")
            store.create("one", "test", "lead")
            val reader = MemberSpec("reader", "read", "local", channels = setOf("review"))
            store.add("one", "lead", listOf(reader, reader.copy(name = "writer", channels = emptySet())))
            assertTrue(store.park("one", "reader"))
            assertTrue(store.park("one", "writer"))
            store.post("one", Post("lead", "a", PostKind.fyi, "please check @#review"))
            assertTrue(store.park("one", "writer"))
            assertFalse(store.park("one", "reader"))
            val read = store.read("one", 0)
            assertTrue(store.members("one").all { it.lastRead == 0L })
            store.post("one", Post("lead", "b", PostKind.fyi, "another @rea"))
            store.acknowledge("one", "reader", read.single().seq)
            assertFalse(store.park("one", "reader"))
            store.acknowledge("one", "reader", store.read("one", 1).single().seq)
            assertTrue(store.park("one", "reader"))
            store.control("one", "lead", "reader", true)
            assertThrows(Exception::class.java) {
                store.add("one", "lead", listOf(reader.copy(name = "replacement"), reader))
            }
            assertFalse(store.members("one").any { it.spec.name == "replacement" })
        }
    }

    @Test fun idleMembersUseNoTokensAndStopCancelsOnlyTheTarget() = runTest {
        db().use { sql ->
            val store = SqliteSwarmStore(sql, "local")
            store.create("one", "test", "lead", Limits(members = 101))
            store.add("one", "lead", List(100) { MemberSpec("reader$it", "read", "local") })
            repeat(100) { store.park("one", "reader$it") }
            val calls = mutableListOf<String>()
            val scheduler = SwarmScheduler("one", store, this) { member, _ ->
                calls += member.spec.name
                if (member.spec.name == "reader1") awaitCancellation()
                WorkerTurn("quota exhausted", "configured", 10, 5, PostKind.quota)
            }
            scheduler.dispatch()
            testScheduler.runCurrent()
            assertTrue(calls.isEmpty())
            store.post("one", Post("lead", "wake", PostKind.fyi, "@reader1 @reader2"))
            scheduler.dispatch()
            testScheduler.runCurrent()
            assertEquals(listOf("reader1","reader2"), calls)
            store.control("one", "lead", "reader1", true)
            scheduler.dispatch()
            testScheduler.runCurrent()
            val states = store.members("one").associate { it.spec.name to it.phase }
            assertEquals(MemberPhase.stopped, states["reader1"])
            assertEquals(MemberPhase.quota, states["reader2"])
            assertEquals(MemberPhase.queued, states["lead"])
            assertEquals(2, calls.size)
        }
    }

    @Test fun failedMemberRunsAgainWhenTheLeadMentionsItAndNotWhenAPeerDoes() = runTest {
        db().use { sql ->
            val store = SqliteSwarmStore(sql, "local")
            store.create("one", "test", "lead")
            store.add("one", "lead", listOf(MemberSpec("reader", "read", "local"), MemberSpec("peer", "read", "local")))
            var attempts = 0
            val scheduler = SwarmScheduler("one", store, this) { member, _ ->
                if (member.spec.name == "peer") return@SwarmScheduler WorkerTurn("done", "main", 1, 1)
                if (++attempts == 1) WorkerTurn("request failed", "main", 1, 1, PostKind.error)
                else WorkerTurn("second try worked", "main", 1, 1)
            }
            fun reader() = store.members("one").single { it.spec.name == "reader" }.phase
            scheduler.dispatch()
            testScheduler.advanceUntilIdle()
            assertEquals(MemberPhase.error, reader())
            store.post("one", Post("peer", "nag", PostKind.fyi, "@reader wake up"))
            scheduler.dispatch()
            testScheduler.advanceUntilIdle()
            assertEquals(1, attempts)
            store.post("one", Post("lead", "retry", PostKind.decision, "@reader try again"))
            scheduler.dispatch()
            testScheduler.advanceUntilIdle()
            assertEquals(2, attempts)
            assertEquals(MemberPhase.idle, reader())
            assertEquals("second try worked", store.read("one", 0).last().post.body)
        }
    }

    @Test fun finishedAnswerAndItsTokensSurviveABusyBoard() = runTest {
        db().use { sql ->
            val store = SqliteSwarmStore(sql, "local")
            store.create("one", "test", "lead")
            store.add("one", "lead", listOf(MemberSpec("reader", "read", "local")))
            val scheduler = SwarmScheduler("one", store, this) { _, _ ->
                repeat(60) { store.post("one", Post("lead", "chatter$it", PostKind.fyi, "note")) }
                WorkerTurn("the answer", "main", 30, 12)
            }
            scheduler.dispatch()
            testScheduler.advanceUntilIdle()
            assertEquals("the answer", store.read("one", 0).last().post.body)
            assertEquals(42L, store.used("one"))
            assertEquals(MemberPhase.idle, store.members("one").single { it.spec.name == "reader" }.phase)
            assertThrows(IllegalStateException::class.java) { store.post("one", Post("lead", "more", PostKind.fyi, "note")) }
        }
    }

    @Test fun liveLimitsDrainWithoutKillingAndResumeWithoutAnotherPost() = runTest {
        db().use { sql ->
            val store = SqliteSwarmStore(sql, "local")
            store.create("one", "test", "lead", Limits(working = 2))
            val gates = listOf("a", "b", "c", "d", "e").associateWith { CompletableDeferred<Unit>() }
            store.add("one", "lead", gates.keys.map { MemberSpec(it, "read", "local") })
            fun working() = store.members("one").filter { it.phase == MemberPhase.working }.map { it.spec.name }
            val scheduler = SwarmScheduler("one", store, this) { m, _ ->
                gates.getValue(m.spec.name).await()
                WorkerTurn("done", "test", 4, 6)
            }
            scheduler.dispatch()
            testScheduler.runCurrent()
            assertEquals(listOf("a", "b"), working())
            scheduler.resize(Limits(working = 1))
            gates.getValue("a").complete(Unit)
            testScheduler.runCurrent()
            assertEquals(listOf("b"), working())
            scheduler.resize(Limits(working = 3, tokens = 20))
            testScheduler.runCurrent()
            assertEquals(listOf("b", "c", "d"), working())
            for (name in listOf("b", "c", "d")) gates.getValue(name).complete(Unit)
            testScheduler.runCurrent()
            assertEquals(40L, store.used("one"))
            assertTrue(working().isEmpty())
            assertFalse(store.snapshot("one").busy)
            scheduler.resize(Limits(working = 1, tokens = 50))
            testScheduler.runCurrent()
            assertEquals(listOf("e"), working())
            gates.getValue("e").complete(Unit)
            testScheduler.runCurrent()
            assertEquals(50L, store.used("one"))
            assertEquals(gates.keys, store.read("one", 0).map { it.post.author }.toSet())
        }
    }

    @Test fun failedUsageWriteRollsBackResultAndReadCursorTogether() = runTest {
        db().use { sql ->
            val store = SqliteSwarmStore(sql, "local")
            store.create("one", "test", "lead")
            store.add("one", "lead", listOf(MemberSpec("worker", "read", "local")))
            store.post("one", Post("lead", "a", PostKind.fyi, "@worker read"))
            sql.exec("CREATE TRIGGER full_disk BEFORE INSERT ON usage BEGIN SELECT RAISE(ABORT, 'disk full'); END")
            val scheduler = SwarmScheduler("one", store, this) { _, _ -> WorkerTurn("lost", "model", 7, 5) }
            scheduler.dispatch()
            testScheduler.runCurrent()
            val worker = store.members("one").single { it.spec.name == "worker" }
            assertEquals(MemberPhase.error, worker.phase)
            assertEquals(0L, worker.lastRead)
            assertEquals(0L, store.used("one"))
            assertEquals("lead", store.read("one", 0).single().post.author)
        }
    }
}
