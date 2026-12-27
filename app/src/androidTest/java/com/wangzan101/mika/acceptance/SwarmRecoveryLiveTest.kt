package com.wangzan101.mika.acceptance

import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.webkit.WebResourceResponse
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewAssetLoader
import com.wangzan101.mika.DeviceTaskState
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.RoleChoice
import com.wangzan101.mika.settings.choose
import com.wangzan101.mika.settings.configFor
import com.wangzan101.mika.settings.removeProvider
import com.wangzan101.mika.settings.save
import com.wangzan101.mika.settings.setReasoningEffort
import com.wangzan101.mika.task.TaskModelSnapshot
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.task.testTasks
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * 真模型验收:群组成员失败、被停、留言板满了之后还能不能继续。故障都是真的:模型的连接真的断开再接回来,不用写好台词的假模型。
 * 只在显式传参时运行:`-e liveSwarm true -e backupModel <第二个模型> -e backupPort <它在手机本机上的端口>`,主模型先用
 * LiveRunTest#configureProvider 配好。[remoteMemberRecovers] 另要一台真的群组服务器:`-e swarmUrl -e swarmKey -e swarmNode -e swarmCert <DER 的 base64>`。
 */
class SwarmRecoveryLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as MikaApp
    private val flags = FeatureFlags.get(context)
    private var ready = false
    private var swarm = false
    private var light: RoleChoice = RoleChoice.SameAsMain
    private var savedLight: ProviderConfig? = null
    private var savedEffort: String? = null
    private val relayId = "swarm-test-${UUID.randomUUID()}"
    private var relayProvider: String? = null
    private lateinit var main: String
    private lateinit var backup: String
    private lateinit var relay: Relay
    private val pageOpened = CountDownLatch(1)

    @Before fun setUp() {
        assumeTrue(args.getString("liveSwarm") == "true")
        val config = checkNotNull(app.providers.configFor(ModelRole.Main))
        main = config.model
        backup = checkNotNull(args.getString("backupModel"))
        check(main != backup)
        relay = Relay(RELAY_PORT, checkNotNull(args.getString("backupPort")).toInt())
        swarm = flags.localSwarm()
        val roles = app.providers.roles.value
        light = roles.light
        savedEffort = roles.reasoningEfforts[ModelRole.Light]
        // Changing the light role prunes its old config if no other role references it.
        val lightId = (light as? RoleChoice.Model)?.configId
        savedLight = app.providers.list().firstOrNull { it.id == lightId }
        ready = true
        app.providers.save(ProviderConfig(relayId, ProviderConfig.Kind.OpenAiCompat, "http://127.0.0.1:$RELAY_PORT/v1",
            backup, config.capabilities, name = relayId), "local")
        relayProvider = app.providers.list().single { it.id == relayId }.providerId
        check(app.providers.choose(ModelRole.Light, RoleChoice.Model(relayId)))
        flags.setLocalSwarm(true)
        val page = WebViewAssetLoader.Builder().setDomain("slow.mika-eval.test").addPathHandler("/") {
            pageOpened.countDown()
            WebResourceResponse("text/html", "utf-8", "<title>Reading room</title><p>Open until nine.</p>".byteInputStream())
        }.build()
        testTasks.evalHooks.webAssetLoaders = listOf(page)
        testTasks.evalHooks.learnSkills = false
        testTasks.evalHooks.rememberMemory = false
    }

    @After fun tearDown() {
        if (!ready) return
        try {
            relay.close()
            savedLight?.let { cfg ->
                if (app.providers.list().none { it.id == cfg.id }) app.providers.save(cfg, null)
            }
            check(app.providers.choose(ModelRole.Light, light))
            savedEffort?.let { check(app.providers.setReasoningEffort(ModelRole.Light, it)) }
        } finally {
            testTasks.evalHooks.reset()
            flags.setLocalSwarm(swarm)
            relayProvider?.let { app.providers.removeProvider(it) }
            // Flush queued writes before instrumentation exits.
            check(context.getSharedPreferences("feature_flags", android.content.Context.MODE_PRIVATE).edit().commit())
        }
    }

    private fun report(text: String) = instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$text") })

    private fun member(session: SwarmSession, name: String) = session.state.value.members.singleOrNull { it.spec.name == name }

    private fun await(session: SwarmSession, name: String, vararg phases: MemberPhase) = runBlocking {
        withTimeout(240_000) { session.state.first { board -> board.members.any { it.spec.name == name && it.phase in phases } } }
    }

    /** Runs a real task. [act] is the owner at the live board while the lead works. */
    private fun runTeam(goal: String, act: (SwarmSession) -> Unit): String {
        check(!DeviceTaskState.busy.value) { "another task is running" }
        val before = DeviceTaskState.conversationId.value
        val known = app.swarms.live.value.keys
        val start = SystemClock.elapsedRealtime()
        TaskService.start(context, goal)
        val owner = CompletableFuture<Unit>()
        thread {
            try {
                val session = runBlocking { withTimeout(240_000) { app.swarms.live.first { (it.keys - known).isNotEmpty() } } }
                    .let { it.getValue((it.keys - known).single()) }
                act(session)
                owner.complete(Unit)
            } catch (e: Throwable) { owner.completeExceptionally(e) }
        }
        fun elapsed() = SystemClock.elapsedRealtime() - start
        while (DeviceTaskState.conversationId.value == before) {
            check(elapsed() < 30_000) { "task did not start" }
            Thread.sleep(100)
        }
        while (DeviceTaskState.busy.value) {
            if (elapsed() > 600_000) {
                TaskService.cancel(context)
                error("task timed out in ${DeviceTaskState.state.value}")
            }
            Thread.sleep(200)
        }
        report("task after ${elapsed() / 1000}s: ${DeviceTaskState.state.value}")
        val id = app.swarms.store.archive().keys.first()
        app.swarms.store.read(id, 0).filter { it.post.body != NOTE }.forEach { report("post ${it.post.author} ${it.post.kind}: ${it.post.body}") }
        app.swarms.store.snapshot(id).let { board ->
            report("members ${board.members.map { "${it.spec.name}=${it.phase} on ${it.appliedModel}" }}, tokens ${board.used}")
        }
        owner.get(5, TimeUnit.SECONDS)
        return id
    }

    private fun posts(id: String, name: String) = app.swarms.store.read(id, 0).map { it.post }.filter { it.author == name }
    private fun answered(posts: List<Post>) = posts.any { it.kind != PostKind.error && "8598" in it.body.replace(",", "") }

    @Test fun failedMemberAnswersWhenTheLeadAsksAgain() {
        val id = runTeam("Use manage_swarm to add a member named adder with the model $backup and the brief \"$SUM\" Call swarm_wait. " +
            "If adder is then in state error, use post_message with the body \"@adder Please try again.\" and call swarm_wait again. " +
            "Then tell me the number adder posted. Do not work it out yourself.") { session ->
            await(session, "adder", MemberPhase.error)
            relay.open()
        }
        val posts = posts(id, "adder")
        assertEquals("the outage must be real", PostKind.error, posts.first().kind)
        assertTrue("answer after the retry", answered(posts))
    }

    @Test fun failedMemberAnswersOnAnotherModel() {
        val id = runTeam("Use manage_swarm to add a member named adder with the model $backup and the brief \"$SUM\" Call swarm_wait. " +
            "If adder is then in state error, use manage_swarm with the action model to give adder the model $main, and call swarm_wait again. " +
            "Then tell me the number adder posted. Do not work it out yourself.") { await(it, "adder", MemberPhase.error) }
        val posts = posts(id, "adder")
        assertEquals("the outage must be real", PostKind.error, posts.first().kind)
        assertTrue("answer on the other model", answered(posts))
        assertEquals(main, app.swarms.store.members(id).single { it.spec.name == "adder" }.appliedModel)
    }

    @Test fun stoppedMemberStillCountsItsTokens() {
        val id = runTeam("Use manage_swarm to add a member named reader with the brief \"Open https://slow.mika-eval.test/ in the browser " +
            "and reply with the title of the page.\" Call swarm_wait. Then tell me what reader posted, or that reader was stopped.") { session ->
            // The page is requested only after the member's first model call has been paid for.
            assertTrue("page opened", pageOpened.await(240, TimeUnit.SECONDS))
            assertEquals(MemberPhase.working, member(session, "reader")?.phase)
            session.control("reader", stop = true)
        }
        val board = app.swarms.store.snapshot(id)
        assertEquals(MemberPhase.stopped, board.members.single { it.spec.name == "reader" }.phase)
        assertTrue("stopped before it answered", posts(id, "reader").isEmpty())
        assertTrue("tokens counted", board.used > 0)
    }

    @Test fun finishedAnswerIsSavedWhenTheBoardIsFull() {
        var full = false
        val id = runTeam("Use manage_swarm to add a member named adder with the brief \"$SUM\" " +
            "Keep calling swarm_wait until adder has posted a number. Ignore progress notes. Then tell me that number. Do not work it out yourself.") { session ->
            fun refused() = try { session.post(UUID.randomUUID().toString(), PostKind.fyi, NOTE); false } catch (_: IllegalStateException) { true }
            await(session, "adder", MemberPhase.working)
            while (member(session, "adder")?.phase == MemberPhase.working) {
                while (!refused()) Unit
                Thread.sleep(200)
            }
            full = refused()
        }
        assertTrue("the board must still be full", full)
        assertTrue("answer saved", answered(posts(id, "adder")))
        assertTrue("tokens counted", app.swarms.store.snapshot(id).used > 0)
    }

    @Test fun remoteMemberRecovers() = runBlocking {
        val url = args.getString("swarmUrl").also { assumeTrue(it != null) }!!.toHttpUrl()
        val client = trusting(Base64.decode(checkNotNull(args.getString("swarmCert")), Base64.DEFAULT))
        val owner = RemoteSwarmStore(url, checkNotNull(args.getString("swarmKey")), client)
        val id = UUID.randomUUID().toString()
        owner.create(id, "live recovery", "lead")
        val phone = RemoteSwarmStore.pair(url, id, owner.invite(id, "lead"), "test phone", "phone", client)
        val worker = RemoteWorker(RemoteSwarmStore(url, phone.key, client), phone.node, SystemClock::elapsedRealtime)
        val snapshot = TaskModelSnapshot.capture(app.providers, ModelSession.of("$id/phone"))
        val models = listOfNotNull(snapshot.main, snapshot.light).associateBy { it.name }
        assertEquals(setOf(main, backup), models.keys)
        fun add(name: String, model: String) = owner.add(id, "lead", listOf(MemberSpec(name, SUM, phone.node, model = model)))
        fun phase(name: String) = owner.members(id).single { it.spec.name == name }.phase
        fun by(name: String) = owner.read(id, 0).map { it.post }.filter { it.author == name }
        suspend fun turn(before: () -> Unit = {}) = worker.runNext(id) { before(); RemoteAgent(models).turn(it) }

        add("asked", backup)
        assertTrue(turn())
        report("asked: ${phase("asked")} ${by("asked").map { it.kind to it.body }}")
        assertEquals("the outage must be real", MemberPhase.error, phase("asked"))
        owner.post(id, Post("lead", UUID.randomUUID().toString(), PostKind.fyi, "@asked Please try again."))
        relay.open()
        val retried = turn()
        report("asked again: ran=$retried ${phase("asked")} ${by("asked").map { it.kind to it.body }}")

        relay.close()
        add("switched", backup)
        assertTrue(turn())
        assertEquals("the outage must be real", MemberPhase.error, phase("switched"))
        owner.control(id, "lead", "switched", false, main)
        val moved = turn()
        report("switched: ran=$moved ${phase("switched")} ${by("switched").map { it.kind to it.body }}")

        add("busy", main)
        fun refused() = try {
            owner.post(id, Post("lead", UUID.randomUUID().toString(), PostKind.fyi, NOTE)); false
        } catch (e: SwarmHttpError) { if (e.status != 409) throw e; true }
        val saved = try { turn { while (!refused()) Unit } } catch (e: SwarmHttpError) { report("save refused: ${e.message}"); false }
        val full = refused()
        val last = (owner.read(id, 0, 100)).map { it.post }.filter { it.author == "busy" }
        report("busy: saved=$saved full=$full ${phase("busy")} ${last.map { it.kind to it.body }}, tokens ${owner.snapshot(id).used}")

        assertTrue("answer after the retry", retried && answered(by("asked")))
        assertTrue("answer on the other model", moved && answered(by("switched")))
        assertTrue("the board must still be full", full)
        assertTrue("answer saved on a full board", saved && answered(last))
    }

    private fun trusting(der: ByteArray): OkHttpClient {
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("test", CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()))
        }
        val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
            .trustManagers.filterIsInstance<X509TrustManager>().single()
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        return OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, manager).build()
    }

    /** The backup model is reachable only while this is open. Closed means a refused connection, as in a real outage. */
    private class Relay(private val port: Int, private val target: Int) {
        private var server: ServerSocket? = null
        private val sockets = mutableListOf<Socket>()

        @Synchronized fun open() {
            val listening = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1")).also { server = it }
            thread(isDaemon = true) {
                while (true) {
                    val from = try { listening.accept() } catch (_: java.io.IOException) { break }
                    val to = try { Socket("127.0.0.1", target) } catch (_: java.io.IOException) { from.close(); continue }
                    synchronized(this) { sockets += from; sockets += to }
                    pump(from, to)
                    pump(to, from)
                }
            }
        }

        private fun pump(from: Socket, to: Socket) = thread(isDaemon = true) {
            try { from.getInputStream().copyTo(to.getOutputStream()) } catch (_: java.io.IOException) {
            } finally { from.close(); to.close() }
        }

        @Synchronized fun close() {
            server?.close()
            server = null
            sockets.forEach { it.close() }
            sockets.clear()
        }
    }

    private companion object {
        const val RELAY_PORT = 18434
        const val SUM = "Add 4821 and 3777. Reply with only the number."
        const val NOTE = "Progress note"
    }
}
