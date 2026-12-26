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
}
