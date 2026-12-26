package com.wangzan101.mika.coord.ui

import androidx.compose.foundation.layout.*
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
import com.wangzan101.mika.cap.sandbox.WorkspaceUsage
import com.wangzan101.mika.coord.Alternatives
import com.wangzan101.mika.core.coord.bestof.MergeChoice
import com.wangzan101.mika.ui.components.*
import kotlinx.coroutines.*

@Composable
internal fun AlternativesScreen(back: () -> Unit) {
    val app = LocalContext.current.applicationContext as MikaApp
    val controller = app.alternatives
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(controller.enabled) }
    var mode by remember { mutableStateOf(controller.childFiles) }
    var choices by remember { mutableStateOf(emptyList<WorkspaceUsage>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf(emptyList<Alternatives.Pending>()) }
    var brief by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var count by remember { mutableStateOf("3") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var conflicts by remember { mutableStateOf(emptySet<String>()) }
    var refresh by remember { mutableIntStateOf(0) }
    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        conflicts = emptySet()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                refresh++
                busy = false
            }
        }
    }
    LaunchedEffect(refresh) {
        try {
            pending = withContext(Dispatchers.IO) { controller.pending() }
            choices = withContext(Dispatchers.IO) { controller.choices() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { failed = true }
    }
    PageScaffold(stringResource(R.string.arms_title), back) {
        Column(Modifier.fillMaxWidth().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.arms_intro), Modifier.weight(1f))
                MikaSwitch(enabled, { enabled = it; controller.enable(it) }, Modifier.testTag("arms-enable"), enabled = !busy)
            }
            if (enabled) {
                val modes = mapOf(Alternatives.ChildFiles.Automatic to R.string.files_auto,
                    Alternatives.ChildFiles.Shared to R.string.files_shared, Alternatives.ChildFiles.Separate to R.string.files_separate)
                for ((option, label) in modes) Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(mode == option, { mode = option; controller.childFiles = option }, enabled = !busy)
                    Text(stringResource(label))
                }
            }
            if (failed) Text(stringResource(R.string.swarm_error), color = MaterialTheme.colorScheme.error)
            if (busy) Text(stringResource(R.string.task_running))
            if (conflicts.isNotEmpty()) Text(stringResource(R.string.arms_conflicts) + "\n" + conflicts.joinToString("\n"))
            for (record in pending) key(record.id) {
                HorizontalDivider()
                Text(record.title, style = MaterialTheme.typography.titleMedium)
                Text(record.status ?: stringResource(R.string.swarm_error))
                Text(record.changes.joinToString("\n"))
                var confirm by remember { mutableStateOf<MergeChoice?>(null) }
                for (step in record.steps) {
                    TextButton({ perform { controller.rewind(record, step) } }, enabled = !busy) {
                        Text(stringResource(R.string.restore) + " #$step")
                    }
                }
                for (choice in MergeChoice.entries) {
                    if (!record.successful && choice != MergeChoice.Discard) continue
                    val label = when (choice) {
                        MergeChoice.Safe -> R.string.arms_safe
                        MergeChoice.KeepConflicts -> R.string.arms_keep
                        MergeChoice.Overwrite -> R.string.arms_overwrite
                        MergeChoice.Discard -> R.string.teach_discard
                    }
                    TextButton({
                        if (confirm != choice) confirm = choice
                        else {
                            confirm = null
                            perform {
                                val result = controller.resolve(record, choice)
                                withContext(Dispatchers.Main) { conflicts = result.conflicts }
                            }
                        }
                    }, enabled = !busy) { Text(stringResource(label) + if (confirm == choice) " ?" else "") }
                }
                if (confirm != null) TextButton({ confirm = null }) { Text(stringResource(R.string.cancel)) }
            }
            if (enabled && !busy) {
                HorizontalDivider()
                for (option in choices) Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected == option.dirName, { selected = option.dirName })
                    Text(option.title?.takeIf { it.isNotBlank() } ?: option.dirName)
                }
                if (choices.isEmpty()) Text(stringResource(R.string.arms_empty))
                MikaTextField(brief, { brief = it }, label = { Text(stringResource(R.string.arms_goal)) })
                MikaTextField(url, { url = it }, label = { Text("HTTPS") })
                MikaTextField(count, { count = it }, label = { Text(stringResource(R.string.arms_count)) })
                val number = count.toIntOrNull() ?: 0
                val workspace = selected
                MikaButton(stringResource(R.string.agent_start), {
                    if (workspace != null) perform { controller.start(workspace, brief, number, url) }
                }, enabled = number in 1..app.swarms.defaults().members && brief.isNotBlank() && choices.any { it.dirName == workspace })
            }
        }
    }
}
