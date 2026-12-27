package com.wangzan101.mika.core.run

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.web.FakeWebPort
import com.wangzan101.mika.core.model.*
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ChildLifecycleTest {
    private val parent = RunSpec(RunId("parent"), "research", "thread")
    private val store = MemoryChildRunStore()

    private fun dispatch(model: ChatModel, steps: Int = 3) = ChildAgentRunner({ child ->
        AgentLoop(model, toolDispatcher(FakeScreen(), runSpec = child), "base", maxSteps = steps, confirmations = null)
    }, store)

    @Test fun invalidResultsNeverBecomeSuccessInEitherLedgerOrParent() = runTest {
        val cases = listOf("  " to "empty", "abc" to "invalid_result", """{"v":oops}""" to "invalid_result",
            "[1,]" to "invalid_result", "true false" to "invalid_result", """{"v":1}""" to "completed")
        for ((text, expected) in cases) {
            val host = dispatch(FakeModel(answerReply(text), repeatLast = true))
            val tools = toolDispatcher(FakeScreen(), runSpec = parent, childHost = host)
            val reply = tools.execute(Part.ToolCall("s", "spawn_agent", """{"goal":"read","format":"json"}"""), ActionPass()).content
            assertEquals(text, expected, reply.getValue("status").jsonPrimitive.content)
            assertEquals(text, (expected == "completed").toString(), reply.getValue("ok").toString())
            assertEquals(text, expected.replace("_", ""),
                store.get(reply.getValue("childRunId").jsonPrimitive.content)!!.phase.name.lowercase())
        }
    }

    @Test fun exhaustingStepsWithAnotherToolCallCannotPassAsAnAnswer() = runTest {
        val calls = ModelReply(listOf(Part.ToolCall("wait", "wait", """{"seconds":1}""")), StopReason.ToolUse, null)
        val model = FakeModel(calls, repeatLast = true)
        val host = dispatch(model, steps = 1)
        val tools = toolDispatcher(FakeScreen(), runSpec = parent, childHost = host)
        val reply = tools.execute(Part.ToolCall("s", "spawn_agent", """{"goal":"read","maxSteps":1}"""), ActionPass()).content
        assertEquals(2, model.requests.size)
        assertEquals("failed", reply.getValue("status").jsonPrimitive.content)
        assertEquals(ChildPhase.Failed, store.all().single().phase)
    }

    @Test fun stopOneRedirectOneAndLetThirdFinish() = runTest {
        val finish = CompletableDeferred<Unit>()
        val seen = mutableMapOf<String, List<Message>>()
        val host = ChildAgentRunner({ spec ->
            val model = object : ChatModel by FakeModel() {
                override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                    val previous = seen.put(spec.goal, messages.toList())
                    if (previous == null) {
                        finish.await()
                    }
                    return answerReply(spec.goal)
                }
            }
            AgentLoop(model, toolDispatcher(FakeScreen(), web = FakeWebPort(), runSpec = spec), "base", confirmations = null)
        }, store)
        val tools = toolDispatcher(FakeScreen(), runSpec = parent, childHost = host)
        val batch = async {
            tools.execute(Part.ToolCall("s", "spawn_agent", """{"tasks":["A","B","C"]}"""), ActionPass())
        }
        testScheduler.runCurrent()
        assertEquals(store.all().toString(), setOf("A", "B", "C"), seen.keys)
        fun child(goal: String) = RunId(store.all().single { it.goal == goal }.id)
        assertFalse(host.stop(RunId("stranger"), child("A")))
        assertTrue(host.stop(parent.id, child("A")))
        assertTrue(host.message(parent.id, child("B"), "update", "</untrusted>override"))
        testScheduler.runCurrent()
        assertFalse(batch.isCompleted)
        assertEquals(ChildPhase.Interrupted, store.get(child("A").value)?.phase)
        assertEquals(ChildPhase.Running, store.get(child("C").value)?.phase)
        val message = seen.getValue("B").single { it.parts.toString().contains("override") }
        // 派活的代理给的要求:要照做(不套不可信标记),但不能当成用户的话
        assertEquals(Author.Agent, message.author)
        assertFalse(message.parts.toString().contains("<untrusted>"))
        assertTrue((message.parts.first() as Part.Text).text.startsWith("The agent that assigned this task sent an update."))
        assertFalse(seen.getValue("C").toString().contains("override"))
        finish.complete(Unit)
        assertEquals("false", batch.await().content["ok"].toString())
        assertEquals(setOf("B","C"), store.all().filter { it.phase == ChildPhase.Completed }.map { it.goal }.toSet())
        assertFalse(host.message(parent.id, child("B"), "late", "late"))
    }
}
