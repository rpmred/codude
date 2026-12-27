package com.wangzan101.mika.core.search

import com.wangzan101.mika.core.model.takeWhole
import com.wangzan101.mika.core.model.takeLastWhole
import com.wangzan101.mika.core.workspace.FdStat
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import java.io.File
import java.io.IOException
import java.util.PriorityQueue

data class SourceHit(val source: String, val line: Int, val excerpt: String, val score: Int)

/** Query-scoped index. Keep only the best matches. Never reuse snippets or terms across queries. */
class LocalSources(query: String, related: List<String> = emptyList()) {
    private val needle = query.trim().also { require(it.length in 1..256) }
    private val terms = (listOf(needle) + related.filter { it.length in 2..80 }.take(5)).distinct()
    private val ranked = compareByDescending<SourceHit> { it.score }.thenBy { it.source }.thenBy { it.line }
    private val hits = PriorityQueue(ranked.reversed())
    var incomplete = false
        private set
    fun results() = hits.sortedWith(ranked)

    fun add(source: String, text: String) {
        if ('\u0000' in text) return
        text.lineSequence().forEachIndexed { index, line ->
            val term = terms.firstOrNull { line.contains(it, ignoreCase = true) } ?: return@forEachIndexed
            val offset = line.indexOf(term, ignoreCase = true)
            val symbol = declaration.find(line.takeWhole(300))?.groupValues?.get(1)
            val score = (if (term == needle) 10 else 1) + (if (symbol.equals(term, true)) 5 else 0)
            hits.add(SourceHit(source, index + 1, line.takeLastWhole(line.length - offset + 72).takeWhole(360), score))
            if (hits.size > 50) hits.remove()
        }
    }

    fun addBytes(source: String, bytes: ByteArray) {
        if (bytes.size > MAX_FILE) { incomplete = true; return }
        val text = try { bytes.decodeToString(throwOnInvalidSequence = true) } catch (_: java.nio.charset.CharacterCodingException) {
            return
        }
        add(source, text)
    }

    fun project(root: File, gate: WorkspaceFileGate, visit: () -> Unit = {}) {
        var count = 0
        var left = 8L * 1024 * 1024
        fun walk(dir: String, depth: Int) {
            if (depth > 32) { incomplete = true; return }
            for (file in gate.list(root, dir).sorted()) {
                visit()
                if (++count > 4096 || left <= 0) { incomplete = true; return }
                if (file in excluded) continue
                val path = if (dir.isEmpty()) file else "$dir/$file"
                try {
                    when (gate.stat(root, path)?.kind) {
                        FdStat.Kind.DIR -> walk(path, depth + 1)
                        FdStat.Kind.FILE -> gate.openRead(root, path).use { fd ->
                            if (fd.size !in 0L..minOf(MAX_FILE.toLong(), left)) { incomplete = true; return@use }
                            left -= fd.size
                            val bytes = fd.read(0, fd.size.toInt())
                            if (bytes.size.toLong() != fd.size || fd.size != fd.currentSize()) incomplete = true
                            else addBytes(path, bytes)
                        }
                        else -> incomplete = true
                    }
                } catch (_: SandboxError) { incomplete = true }
                catch (_: IOException) { incomplete = true }
            }
        }
        walk("", 0)
    }

    companion object {
        const val MAX_FILE = 512 * 1024
        private val excluded = setOf(".git", ".gradle", "node_modules", ".venv", "__pycache__")
        private val declaration = Regex("""^\s*(?:(?:private|public|internal|open|export|async|data|suspend)\s+)*(?:class|def|fun|function|interface|object|struct|enum|trait|fn|func)\s+([\p{L}_][\p{L}\p{N}_]*)""")
    }
}
