package com.wangzan101.mika.core.coord.bestof

import com.wangzan101.mika.core.workspace.FdStat
import com.wangzan101.mika.core.workspace.SandboxTree
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Source and private roots come from the host. A model can never choose a merge or a target. */
class WorkspaceBranch(
    private val source: File,
    private val privateRoot: File,
    private val gate: WorkspaceFileGate,
    private val tree: SandboxTree,
    private val maxBytes: Long,
    /** Optional host-selected fresh workspace for a child using the regular sandbox tools. */
    private val checkout: File? = null,
) {
    private val baseline = privateRoot.resolve("base")
    private val candidate = checkout ?: privateRoot.resolve("candidate")

    init {
        require(source.absoluteFile.toPath().normalize().let { original ->
            val branch = privateRoot.absoluteFile.toPath().normalize()
            val work = candidate.absoluteFile.toPath().normalize()
            !branch.startsWith(original) && !original.startsWith(branch) &&
                !work.startsWith(original) && !original.startsWith(work) &&
                (checkout == null || (!work.startsWith(branch) && !branch.startsWith(work)))
        })
    }

    private fun capture(folder: File): WorkspaceImage {
        require(folder.isDirectory)
        return WorkspaceImage.capture(folder, gate, maxBytes)
    }

    private fun write(root: File, current: WorkspaceImage, next: WorkspaceImage) {
        next.validate(maxBytes)
        val edits = current.changed(next)
        val applied = mutableListOf<String>()
        fun change(path: String, data: ByteArray?) {
            if (data == null) gate.delete(root, path) else gate.replace(root, path, data)
        }
        try {
            for (path in edits) {
                change(path, next.files[path])
                applied += path
            }
        } catch (e: Exception) {
            for (path in applied.asReversed()) {
                try { change(path, current.files[path]) } catch (rollback: Exception) { e.addSuppressed(rollback) }
            }
            throw e
        }
    }

    private val lock = Mutex()
    private suspend fun <T> local(block: () -> T) = withContext(Dispatchers.IO) { lock.withLock { block() } }
    private suspend fun <T> exclusive(block: () -> T) = tree.exclusive { local(block) }

    suspend fun fork() = exclusive {
        val original = capture(source)
        require(privateRoot.mkdir()) { "branch already exists" }
        var created = false
        try {
            for (folder in listOf(baseline, candidate)) {
                check(folder.mkdir())
                if (folder == checkout) created = true
                write(folder, WorkspaceImage(emptyMap()), original)
            }
            gate.replace(privateRoot, "ready", byteArrayOf(1))
        } catch (e: Exception) {
            if (created) gate.deleteTree(candidate.parentFile!!, candidate.name)
            gate.deleteTree(privateRoot.parentFile!!, privateRoot.name)
            throw e
        }
    }

    private fun ready() {
        check(gate.stat(privateRoot, "ready")?.kind == FdStat.Kind.FILE)
        check(gate.stat(privateRoot, "base")?.kind == FdStat.Kind.DIR)
        check(gate.stat(candidate.parentFile!!, candidate.name)?.kind == FdStat.Kind.DIR)
    }

    suspend fun checkpoint(step: Int) = local {
        ready()
        require(step >= 0)
        val stage = privateRoot.resolve("step-$step")
        check(stage.mkdir())
        try {
            write(stage, WorkspaceImage(emptyMap()), capture(candidate))
            gate.replace(privateRoot, "saved-$step", byteArrayOf(1))
        } catch (e: Exception) {
            gate.deleteTree(privateRoot, stage.name)
            throw e
        }
    }

    suspend fun rewind(step: Int) = local {
        ready()
        require(step >= 0 && gate.stat(privateRoot, "saved-$step") != null)
        write(candidate, capture(candidate), capture(privateRoot.resolve("step-$step")))
    }

    suspend fun changes() = local {
        ready()
        capture(baseline).changed(capture(candidate))
    }

    private fun removeCopy() {
        if (checkout != null && gate.stat(checkout.parentFile!!, checkout.name) != null)
            gate.deleteTree(checkout.parentFile!!, checkout.name)
        gate.deleteTree(privateRoot.parentFile!!, privateRoot.name)
    }

    suspend fun resolve(choice: MergeChoice): MergeResult = exclusive {
        if (choice == MergeChoice.Discard) {
            check(gate.stat(privateRoot, "ready")?.kind == FdStat.Kind.FILE)
            removeCopy()
            return@exclusive MergeResult(true, emptySet(), emptySet())
        }
        ready()
        val current = capture(source)
        val (result, updated) = BranchMerge(capture(baseline), capture(candidate)).plan(current, choice)
        if (result.applied) {
            write(source, current, updated)
            removeCopy()
        }
        result
    }

    internal suspend fun edit(path: String, data: ByteArray?) = local {
        ready()
        val before = capture(candidate)
        val next = before.files.toMutableMap()
        if (data == null) next.remove(path) else next[path] = data
        write(candidate, before, WorkspaceImage(next))
    }

    internal suspend fun files() = local {
        ready()
        capture(candidate).files
    }
}
