package com.wangzan101.mika.coord

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.coord.workflow.*
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.miniapp.AndroidSqlDb
import com.wangzan101.mika.task.TaskModelSnapshot
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class SavedWorkflow(val plan: Workflow, val id: String)

class WorkflowRunner(private val app: MikaApp) {
    private val lock = Mutex()
    private val journal by lazy { WorkflowJournal(AndroidSqlDb(app.noBackupFilesDir.resolve("workflow.db"), false)) }
    private val file = app.noBackupFilesDir.resolve("workflow.json")
    private val flags = app.getSharedPreferences("workflows", 0)
    var enabled: Boolean
        get() = flags.getBoolean("enabled", false)
        set(value) { flags.edit().putBoolean("enabled", value).apply() }

    fun saved(): SavedWorkflow? {
        if (!file.exists()) return null
        val data = Json.parseToJsonElement(file.readText()).jsonObject
        return SavedWorkflow(Workflow(data.getValue("script").jsonPrimitive.content,
            data.getValue("grants").jsonArray.map { it.jsonPrimitive.content }.toSet(),
            data.getValue("tokens").jsonPrimitive.long), data.getValue("id").jsonPrimitive.content)
    }

    suspend fun run(plan: Workflow, resume: String?): String = lock.withLock {
        check(enabled && app.sandboxState.status.value is SandboxStatus.Ready)
        val id = resume ?: journal.approve(plan).also { id ->
            val document = buildJsonObject {
                put("id", id)
                put("script", plan.script)
                put("grants", JsonArray(plan.grants.map(::JsonPrimitive)))
                put("tokens", plan.tokens)
            }
            check(AtomicFiles.write(file, document.toString(), durable = true))
        }
        val models = TaskModelSnapshot.capture(app.providers, ModelSession.of(id))
        val agent = RemoteAgent(listOfNotNull(models.main).associateBy { it.name })
        val bridge = journal.bridge(id, plan) { prompt ->
            check(enabled)
            app.agentSlots.working {
                val worker = Member(MemberSpec("workflow", prompt, "local"), MemberPhase.working, 0, 0, false, "", "")
                agent.turn(WorkInput(worker, null, emptyList()))
            }
        }
        val result = execute(SandboxDirs(app), id, plan, bridge)
        check(result.exitCode == 0 && !result.timedOut && !result.killedBySystem && !result.network && result.droppedBytes == 0L)
        result.output
    }

    companion object {
        internal suspend fun execute(
            dirs: SandboxDirs, id: String, plan: Workflow, bridge: WorkflowBridge,
        ) = AndroidSandbox(dirs, { SandboxStatus.Ready(network = false) }, { emptyList() }, bridges = true)
            .runWithPhone("workflow-$id", listOf("/usr/bin/python3", "-I", "-c", WorkflowJournal.python(plan)),
                null, 300_000, {}, bridge::call)
    }
}
