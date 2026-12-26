package com.wangzan101.mika.core.coord.bestof

enum class MergeChoice { Safe, KeepConflicts, Overwrite, Discard }
data class MergeResult(val applied: Boolean, val changed: Set<String>, val conflicts: Set<String>)

internal class BranchMerge(private val base: WorkspaceImage, private val candidate: WorkspaceImage) {
    val edits = base.changed(candidate)

    /** Unrelated owner edits always survive. Binary conflicts get a separate file beside the original. */
    fun plan(current: WorkspaceImage, choice: MergeChoice): Pair<MergeResult, WorkspaceImage> {
        val conflicts = edits.intersect(base.changed(current)).intersect(candidate.changed(current))
        if (choice == MergeChoice.Discard) return MergeResult(true, emptySet(), emptySet()) to current
        if (choice == MergeChoice.Safe && conflicts.isNotEmpty()) {
            return MergeResult(false, emptySet(), conflicts) to current
        }
        val files = current.files.toMutableMap()
        for (path in edits) {
            val proposed = candidate.files[path]
            if (choice == MergeChoice.KeepConflicts && path in conflicts) {
                val suffix = if (proposed == null) ".delete-request" else ".candidate"
                val side = path + suffix
                require(side !in files && side !in edits) { "conflict file already exists" }
                files[side] = proposed ?: byteArrayOf()
            } else if (proposed != null) files[path] = proposed else files.remove(path)
        }
        val updated = WorkspaceImage(files)
        return MergeResult(true, current.changed(updated), conflicts) to updated
    }
}
