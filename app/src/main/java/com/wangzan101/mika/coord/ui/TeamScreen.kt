package com.wangzan101.mika.coord.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.coord.teamwork.TeamState
import com.wangzan101.mika.ui.components.*
import kotlinx.coroutines.*

@Composable
internal fun TeamScreen(back: () -> Unit) {
    val context = LocalContext.current
    val controller = remember { (context.applicationContext as MikaApp).teams }
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(controller.enabled) }
    var running by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf("code") }
    var text by remember { mutableStateOf("") }
    var state by remember { mutableStateOf<TeamState?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(controller) { state = withContext(Dispatchers.IO) { controller.current() } }
    fun run(previous: TeamState?) {
        if (running) return
        val template = selected
        val input = text
        running = true
        failed = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { controller.run(template, input, previous) { state = it } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { failed = true }
            finally { running = false }
        }
    }
    PageScaffold(stringResource(R.string.teams_title), back) {
        Column(Modifier.fillMaxWidth().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.teams_intro), Modifier.weight(1f))
                MikaSwitch(enabled, { controller.enabled = it; enabled = it }, Modifier.testTag("teams"), enabled = !running)
            }
            if (enabled) {
                val choices = mapOf("goal" to R.string.team_goal, "code" to R.string.teams_code, "light" to R.string.teams_light,
                    "document" to R.string.teams_document, "research" to R.string.teams_research, "errands" to R.string.teams_errands)
                for ((key, label) in choices) Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected == key, { selected = key }, enabled = !running)
                    Text(stringResource(label))
                }
                MikaTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 140.dp),
                    enabled = !running, label = { Text(stringResource(R.string.arms_goal)) })
                MikaButton(stringResource(R.string.agent_start), { run(null) }, enabled = !running && text.isNotBlank())
            }
            if (failed) Text(stringResource(R.string.swarm_error), color = MaterialTheme.colorScheme.error)
            state?.let { team ->
                HorizontalDivider()
                Text(team.brief)
                Text(stringResource(R.string.swarm_tokens) + "  ${team.used} / ${team.limit}")
                Text("${team.position} / ${team.plan.stages.size}")
                if (team.complete) Text(stringResource(R.string.teams_approved))
                else if (team.blocked) Text(stringResource(R.string.swarm_stuck))
                else if (running) Text(stringResource(R.string.task_running))
                else if (enabled) MikaButton(stringResource(R.string.flow_resume), { run(team) })
                if (team.draft.isNotBlank()) SelectionContainer { Text(team.draft) }
                if (team.feedback.isNotBlank()) Text(team.feedback)
            }
        }
    }
}
