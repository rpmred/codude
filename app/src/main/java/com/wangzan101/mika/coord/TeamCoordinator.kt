package com.wangzan101.mika.coord

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.coord.teamwork.*
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.miniapp.AndroidSqlDb
import com.wangzan101.mika.task.TaskModelSnapshot
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TeamCoordinator(private val app: MikaApp) {
    private val lock = Mutex()
    private val journal by lazy { TeamJournal(AndroidSqlDb(app.noBackupFilesDir.resolve("team.db"), false)) }
    private val prefs = app.getSharedPreferences("teamwork", 0)
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) { prefs.edit().putBoolean("enabled", value).apply() }

    fun current(): TeamState? = prefs.getString("current", null)?.let(journal::read)

    suspend fun run(template: String, brief: String, previous: TeamState?, show: (TeamState) -> Unit) = lock.withLock {
        require(enabled)
        var state = if (previous != null) journal.takeover(previous) else {
            journal.create(TeamTemplates.all.getValue(template), brief, app.swarms.defaults().tokens)
                .also { check(prefs.edit().putString("current", it.id).commit()) }
        }
        show(state)
        while (enabled && !state.complete && !state.blocked) {
            state = journal.step(state) { stage, prompt ->
                app.agentSlots.working {
                    val models = TaskModelSnapshot.capture(app.providers, ModelSession.of("${state.id}/${stage.role}"))
                    val model = if (state.plan == TeamTemplates.all["light"]) models.light ?: models.main else models.main
                    val role = if (stage.review) MemberRole.verifier else MemberRole.worker
                    val spec = MemberSpec(stage.role, prompt, "local", role)
                    val worker = Member(spec, MemberPhase.working, 0, 0, false, "", "")
                    RemoteAgent(listOfNotNull(model).associateBy { it.name }).turn(WorkInput(worker, null, emptyList()))
                }
            }
            show(state)
        }
    }
}
