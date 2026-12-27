package com.wangzan101.mika.core.coord.bestof

import com.wangzan101.mika.core.workspace.FdStat
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import java.io.File

/** Small regular-file trees only. An unsupported entry aborts the whole operation before any write. */
internal class WorkspaceImage(val files: Map<String, ByteArray>) {
    fun changed(other: WorkspaceImage) = (files.keys + other.files.keys).filterTo(sortedSetOf()) {
        !files[it].contentEquals(other.files[it])
    }

    fun validate(maxBytes: Long) {
        require(files.size <= MAX_ENTRIES && files.values.sumOf { it.size.toLong() } <= maxBytes)
        for (path in files.keys) {
            require(WorkspaceFileGate.segments(path).joinToString("/") == path && path.isNotEmpty())
            var ancestor = path.substringBeforeLast('/', "")
            while (ancestor.isNotEmpty()) {
                require(ancestor !in files) { "file conflicts with a directory" }
                ancestor = ancestor.substringBeforeLast('/', "")
            }
        }
    }

    companion object {
        const val MAX_ENTRIES = 2048

        fun capture(root: File, gate: WorkspaceFileGate, maxBytes: Long): WorkspaceImage {
            require(maxBytes in 1..Int.MAX_VALUE.toLong())
            var bytes = 0L
            var entries = 0
            val files = sortedMapOf<String, ByteArray>()
            fun scan(directory: String, depth: Int) {
                require(depth <= 48)
                for (name in gate.list(root, directory)) {
                    require(++entries <= MAX_ENTRIES)
                    val path = if (directory.isEmpty()) name else "$directory/$name"
                    val stat = checkNotNull(gate.stat(root, path))
                    when (stat.kind) {
                        FdStat.Kind.DIR -> scan(path, depth + 1)
                        FdStat.Kind.FILE -> gate.openRead(root, path).use { fd ->
                            require(fd.size <= maxBytes - bytes)
                            val data = fd.read(0, fd.size.toInt())
                            check(data.size.toLong() == fd.size && fd.currentSize() == fd.size)
                            files[path] = data
                            bytes += data.size
                        }
                        else -> throw IllegalArgumentException("unsupported workspace entry")
                    }
                }
            }
            scan("", 0)
            return WorkspaceImage(files)
        }
    }
}
