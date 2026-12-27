package com.wangzan101.mika.coord

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.core.cap.sandbox.HelperJobs
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.task.TaskModelSnapshot
import java.util.UUID

class Helpers(private val app: MikaApp) {
    private val prefs = app.getSharedPreferences("task-helpers", 0)
    val jobs = HelperJobs()
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) { prefs.edit().putBoolean("enabled", value).apply() }

    suspend fun ask(question: String): String = app.agentSlots.working {
        require(enabled && question.isNotBlank())
        val model = checkNotNull(TaskModelSnapshot.capture(app.providers, ModelSession.of(UUID.randomUUID().toString())).main)
        val member = Member(MemberSpec("question", question, "local"), MemberPhase.working, 0, 0, false, "", "")
        val reply = RemoteAgent(mapOf(model.name to model)).turn(WorkInput(member, null, emptyList()))
        check(reply.kind == PostKind.fyi)
        reply.text
    }

    suspend fun start(id: String, command: String) {
        val project = checkNotNull(app.projects.get(id))
        require(enabled && command.isNotBlank() && app.sandboxState.status.value is SandboxStatus.Ready)
        jobs.start("${project.name}  ·  $command") {
            AndroidSandbox(SandboxDirs(app), { SandboxStatus.Ready(false) }, { emptyList() })
                .openProcess(WorkspaceKey.Project(id).wire, listOf("/bin/sh", "-c", command))
        }
    }
}
