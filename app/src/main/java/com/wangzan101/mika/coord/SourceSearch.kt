package com.wangzan101.mika.coord

import android.net.Uri
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.search.LocalSources
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.core.workspace.FdStat
import com.wangzan101.mika.task.TaskModelSnapshot
import com.wangzan101.mika.core.cap.sandbox.PythonDiagnostics
import kotlinx.coroutines.*

import java.util.UUID

class SourceSearch(private val app: MikaApp) {
    private val prefs = app.getSharedPreferences("source-search", 0)
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) { prefs.edit().putBoolean("enabled", value).apply() }

    // Only the query goes to the chosen provider. Local source text is never included.
    private suspend fun expand(query: String): List<String> = app.agentSlots.working {
        val model = checkNotNull(TaskModelSnapshot.capture(app.providers, ModelSession.of(UUID.randomUUID().toString())).main)
        val brief = "Suggest up to five related search terms for this query, one per line. Return only the terms.\n$query"
        val worker = Member(MemberSpec("search", brief, "local"), MemberPhase.working, 0, 0, false, "", "")
        val reply = RemoteAgent(mapOf(model.name to model)).turn(WorkInput(worker, null, emptyList()))
        check(reply.kind == PostKind.fyi)
        reply.text.lines().map(String::trim)
    }

    suspend fun find(query: String, workers: Boolean, project: String?, files: List<Uri>, expand: Boolean): LocalSources {
        require(enabled && query.isNotBlank() && query.length <= 256 && files.size <= 16)
        val index = LocalSources(query, if (expand) expand(query) else emptyList())
        val context = currentCoroutineContext()
        if (workers) {
            for (record in app.childRuns.all()) {
                context.ensureActive()
                index.add(record.id, record.goal + "\n" + record.result.orEmpty())
            }
            val store = app.swarms.store
            for ((id, title) in store.archive()) {
                var cursor = 0L
                val end = store.snapshot(id).head
                while (cursor < end) {
                    context.ensureActive()
                    val batch = store.read(id, cursor)
                    check(batch.isNotEmpty())
                    for ((seq, post) in batch) index.add("$title  #$seq  ${post.author}", post.body)
                    cursor = batch.last().seq
                }
            }
        }
        if (project != null) {
            require(app.projects.get(project) != null)
            val dirs = SandboxDirs(app)
            dirs.tree.shared {
                val root = dirs.workspace(WorkspaceKey.Project(project))
                if (root.exists()) index.project(root, dirs.gate) { context.ensureActive() }
            }
        }
        for (uri in files) {
            context.ensureActive()
            require(uri.scheme == "content")
            checkNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                val data = ByteArray(LocalSources.MAX_FILE + 1)
                var n = 0
                while (n < data.size) {
                    val count = input.read(data, n, data.size - n)
                    if (count < 0) break
                    check(count > 0)
                    n += count
                }
                index.addBytes(uri.lastPathSegment ?: uri.toString(), data.copyOf(n))
            }
        }
        return index
    }

    suspend fun diagnose(project: String, path: String): List<String> {
        require(enabled && app.projects.get(project) != null && app.sandboxState.status.value is SandboxStatus.Ready)
        val dirs = SandboxDirs(app)
        val key = WorkspaceKey.Project(project)
        require(path.endsWith(".py"))
        val source = dirs.tree.shared {
            dirs.gate.openRead(dirs.workspace(key), path).use { fd ->
                require(fd.size in 0L..LocalSources.MAX_FILE.toLong())
                fd.read(0, fd.size.toInt()).also { check(it.size.toLong() == fd.size) }
                    .decodeToString(throwOnInvalidSequence = true)
            }
        }
        val box = AndroidSandbox(dirs, { SandboxStatus.Ready(false) }, { emptyList() })
        return box.openProcess(key.wire, PythonDiagnostics.argv).use { process ->
            coroutineScope {
                val watchdog = launch { delay(15000); process.close() }
                try { PythonDiagnostics.read(process, path, source) } finally { watchdog.cancel() }
            }
        }
    }

    suspend fun git(project: String): String {
        require(enabled && app.projects.get(project) != null && app.sandboxState.status.value is SandboxStatus.Ready)
        val dirs = SandboxDirs(app)
        val key = WorkspaceKey.Project(project)
        require(dirs.gate.stat(dirs.workspace(key), ".git")?.kind == FdStat.Kind.DIR)
        val result = AndroidSandbox(dirs, { SandboxStatus.Ready(false) }, { emptyList() }).run(key.wire,
            listOf("/usr/bin/git", "--no-optional-locks", "-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null",
                "status", "--short", "--branch", "--ignore-submodules=all"), null, 15000, {})
        check(result.exitCode == 0 && !result.timedOut && !result.killedBySystem && result.droppedBytes == 0L)
        return result.output
    }
}
