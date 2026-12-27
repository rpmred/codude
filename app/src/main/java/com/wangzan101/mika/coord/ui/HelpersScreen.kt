package com.wangzan101.mika.coord.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.ui.components.*
import kotlinx.coroutines.*

@Composable
internal fun HelpersScreen(back: () -> Unit) {
    val app = LocalContext.current.applicationContext as MikaApp
    val helpers = app.helpers
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(helpers.enabled) }
    var question by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var project by remember { mutableStateOf("") }
    val projects by app.projects.projects.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var jobs by remember { mutableStateOf(helpers.jobs.snapshots()) }
    LaunchedEffect(helpers) {
        while (isActive) {
            jobs = helpers.jobs.snapshots()
            delay(700)
        }
    }
    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try { withContext(Dispatchers.IO) { block() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false; jobs = helpers.jobs.snapshots() }
        }
    }
    PageScaffold(stringResource(R.string.helpers_title), back) {
        Column(Modifier.fillMaxWidth().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.helpers_title), Modifier.weight(1f))
                MikaSwitch(enabled, { helpers.enabled = it; enabled = it }, enabled = !busy && jobs.none { it.running })
            }
            if (!enabled) return@Column
            MikaTextField(question, { question = it }, enabled = !busy, label = { Text(stringResource(R.string.helpers_question)) })
            MikaButton(stringResource(R.string.browser_ask_menu), {
                answer = ""
                perform { answer = helpers.ask(question) }
            }, enabled = !busy && question.isNotBlank())
            if (answer.isNotBlank()) SelectionContainer { Text(answer) }
            HorizontalDivider()
            Text(stringResource(R.string.helpers_detail))
            for (p in projects) Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(project == p.id, { project = p.id }, enabled = !busy)
                Text(p.name)
            }
            MikaTextField(command, { command = it }, enabled = !busy, label = { Text("sh") })
            MikaButton(stringResource(R.string.agent_start), { perform { helpers.start(project, command) } },
                enabled = !busy && command.isNotBlank() && projects.any { it.id == project })
            if (busy) Text(stringResource(R.string.task_running))
            if (failed) Text(stringResource(R.string.swarm_error), color = MaterialTheme.colorScheme.error)
            for (job in jobs) {
                HorizontalDivider()
                Text(job.command)
                if (job.running) TextButton({ helpers.jobs.stop(job.id) }) { Text(stringResource(R.string.agent_stop)) }
                else Text(if (job.stopped) stringResource(R.string.swarm_stopped) else "exit  ${job.exit ?: "?"}")
                SelectionContainer { Text(job.output) }
            }
            if (jobs.any { !it.running }) TextButton({ helpers.jobs.clear() }) { Text(stringResource(R.string.clear)) }
        }
    }
}
