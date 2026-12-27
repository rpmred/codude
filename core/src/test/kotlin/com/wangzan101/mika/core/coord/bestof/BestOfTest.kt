package com.wangzan101.mika.core.coord.bestof

import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.agents.AgentSlots
import com.wangzan101.mika.core.model.*
import com.wangzan101.mika.core.swarm.PostKind
import com.wangzan101.mika.core.workspace.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BestOfTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun armsCannotSendOrChangeOriginalEvenWhenModelRequestsIt() = runBlocking {
        val root = folder.newFolder("project")
        val original = root.resolve("result").apply { writeText("original") }
        val tree = SandboxTree()
        val arms = List(2) { WorkspaceBranch(root, folder.root.resolve("arm$it"), WorkspaceFileGate(NioFdSys), tree, 4096) }
        arms.forEach { it.fork() }
        val model = object : ChatModel by FakeModel() {
            override val name = "configured"
            var next = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                assertEquals(listOf("files"), tools.map { it.name })
                val part = when (next++) {
                    0 -> Part.ToolCall("a", "files", """{"action":"write","path":"result","content":"choice"}""")
                    1 -> Part.Text("written")
                    else -> Part.ToolCall("b", "channel_send_owner", """{"text":"unexpected"}""")
                }
                return ModelReply(listOf(part), if (part is Part.ToolCall) StopReason.ToolUse else StopReason.EndTurn, Usage(6, 2))
            }
        }
        val outputs = mutableMapOf<Int, PostKind>()
        BestOf(AgentSlots(1)).run("draft", arms, model) { i, result -> outputs[i] = result.kind }
        assertEquals(mapOf(0 to PostKind.fyi, 1 to PostKind.stuck), outputs)
        assertEquals("original", original.readText())
        assertTrue(arms[1].changes().isEmpty())
        assertTrue(arms[0].resolve(MergeChoice.Safe).applied)
        assertEquals("choice", original.readText())
    }
}
