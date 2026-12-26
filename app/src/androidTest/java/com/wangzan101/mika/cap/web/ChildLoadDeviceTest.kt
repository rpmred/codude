package com.wangzan101.mika.cap.web

import android.os.BatteryManager
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewAssetLoader
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.web.PageRead
import com.wangzan101.mika.core.model.*
import com.wangzan101.mika.core.run.*
import com.wangzan101.mika.task.FileChildRunStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Test
import java.io.File

/** 真机负载探针。等所有子任务各自的网页加载完才取样，再检查收尾释放了全部标签。 */
class ChildLoadDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val battery = context.getSystemService(BatteryManager::class.java)

    @Test fun concurrentBrowsers() = runBlocking {
        for (count in listOf(1, 2, 4)) withTimeout(90_000) { measure(count) }
    }

    private suspend fun measure(count: Int) = coroutineScope {
        val metrics = context.resources.displayMetrics
        val loader = WebViewAssetLoader.Builder().addPathHandler("/assets/",
            WebViewAssetLoader.AssetsPathHandler(instrumentation.context)).build()
        val ledger = File.createTempFile("load", ".json", context.cacheDir).apply { writeText("[]") }
        val ready = Channel<LazyWebPort>(count)
        val finish = CompletableDeferred<Unit>()
        val runner = ChildAgentRunner({ spec, resources ->
            val web = WebStack.childPort(context, spec.id.value, metrics.widthPixels, metrics.heightPixels,
                metrics.densityDpi, resources, listOf(loader))
            val url = "https://appassets.androidplatform.net/assets/web-fixtures/digest.html?child=${spec.id.value}"
            val model = object : ChatModel {
                override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128000,
                    reasoning = false, groundingVerified = true)
                var first = true
                override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                    if (first) {
                        first = false
                        return ModelReply(listOf(Part.ToolCall("go", "web_navigate", """{"url":"$url"}""")), StopReason.ToolUse, null)
                    }
                    val page = web.read(PageRead(maxChars = 2000, offset = 0, lazy = false))
                    check(page.url == url) { "Expected $url, got ${page.url}" }
                    ready.send(web)
                    finish.await()
                    return ModelReply(listOf(Part.Text(page.url)), StopReason.EndTurn, null)
                }
            }
            AgentLoop(model, toolDispatcher(web, web = web, runSpec = spec), "Read the page.", confirmations = null, maxSteps = 3)
        }, FileChildRunStore(ledger))
        fun sample(stage: String) {
            Log.i("ChildLoad", "children=$count stage=$stage ms=${SystemClock.elapsedRealtime()} pssKiB=${Debug.getPss()} " +
                "charging=${battery.isCharging} chargeUAh=${battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)} " +
                "currentUA=${battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)}")
        }
        try {
            sample("start")
            val jobs = List(count) { i -> async(Dispatchers.Default) {
                val spec = RunSpec(RunId("browser-$i"), "Read fixture $i", "probe",
                    provenance = RunProvenance(RunOrigin.Child, Attendance.Unattended), parent = RunId("benchmark"),
                    capabilities = setOf("web"), parallelChild = true)
                runner.spawn(spec, null)
            } }
            val ports = List(count) { ready.receive() }
            check(ports.all { it.tabs().size == 1 })
            sample("loaded")
            delay(5000)
            sample("held")
            finish.complete(Unit)
            jobs.awaitAll().forEach { check(it.phase == ChildPhase.Completed) { it } }
            check(ports.all { it.tabs().isEmpty() })
            sample("released")
        } finally {
            finish.cancel()
            ledger.delete()
        }
    }
}
