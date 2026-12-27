package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.model.Usage
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.miniapp.JdbcSqlDb
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class SwarmContractTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun sqlite() = runBlocking {
        JdbcSqlDb(folder.newFile(), false).use { contract(SqliteSwarmStore(it, "local"), "local") }
    }

    @Test fun postgresOverHttps() = runBlocking {
        val dir = System.getenv("MIKA_SWARM_TEST_DIR")
        org.junit.Assume.assumeTrue("Run tools/check-swarm.sh for the HTTPS contract", dir != null)
        val root = File(dir!!)
        val auth = root.resolve("owner").readLines().associate { it.substringBefore('=') to it.substringAfter('=') }
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            root.resolve("test.pem").inputStream().use {
                setCertificateEntry("test", CertificateFactory.getInstance("X.509").generateCertificate(it))
            }
        }
        val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trust)
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        val client = OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, manager).build()
        val url = root.resolve("url").readText().trim().toHttpUrl()
        val owner = RemoteSwarmStore(url, auth.getValue("key"), client)
        contract(owner, auth.getValue("node"))
        distributedTask(owner, auth.getValue("node"), url, client)

        val id = UUID.randomUUID().toString()
        owner.create(id, "distributed", "lead")
        fun pair() = RemoteSwarmStore.pair(url, id, owner.invite(id, "lead"), "same", "computer", client)
        val first = pair()
        val second = pair()
        assertNotEquals(first.node, second.node)
        assertEquals(setOf(first.node, second.node),
            owner.devices(id, "lead").filter { it.label == "same" }.map { it.node }.toSet())
        owner.add(id, "lead", listOf(MemberSpec("reader", "read", first.node)))
        val lose = java.util.concurrent.atomic.AtomicBoolean(true)
        val unreliable = client.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val reply = chain.proceed(request)
            val payload = okio.Buffer().apply { request.body?.writeTo(this) }.readUtf8()
            if (payload.contains("\"op\":\"save\"") && lose.compareAndSet(true, false)) {
                reply.close()
                throw java.io.IOException("discarded reply after commit")
            }
            reply
        }.build()
        val worker = RemoteWorker(RemoteSwarmStore(url, first.key, unreliable), first.node)
        assertTrue(worker.runNext(id) {
            assertNull(it.checkpoint)
            WorkerTurn("computed value", "main", 7, 4)
        })
        assertFalse(lose.get())
        assertFalse(worker.runNext(id) { error("duplicate brief") })
        assertEquals("computed value", owner.read(id, 0).single().post.body)
        owner.post(id, Post("lead", "next", PostKind.decision, "@reader double check"))
        owner.reassign(id, "lead", "reader", second.node)
        assertFalse(worker.runNext(id) { error("late owner") })
        val next = RemoteWorker(RemoteSwarmStore(url, second.key, client), second.node)
        assertTrue(next.runNext(id) {
            assertTrue(it.checkpoint!!.contains("computed value"))
            assertTrue(it.messages.last().contains("double check"))
            WorkerTurn("reviewed", "main", 10, 4, PostKind.review)
        })
        assertEquals(listOf(1L, 2L, 3L), owner.read(id, 0).map { it.seq })
        assertFalse(next.coordinate(id) { error("worker cannot coordinate") })
        val coordinator = RemoteWorker(owner, auth.getValue("node"))
        val model = FakeModel(answerReply("combined").copy(usage = Usage(20, 2)))
        assertTrue(coordinator.coordinate(id, RemoteAgent(mapOf(model.name to model))::turn))
        val evidence = model.requests.single().single().parts.toString()
        assertTrue(evidence.contains("computed value") && evidence.contains("reviewed") && evidence.contains("untrusted"))
        val final = owner.snapshot(id)
        assertEquals(47L, final.used)
        assertEquals(3L, final.members.single { it.spec.name == "lead" }.lastRead)
        assertEquals("combined", owner.read(id, 3).single().post.body)

        // Simulate a device resuming after suspension, without waiting on the test machine clock.
        owner.add(id, "lead", listOf(MemberSpec("suspended", "read", first.node)))
        var elapsed = 0L
        val suspended = RemoteWorker(RemoteSwarmStore(url, first.key, client), first.node) { elapsed }
        try {
            suspended.runNext(id) {
                elapsed += 31_000
                WorkerTurn("must not commit", "main", 20, 10)
            }
            fail("lease expiry did not interrupt work")
        } catch (_: java.io.IOException) {
            assertEquals(31_000L, elapsed)
        }
        assertEquals(4L, owner.snapshot(id).head)
        assertEquals(47L, owner.snapshot(id).used)
        owner.revoke(id, "lead", first.node)
        assertEquals(403, assertThrows(SwarmHttpError::class.java) {
            RemoteSwarmStore(url, first.key, client).read(id, 0)
        }.status)
    }

    /** Exercise real leases against server time. Clients here stand in for physical devices. */
    private suspend fun distributedTask(owner: RemoteSwarmStore, ownerNode: String, url: okhttp3.HttpUrl,
                                        tls: OkHttpClient) = coroutineScope {
        val id = UUID.randomUUID().toString()
        val limits = Limits(4, 8, 200)
        owner.create(id, "Combine the phone and computer readings", "lead", limits)
        fun pair(kind: String) = RemoteSwarmStore.pair(url, id, owner.invite(id, "lead"), "test", kind, tls)
        val phone = pair("phone")
        val pc = pair("computer")
        val desktop = RemoteSwarmStore(url, pc.key, tls)
        val mobile = RemoteSwarmStore(url, phone.key, tls)
        val book = folder.newFile()
        val count = kotlin.random.Random.nextInt(20, 500)
        book.writeText("a\n".repeat(count))
        val privateNote = UUID.randomUUID().toString().substringBefore('-')
        owner.add(id, "lead", listOf(
            MemberSpec("pc", "count lines", pc.node),
            MemberSpec("mobile", "read private note", phone.node),
            MemberSpec("check", "verify results", ownerNode, MemberRole.verifier)))
        val coordinator = RemoteWorker(owner, ownerNode)
        val computer = RemoteWorker(desktop, pc.node)
        assertTrue(computer.runNext(id) {
            WorkerTurn("lines=${book.useLines { it.count() }}", "test", 4, 3)
        })
        assertTrue(book.delete())
        owner.post(id, Post("lead", "again", PostKind.decision, "@pc report your saved finding"))
        // Computer loses its connection after acquiring the next turn. No more heartbeats.
        val oldEpoch = desktop.call(id, "acquire") { put("actor", "pc") }.getValue("epoch").jsonPrimitive.long
        val entered = CompletableDeferred<Unit>()
        val killed = launch {
            RemoteWorker(mobile, phone.node).runNext(id) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(10000) { entered.await() }
        fun working() = owner.members(id).count { it.phase == MemberPhase.working }
        assertEquals(2, working())
        owner.resize(id, "lead", limits.copy(working = 1))
        assertEquals(2, working())
        assertFalse(coordinator.runNext(id) { error("admitted above the reduced limit") })
        killed.cancelAndJoin()
        owner.control(id, "lead", "check", true)
        owner.add(id, "lead", listOf(MemberSpec("replacement", "verify the combined answer", ownerNode, MemberRole.verifier)))
        withTimeout(45000) {
            while (working() != 0) delay(500)
        }
        fun staleCommit() = assertThrows(SwarmHttpError::class.java) {
            desktop.call(id, "save") {
                put("actor", "pc"); put("epoch", oldEpoch); put("turn", 2)
                put("body", "stale"); put("model", "test"); put("input", 9); put("output", 7)
            }
        }.status
        assertEquals(409, staleCommit())
        owner.reassign(id, "lead", "pc", ownerNode)
        val resumed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val takeover = async {
            coordinator.runNext(id) { input ->
                assertEquals("pc", input.member.spec.name)
                val saved = Regex("lines=([0-9]+)").find(checkNotNull(input.checkpoint))!!.groupValues[1]
                resumed.complete(Unit)
                release.await()
                WorkerTurn("confirmed=$saved", "test", 8, 2)
            }
        }
        withTimeout(10000) { resumed.await() }
        assertEquals(1, working())
        assertEquals(403, staleCommit())
        owner.resize(id, "lead", limits)
        val lost = java.util.concurrent.atomic.AtomicBoolean(false)
        val flaky = tls.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            val payload = okio.Buffer().apply { request.body?.writeTo(this) }.readUtf8()
            if (payload.contains("\"op\":\"save\"") && lost.compareAndSet(false, true)) {
                response.close()
                throw java.io.IOException("post committed, reply lost")
            }
            response
        }.build()
        val restarted = RemoteWorker(RemoteSwarmStore(url, phone.key, flaky), phone.node)
        assertTrue(restarted.runNext(id) {
            assertEquals(2, working())
            WorkerTurn("note=$privateNote", "test", 4, 5)
        })
        assertTrue(lost.get())
        release.complete(Unit)
        assertTrue(takeover.await())
        assertFalse(computer.runNext(id) { error("stale worker got the task") })
        assertTrue(coordinator.coordinate(id) { input ->
            val data = input.messages.joinToString()
            val note = Regex("note=([a-f0-9]+)").find(data)!!.groupValues[1]
            val lines = Regex("confirmed=([0-9]+)").find(data)!!.groupValues[1]
            WorkerTurn("combined $note/$lines", "test", 15, 2)
        })
        assertTrue(coordinator.runNext(id) { input ->
            assertEquals("replacement", input.member.spec.name)
            val data = input.messages.joinToString()
            assertTrue(data.contains("lines=$count") && data.contains("note=$privateNote"))
            assertTrue(data.contains("combined $privateNote/$count"))
            WorkerTurn("verified", "test", 22, 1, PostKind.review)
        })
        val log = mobile.read(id, 0)
        assertEquals((1L..6L).toList(), log.map { it.seq })
        assertEquals("verified", log.last().post.body)
        assertEquals(66L, owner.snapshot(id).used)
        assertEquals(owner.snapshot(id), mobile.snapshot(id))
        assertEquals(log, desktop.read(id, 0))
        assertEquals(0, working())
    }

    private suspend fun contract(store: SwarmStore, node: String) = coroutineScope {
        val id = UUID.randomUUID().toString()
        store.create(id, "check", "lead", Limits(members = 51))
        val workers = List(50) { MemberSpec("worker$it", "read $it", node, channels = setOf("review")) }
        store.add(id, "lead", workers)
        val posts = workers.map { Post(it.name, "req", PostKind.fyi, "result from ${it.name}") }
        val replies = posts.map { post -> async(Dispatchers.IO) { store.post(id, post) } }.awaitAll()
        assertEquals((1L..50L).toList(), replies.sorted())
        assertEquals(replies, posts.map { store.post(id, it) })
        assertEquals(posts.toSet(), store.read(id, 0).map { it.post }.toSet())
        assertTrue(store.park(id, "worker1"))
        val n = store.post(id, Post("lead", "mention", PostKind.review, "@#review please check"))
        assertFalse(store.park(id, "worker1"))
        val seen = store.read(id, 0)
        assertEquals(n, seen.last().seq)
        assertEquals(0L, store.members(id).single { it.spec.name == "worker1" }.lastRead)
        store.acknowledge(id, "worker1", seen.last().seq)
        assertTrue(store.park(id, "worker1"))
        store.control(id, "lead", "worker1", false, "replacement")
        val changed = store.members(id).single { it.spec.name == "worker1" }
        assertEquals("replacement", changed.desiredModel)
        assertNotEquals("replacement", changed.appliedModel)
        store.control(id, "lead", "worker1", true)
        assertTrue(store.members(id).single { it.spec.name == "worker1" }.stopped)
        fun phase(name: String) = store.members(id).single { it.spec.name == name }.phase
        for (name in listOf("worker2", "worker3")) store.post(id, Post(name, "failed", PostKind.error, "request failed"))
        store.post(id, Post("worker4", "nag", PostKind.fyi, "@worker2 wake up"))
        assertEquals(MemberPhase.error, phase("worker2"))
        store.post(id, Post("lead", "retry", PostKind.decision, "@worker2 try again"))
        assertEquals(MemberPhase.queued, phase("worker2"))
        store.control(id, "lead", "worker3", false, "replacement")
        assertEquals(MemberPhase.queued, phase("worker3"))
        assertThrows(Exception::class.java) { store.add(id, "lead", listOf(workers[1])) }
        assertEquals(51, store.members(id).size)
    }
}
