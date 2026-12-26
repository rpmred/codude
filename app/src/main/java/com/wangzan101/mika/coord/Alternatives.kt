package com.wangzan101.mika.coord

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.sandbox.*
import com.wangzan101.mika.chat.WorkspaceResolver
import com.wangzan101.mika.core.coord.bestof.*
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.run.ChildPhase
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.task.outputWorkspace
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.search.DirectFetch
import com.wangzan101.mika.core.search.WebFetch
import com.wangzan101.mika.core.search.WebFetchResult
import com.wangzan101.mika.core.swarm.PostKind
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.task.TaskModelSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.File
import java.util.UUID

/** Private copies and manifests live outside the sandbox so an arm cannot edit its own baseline. */
class Alternatives(private val app: MikaApp) {
    private val dirs = SandboxDirs(app)
    private val storage = app.noBackupFilesDir.resolve("alternatives")
    private val prefs = app.getSharedPreferences("alternatives", 0)
    private val guard = Mutex()
    val running = MutableStateFlow(false)
    val enabled get() = prefs.getBoolean("enabled", false)
    fun enable(value: Boolean) { prefs.edit().putBoolean("enabled", value).apply() }

    enum class ChildFiles { Automatic, Shared, Separate }
    var childFiles: ChildFiles
        get() = ChildFiles.valueOf(prefs.getString("childFiles", null) ?: ChildFiles.Automatic.name)
        set(value) { prefs.edit().putString("childFiles", value.name).apply() }

    private fun key(record: File) = WorkspaceKey.Conversation("isolated-${UUID.fromString(record.name)}")
    private fun child(record: File) = record.resolve("child").takeIf { it.isFile }?.readText()

    suspend fun workspace(parent: WorkspaceKey, spec: RunSpec): WorkspaceKey {
        return when (if (enabled) childFiles else ChildFiles.Automatic) {
            ChildFiles.Automatic -> spec.outputWorkspace(parent)
            ChildFiles.Shared -> parent
            ChildFiles.Separate -> withContext(Dispatchers.IO) {
                guard.withLock {
                    val dir = storage.resolve(UUID.randomUUID().toString())
                    check(dir.mkdirs())
                    try {
                        val source = dirs.workspace(parent)
                        dir.resolve("source").writeText(source.name)
                        dir.resolve("title").writeText(spec.goal)
                        dir.resolve("child").writeText(spec.id.value)
                        // A read lease avoids closing the parent's terminal or other long-lived jobs.
                        dirs.tree.shared {
                            check(source.isDirectory || source.mkdirs())
                            branch(dir).fork()
                        }
                        key(dir)
                    } catch (e: Exception) {
                        if (!dir.resolve("copy/ready").isFile) dirs.gate.deleteTree(storage, dir.name)
                        throw e
                    }
                }
            }
        }
    }

    data class Pending(val id: String, val workspace: String, val title: String, val status: String?,
                       val changes: Set<String>, val steps: List<Int>, val successful: Boolean)

    private val reader = SandboxUsageReader(dirs,
        { app.conversations.list(includeArchived = true).map { WorkspaceConversation(it.id, it.title, it.projectId) } },
        { app.taskState.activeConversations.value },
        { app.projects.projects.value.map { WorkspaceProject(it.id, it.name) } },
        WorkspaceResolver.resolver(app))

    fun choices() = reader.read().workspaces.filter {
        (it.conversationId != null || it.projectId != null) && !it.busy && it.bytes <= MAX_BYTES
    }

    private fun branch(record: File) = WorkspaceBranch(
        dirs.work.resolve(record.resolve("source").readText().also {
            require(it.isNotBlank() && it !in setOf(".", "..") && '/' !in it)
        }), record.resolve("copy"), dirs.gate, dirs.tree, MAX_BYTES,
        if (child(record) != null) dirs.workspace(key(record)) else null)

    suspend fun pending() = guard.withLock {
        storage.listFiles().orEmpty().filter { it.resolve("copy/ready").isFile }.mapNotNull { record ->
            val run = child(record)?.let { app.childRuns.get(it) }
            if (run?.phase in setOf(ChildPhase.Queued, ChildPhase.Running, ChildPhase.Waiting)) return@mapNotNull null
            val files = try { branch(record).changes() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            Pending(record.name, record.resolve("source").readText(), record.resolve("title").readText(),
                run?.result ?: record.resolve("answer").takeIf { it.isFile }?.readText(), files.orEmpty(),
                (0 until 15).filter { record.resolve("copy/saved-$it").isFile },
                files != null && (record.resolve("success").exists() || run?.phase == ChildPhase.Completed))
        }.sortedBy { it.title }
    }

    suspend fun start(workspace: String, brief: String, count: Int, url: String) = guard.withLock {
        require(enabled && brief.isNotBlank() && count in 1..app.swarms.defaults().members)
        val choice = choices().single { it.dirName == workspace }
        val model = checkNotNull(TaskModelSnapshot.capture(app.providers, ModelSession.fresh()).main)
        require(model.capabilities.toolCalls)
        val evidence = if (url.isBlank()) emptyList() else {
            val page = requireNotNull(WebFetch.parseUrl(url)).also { require(it.isHttps) }
            val fetched = DirectFetch(OkHttpClient.Builder().followRedirects(false).build()).fetch(page.toString())
            require(fetched is WebFetchResult.Success)
            listOf(Untrusted.wrapWithin(fetched.page.text, 12000))
        }
        running.value = true
        try {
            val records = List(count) { i ->
                val dir = storage.resolve(UUID.randomUUID().toString())
                check(dir.mkdirs())
                dir.resolve("source").writeText(choice.dirName)
                dir.resolve("title").writeText("${choice.title} · ${i + 1}")
                dir
            }
            val arms = records.map { branch(it) }
            dirs.exclusiveWrite {
                require(choices().any { it.dirName == workspace })
                for (arm in arms) arm.fork()
            }
            BestOf(app.agentSlots).run(brief, arms, model, evidence) { index, result ->
                val dir = records[index]
                check(AtomicFiles.write(dir.resolve("answer"), result.text, durable = true))
                if (result.kind == PostKind.fyi) check(dir.resolve("success").createNewFile())
            }
        } finally { running.value = false }
    }

    suspend fun rewind(item: Pending, step: Int) = guard.withLock {
        require(step in item.steps)
        branch(storage.resolve(item.id)).rewind(step)
    }

    suspend fun resolve(item: Pending, choice: MergeChoice) = guard.withLock {
        val dir = storage.resolve(UUID.fromString(item.id).toString())
        val arm = branch(dir)
        val run = child(dir)?.let { app.childRuns.get(it) }
        check(run?.phase !in setOf(ChildPhase.Queued, ChildPhase.Running, ChildPhase.Waiting))
        val result = dirs.exclusiveWrite {
            if (choice != MergeChoice.Discard) {
                check(dir.resolve("success").isFile || run?.phase == ChildPhase.Completed)
                check(choices().any { it.dirName == dir.resolve("source").readText() })
            }
            if (choice != MergeChoice.Discard) check(item.changes == arm.changes())
            arm.resolve(choice)
        }
        if (result.applied) dirs.gate.deleteTree(storage, dir.name)
        result
    }

    private companion object { const val MAX_BYTES = 4L * 1024 * 1024 }
}
