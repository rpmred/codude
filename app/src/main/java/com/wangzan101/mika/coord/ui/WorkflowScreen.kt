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
import com.wangzan101.mika.coord.SavedWorkflow
import com.wangzan101.mika.core.coord.workflow.Workflow
import com.wangzan101.mika.ui.components.*
import kotlinx.coroutines.*

@Composable
internal fun WorkflowScreen(back: () -> Unit) {
    val app = LocalContext.current.applicationContext as MikaApp
    val controller = app.workflows
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(controller.enabled) }
    var running by remember { mutableStateOf(false) }
    var previous by remember { mutableStateOf<SavedWorkflow?>(null) }
    var text by remember { mutableStateOf("") }
    var tokens by remember { mutableStateOf(app.swarms.defaults().tokens.toString()) }
    var agent by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(controller) {
        try {
            previous = withContext(Dispatchers.IO) { controller.saved() }
            previous?.plan?.let {
                text = it.script
                tokens = it.tokens.toString()
                agent = "agent" in it.grants
            }
        } catch (_: java.io.IOException) { failed = true }
        catch (_: IllegalArgumentException) { failed = true }
        ready = true
    }
    val plan = remember(text, tokens, agent) {
        tokens.toLongOrNull()?.let { runCatching { Workflow(text, if (agent) setOf("agent") else emptySet(), it) }.getOrNull() }
    }
    fun run(id: String?) {
        val approved = plan ?: return
        if (running) return
        running = true
        failed = false
        output = ""
        scope.launch {
            try {
                output = withContext(Dispatchers.IO) { controller.run(approved, id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                running = false
                previous = withContext(Dispatchers.IO) { controller.saved() }
            }
        }
    }
    PageScaffold(stringResource(R.string.flow_title), back) {
        Column(Modifier.fillMaxWidth().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.flow_description), Modifier.weight(1f))
                MikaSwitch(enabled, { controller.enabled = it; enabled = it }, Modifier.testTag("workflows"), enabled = !running)
            }
            if (enabled && ready) {
                MikaTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 180.dp), enabled = !running,
                    label = { Text("Python 3") })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(agent, { agent = it }, enabled = !running)
                    Text(stringResource(R.string.flow_grant))
                }
                if (agent) {
                    Text("agent(step, prompt, format='text')")
                    MikaTextField(tokens, { tokens = it }, enabled = !running, label = { Text(stringResource(R.string.swarm_tokens)) })
                }
                if (running) Text(stringResource(R.string.task_running))
                if (previous != null && previous?.plan == plan) {
                    MikaButton(stringResource(R.string.flow_resume), { run(previous!!.id) }, enabled = !running)
                }
                MikaButton(stringResource(R.string.flow_approve), { run(null) }, enabled = !running && plan != null)
                if (output.isNotBlank()) SelectionContainer { Text(output) }
            }
            if (failed) Text(stringResource(R.string.swarm_error), color = MaterialTheme.colorScheme.error)
        }
    }
}
