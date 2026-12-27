package com.wangzan101.mika.swarm

import android.webkit.WebResourceResponse
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewAssetLoader
import com.wangzan101.mika.cap.web.WebStack
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agents.*
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.web.PageRead
import com.wangzan101.mika.core.model.*
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.run.*
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.miniapp.AndroidSqlDb
import com.wangzan101.mika.swarm.ui.BoardScreen
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.random.Random

class SwarmDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun control(tag: String): SemanticsNodeInteraction {
        val node = compose.onNodeWithTag(tag, useUnmergedTree = true)
        compose.waitUntil(5_000) { node.performScrollTo().isDisplayed() }
        return node.assertIsDisplayed()
    }

    @Test fun replaceMidTurnAndCollectThreePrivateWebValues() = runBlocking {
        val file = File.createTempFile("board", ".db", context.cacheDir)
        try {
            AndroidSqlDb(file, false).use { sql ->
                withTimeout(90_000) { exercise(sql) }
            }
        } finally {
            android.database.sqlite.SQLiteDatabase.deleteDatabase(file)
        }
    }

    private suspend fun exercise(sql: AndroidSqlDb) = coroutineScope {
        val values = List(3) { Random.nextInt(100000, 999999) }
        val assets = WebViewAssetLoader.Builder().addPathHandler("/team/") { key ->
            val html = "<html><body><main>Reading ${values[key.toInt()]}</main></body></html>"
            WebResourceResponse("text/html", "UTF-8", html.byteInputStream())
        }.build()
        val metrics = context.resources.displayMetrics
        val ledger = AgentLedger(sql)
        val store = SqliteSwarmStore(sql, "local")
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val runner = ChildAgentRunner({ child, resources ->
            val web = WebStack.childPort(context, child.id.value, metrics.widthPixels, metrics.heightPixels,
                metrics.densityDpi, resources, listOf(assets))
            val key = child.goal.substringAfterLast(" ")
            val url = "https://appassets.androidplatform.net/team/$key"
            val model = object : ChatModel {
                override val capabilities = Capabilities(true, false, 128000, false)
                override val name = child.workerModel ?: "main"
                var first = true
                override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                    if (key == "cancel") {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    finish.await()
                    if (first) {
                        first = false
                        return ModelReply(listOf(Part.ToolCall("go", "web_navigate", """{"url":"$url"}""")),
                            StopReason.ToolUse, Usage(10, 4))
                    }
                    val page = web.read(PageRead(maxChars = 2000, offset = 0, lazy = false))
                    check(page.url == url)
                    val value = Regex("Reading ([0-9]+)").find(page.text)!!.groupValues[1]
                    return ModelReply(listOf(Part.Text("Reading $value")), StopReason.EndTurn, Usage(20, 6))
                }
            }
            AgentLoop(model, toolDispatcher(web, web = web, runSpec = child), "Read the page.", confirmations = null, maxSteps = 3)
        }, ledger)
        val parent = RunSpec(RunId("test"), "Collect three readings", "test")
        val session = AgentSession(parent, RunInbox(), runner, CoroutineScope(coroutineContext + Dispatchers.Default),
            ledger, AgentSlots(3), setOf("main", "light")).withSwarm(store, Limits(working = 1), false).swarm!!
        fun add(name: String, key: String) = session.add(name, "read $key", MemberRole.worker, emptySet(), "main")
        add("cancelled", "cancel")
        entered.await()
        add("first", "0")
        add("second", "1")
        // Only generated test data is shown. Leave the keyguard in place.
        compose.runOnUiThread {
            compose.activity.setShowWhenLocked(true)
            compose.activity.setTurnScreenOn(true)
            compose.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        compose.setContent { BoardScreen(store, "test", session) {} }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("model-first").fetchSemanticsNodes().isNotEmpty() }
        control("model-first").performClick()
        compose.onNodeWithText("light").performClick()
        session.state.first { it.members.single { m -> m.spec.name == "first" }.desiredModel == "light" }
        control("working").performTextReplacement("3")
        control("members").performTextReplacement("4")
        control("tokens").performTextReplacement("1000")
        control("save-limits").performClick()
        session.state.first { it.members.count { m -> m.phase == MemberPhase.working } == 3 }
        assertEquals(Limits(3, 4, 1000), store.limits("test"))
        control("stop-cancelled").performClick()
        session.state.first { it.members.any { m -> m.phase == MemberPhase.stopped } }
        add("replacement", "2")
        control("message").performTextReplacement("Collect readings")
        control("post").performClick()
        session.state.first { it.head == 1L }
        finish.complete(Unit)
        session.state.first { !it.busy }
        val results = session.unread()
        assertEquals(listOf(1L, 2L, 3L, 4L), results.map { it.seq })
        assertEquals("Collect readings", results.first().post.body)
        assertEquals(values.sorted(), results.drop(1).map { it.post.body.substringAfter("Reading ").toInt() }.sorted())
        assertEquals(120L, store.used("test"))
        assertEquals("light", store.members("test").single { it.spec.name == "first" }.appliedModel)
        for (value in values) compose.onNodeWithText("Reading $value").performScrollTo().assertIsDisplayed()
        assertEquals(1, ledger.children("test").count { it.phase == ChildPhase.Interrupted })
    }
}
