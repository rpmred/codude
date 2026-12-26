package com.wangzan101.mika.coord.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import com.wangzan101.mika.coord.SourceSearch
import com.wangzan101.mika.core.search.LocalSources
import com.wangzan101.mika.ui.components.*
import kotlinx.coroutines.*

@Composable
internal fun SourcesScreen(back: () -> Unit) {
    val app = LocalContext.current.applicationContext as MikaApp
    val controller = remember { SourceSearch(app) }
    var enabled by remember { mutableStateOf(controller.enabled) }
    var query by remember { mutableStateOf("") }
    var workers by remember { mutableStateOf(true) }
    var files by remember { mutableStateOf(emptyList<Uri>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    val projects by app.projects.projects.collectAsState()
    val project = projects.firstOrNull { it.id == selected }
    val scope = rememberCoroutineScope()
    var result by remember(query, workers, files, project, enabled) { mutableStateOf<LocalSources?>(null) }
    var path by remember(project) { mutableStateOf("") }
    var report by remember(project, enabled, path) { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        failed = it.size > 16
        files = if (failed) emptyList() else it
    }
    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        result = null
        report = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    fun search(expand: Boolean) = perform {
        result = withContext(Dispatchers.IO) { controller.find(query, workers, project?.id, files, expand) }
    }
    PageScaffold(stringResource(R.string.sources_title), back) {
        Column(Modifier.fillMaxWidth().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.sources_title), Modifier.weight(1f))
                MikaSwitch(enabled, { controller.enabled = it; enabled = it }, enabled = !busy)
            }
            if (!enabled) return@Column
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(workers, { workers = it }, enabled = !busy)
                Text(stringResource(R.string.sources_workers))
            }
            for (item in projects) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(item == project, { selected = if (it) item.id else null }, enabled = !busy)
                Text(item.name)
            }
            if (project != null) TextButton({ perform {
                report = withContext(Dispatchers.IO) { controller.git(project.id) }
            } }, enabled = !busy) { Text("git status") }
            if (project != null) {
                MikaTextField(path, { path = it }, enabled = !busy, label = { Text("Python  ·  src/main.py") })
                TextButton({ perform {
                    val issues = withContext(Dispatchers.IO) { controller.diagnose(project.id, path) }
                    report = issues.joinToString("\n").ifBlank { "✓  $path" }
                } }, enabled = !busy && path.endsWith(".py")) { Text("Python  ·  " + stringResource(R.string.diagnostics_title)) }
            }
            if (report.isNotEmpty()) SelectionContainer { Text(report) }
            TextButton({ picker.launch(arrayOf("text/*", "application/json", "application/xml")) }, enabled = !busy) {
                Text(stringResource(R.string.miniapp_ui_choose_file))
            }
            if (files.isNotEmpty()) {
                for (file in files) Text(file.lastPathSegment.orEmpty())
                TextButton({ files = emptyList() }, enabled = !busy) { Text(stringResource(R.string.clear)) }
            }
            MikaTextField(query, { query = it }, enabled = !busy, label = { Text(stringResource(R.string.search)) })
            val canSearch = !busy && query.isNotBlank() && query.length <= 256 && (workers || project != null || files.isNotEmpty())
            MikaButton(stringResource(R.string.search), { search(false) }, enabled = canSearch)
            TextButton({ search(true) }, enabled = canSearch) { Text(stringResource(R.string.sources_expand)) }
            if (busy) Text(stringResource(R.string.task_running))
            if (failed) Text(stringResource(R.string.swarm_error), color = MaterialTheme.colorScheme.error)
            result?.let { index ->
                if (index.incomplete) Text(stringResource(R.string.sources_partial))
                val hits = index.results()
                if (hits.isEmpty()) Text(stringResource(R.string.not_found))
                for (hit in hits) {
                    HorizontalDivider()
                    Text("${hit.source}  ·  ${hit.line}")
                    SelectionContainer { Text(hit.excerpt) }
                }
            }
        }
    }
}
