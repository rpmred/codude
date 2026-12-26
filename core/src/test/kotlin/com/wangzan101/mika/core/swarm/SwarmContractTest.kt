package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.model.Usage
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.miniapp.JdbcSqlDb
import kotlinx.coroutines.*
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
        assertThrows(Exception::class.java) { store.add(id, "lead", listOf(workers[1])) }
        assertEquals(51, store.members(id).size)
    }
}
