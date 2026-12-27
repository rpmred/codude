package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.*
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.Verb
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RunHooksTest {
    @Test fun failedRequiredHooksPreventRequestsOrEffectsAndNeverRepeatACompletedEffect() = runTest {
        for (blocked in HookEvent.entries + listOf(null)) {
            val screen = FakeScreen()
            val model = FakeModel(ModelReply(listOf(Part.ToolCall("op", "phone_launch_app", """{"package":"com.x"}""")),
                StopReason.ToolUse, null), answerReply("opened"))
            val dispatcher = toolDispatcher(screen)
            val events = mutableListOf<HookEvent>()
            dispatcher.runHooks = RunHooks(HookEvent.entries.map { event ->
                Hook(event, true) { events += event; if (event == blocked) error("failed hook"); true }
            } + Hook(HookEvent.beforeTool, false) { throw java.io.IOException() })
            val end = AgentLoop(model, dispatcher, "base", maxSteps = 3).run("open X")
            val invoked = blocked in listOf(null, HookEvent.afterTool, HookEvent.afterSession)
            assertEquals("$blocked: $events $end", if (invoked) 1 else 0, screen.calls.size)
            if (blocked == null) {
                assertTrue(end is TaskState.Succeeded)
                assertEquals(HookEvent.entries.toSet(), events.toSet())
            } else {
                assertTrue("$blocked: $events $end", end is TaskState.Failed)
                if (blocked in listOf(HookEvent.beforeSession, HookEvent.beforeModel)) assertTrue(model.requests.isEmpty())
            }
        }
    }

    @Test fun untrustedDestinationsAndUnavailableChecksFailClosed() = runTest {
        val destination = buildJsonObject { put("to", "unknown@example.org") }
        val checks = SourceChecks("send to owner@example.org")
        checks.observe(Verb.ReadPage, destination)
        assertEquals(100, checks.score(destination))
        assertEquals(0, checks.score(buildJsonObject { put("to", "owner@example.org") }))
        for (policy in listOf(checks, SourceChecks("text") { null }, SourceChecks("text") { error("offline") })) {
            val hooks = RunHooks(safety = policy)
            hooks.before("read", Risk.Read, destination)
            try {
                hooks.before("send", Risk.External, destination)
                fail("external action was allowed")
            } catch (_: HookBlocked) {}
        }
    }
}
