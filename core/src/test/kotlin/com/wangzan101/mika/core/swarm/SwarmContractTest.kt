package com.wangzan101.mika.core.swarm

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
        contract(RemoteSwarmStore(url, auth.getValue("key"), client), auth.getValue("node"))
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
