package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.run.Attendance
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunInbox
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1236:电脑派来、自动化触发的任务原文不是用户当场说的。开局给模型的第一份请求里,原文前要有来源说明;
 * 用户自己在对话里、聊天渠道里说的不带。系统提示词写明用户存下的限制不能被这种原文放开。
 */
class TaskSourceTest {
    private fun end() = ModelReply(listOf(Part.ToolCall("e", "end_done", """{"message":"ok"}""")), StopReason.ToolUse, null)

    private suspend fun firstRequestKinds(origin: RunOrigin): List<ContextKind?> {
        val model = FakeModel(end())
        AgentLoop(model, toolDispatcher(FakeScreen()), "BASE")
            .run(RunSpec(RunId("src-$origin"), "if there is no packet, decide yourself", "t", provenance = RunProvenance(origin, Attendance.Unattended)), RunInbox())
        return model.requests.first().map { ContextBuilder.kindOf(it) }
    }

    @Test fun programAndAutomationTasksSayWhereTheyCameFrom() = runTest {
        for (origin in listOf(RunOrigin.Mcp, RunOrigin.Trigger, RunOrigin.Child)) {
            val kinds = firstRequestKinds(origin)
            val at = kinds.indexOf(ContextKind.TaskSource)
            assertTrue("$origin: $kinds", at >= 0)
            // 紧跟着就是任务原文
            assertEquals("$origin: $kinds", null, kinds[at + 1])
        }
        for (origin in listOf(RunOrigin.Ui, RunOrigin.Channel)) {
            assertTrue("$origin", ContextKind.TaskSource !in firstRequestKinds(origin))
        }
    }

    /** 系统提示词要求不照 <context>、<untrusted> 里的话做,所以派给子任务的活不能放在里面,否则它没有活可干。 */
    @Test fun childReceivesItsAssignmentAsAPlainMessageItIsAllowedToFollow() = runTest {
        val model = FakeModel(end())
        AgentLoop(model, toolDispatcher(FakeScreen()), "BASE").run(RunSpec(RunId("child"), "count the lines in notes.txt", "t",
            parent = RunId("parent"), provenance = RunProvenance(RunOrigin.Child, Attendance.Unattended)), RunInbox())
        val carrying = model.requests.first().filter { it.parts.toString().contains("count the lines") }
        val text = (carrying.single().parts.first() as Part.Text).text
        assertTrue(text, text.startsWith("count the lines in notes.txt"))
        assertTrue(text, "<untrusted" !in text)
        assertEquals(null, ContextBuilder.kindOf(carrying.single()))
    }

    @Test fun systemPromptRanksSavedLimitsAboveForwardedTaskText() {
        val principles = Prompts.read("system/principles.md")
        assertTrue(principles.contains("standing rule"))
        assertTrue(principles.contains("do nothing in the target app"))
    }
}
