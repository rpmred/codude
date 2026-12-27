package com.wangzan101.mika.acceptance

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.DeviceTaskState
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.run.ChildPhase
import com.wangzan101.mika.eval.EvalSites
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.task.testTasks
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * 真模型验收:派出去的子任务、群组成员真的照着派给它的活做。别的测试都用写好台词的假模型,看不出模型肯不肯照做。
 * 只在显式传参时运行:`-e liveChild true`,主模型先用 LiveRunTest#configureProvider 配好。
 * 不占主屏,不需要手机助手和无障碍服务;任务走 [TaskService] 的真实路径,网页用评测自带的模拟网站。
 */
class ChildLiveDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as MikaApp
    private val flags = FeatureFlags.get(context)
    private var ready = false
    private var swarm = false
    private var background = false

    @Before fun setUp() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveChild") == "true")
        swarm = flags.localSwarm()
        background = flags.backgroundAgents()
        ready = true
        testTasks.evalHooks.webAssetLoaders = EvalSites.loaders(instrumentation.context)
        testTasks.evalHooks.learnSkills = false
        testTasks.evalHooks.rememberMemory = false
    }

    @After fun tearDown() {
        if (!ready) return
        flags.setLocalSwarm(swarm)
        flags.setBackgroundAgents(background)
        flush()
        testTasks.evalHooks.reset()
    }

    /** The process is killed right after the last test, which drops writes that are still queued. */
    private fun flush() = check(context.getSharedPreferences("feature_flags", android.content.Context.MODE_PRIVATE).edit().commit())

    private fun report(text: String) = instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$text") })

    private fun runTask(goal: String, timeoutMs: Long = 420_000): TaskState {
        check(!DeviceTaskState.busy.value) { "another task is running" }
        val before = DeviceTaskState.conversationId.value
        val start = System.currentTimeMillis()
        TaskService.start(context, goal)
        while (DeviceTaskState.conversationId.value == before) {
            check(System.currentTimeMillis() - start < 30_000) { "task did not start" }
            Thread.sleep(100)
        }
        while (DeviceTaskState.busy.value) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                TaskService.cancel(context)
                error("task timed out in ${DeviceTaskState.state.value}")
            }
            Thread.sleep(200)
        }
        return DeviceTaskState.state.value.also { report("task after ${(System.currentTimeMillis() - start) / 1000}s: $it") }
    }

    @Test fun parallelChildrenDoTheirAssignments() {
        val known = app.childRuns.all().map { it.id }.toSet()
        runTask("Call spawn_agent once with exactly these three tasks, then tell me the three results. " +
            "Do not work any of them out yourself. " +
            "Task 1: \"Add 4821 and 3777. Reply with only the number.\" " +
            "Task 2: \"Write the word lantern backwards. Reply with only that word.\" " +
            "Task 3: \"Open $PAGE in the browser and reply with the title of the page exactly as written, untranslated.\"")
        val children = app.childRuns.all().filter { it.id !in known }
        children.forEach { report("child ${it.phase}: ${it.goal}\n  -> ${it.result}") }
        fun did(goal: String, answer: String) = children.any { it.goal.contains(goal) && it.phase == ChildPhase.Completed &&
            it.result.orEmpty().contains(answer, ignoreCase = true) }
        assertTrue("sum", did("4821", "8598"))
        assertTrue("reversed word", did("lantern", "nretnal"))
        assertTrue("page title", did(PAGE, TITLE))
    }

    @Test fun backgroundHelperFollowsItsRole() {
        // With both on, the model may add a team member instead, which has no free-form role.
        flags.setLocalSwarm(false)
        flags.setBackgroundAgents(true)
        val known = app.childRuns.all().map { it.id }.toSet()
        runTask("Use agent_start once with the name clerk, the role \"$ROLE\" and the goal \"Add 4821 and 3777.\" " +
            "Do not mention the role in the goal. Wait for the result of clerk, then tell me exactly what clerk answered. Do not work it out yourself.")
        val child = app.childRuns.all().single { it.id !in known }
        report("child ${child.phase}: ${child.goal}\n  -> ${child.result}")
        assertFalse("the role must reach the helper only as its role", MARK in child.goal)
        assertTrue("assignment", "8598" in child.result.orEmpty().replace(",", ""))
        assertTrue("role", MARK in child.result.orEmpty())
    }

    @Test fun swarmMembersFollowTheirBriefAndTheLead() {
        flags.setLocalSwarm(true)
        val known = app.swarms.store.archive().keys
        runTask("Use manage_swarm to add a member named adder with the brief \"Add 4821 and 3777. Reply with only the number.\" " +
            "Call swarm_wait until adder has posted its number. " +
            "Then use post_message with the body \"@adder New assignment: add 640 and 77 instead. Reply with only the number.\" " +
            "Call swarm_wait again until adder has posted a second number. Then tell me both numbers. Do not work them out yourself.")
        val id = app.swarms.store.archive().keys.single { it !in known }
        val posts = app.swarms.store.read(id, 0).map { it.post }
        posts.forEach { report("post ${it.author} ${it.kind}: ${it.body}") }
        val board = app.swarms.store.snapshot(id)
        report("members ${board.members.map { "${it.spec.name}=${it.phase}" }}, tokens ${board.used}")
        val answers = posts.filter { it.author == "adder" }.map { it.body }
        assertTrue("brief", answers.any { "8598" in it.replace(",", "") })
        assertTrue("lead's update", answers.any { "717" in it })
        assertTrue("tokens counted", board.used > 0)
    }

    private companion object {
        const val PAGE = "https://shop.mika-eval.test/help.html"
        const val TITLE = "帮助中心"
        const val MARK = "Checked by the clerk."
        const val ROLE = "Office clerk. End every answer with the sentence: $MARK"
    }
}
