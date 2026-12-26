package com.wangzan101.mika.core.search

import com.wangzan101.mika.core.workspace.NioFdSys
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class LocalSourcesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun deletionDropsLiteralSymbolAndRelatedMatchesWithoutFollowingLinks() {
        val root = folder.newFolder()
        val other = folder.newFile().apply { writeText("fun compute() = secret") }
        Files.createSymbolicLink(root.resolve("escape").toPath(), other.toPath())
        val source = root.resolve("math.kt").apply { writeText("// compute\nprivate fun compute() = 1\n// calculate") }
        fun query() = LocalSources("compute", listOf("calculate")).apply { project(root, WorkspaceFileGate(NioFdSys)) }
        val first = query()
        assertTrue(first.incomplete)
        assertEquals(listOf(2, 1, 3), first.results().map { it.line })
        assertTrue(first.results().all { it.source == source.name })
        assertTrue(source.delete())
        assertTrue(query().results().isEmpty())
    }

    @Test fun bestDeclarationSurvivesLargeLogsAndInvalidText() {
        val index = LocalSources("缓存")
        repeat(200) { index.add("reader", "缓存 $it") }
        index.addBytes("binary", byteArrayOf(0) + "缓存".encodeToByteArray())
        index.add("project.py", "def 缓存():")
        assertEquals("project.py", index.results().first().source)
        assertEquals(50, index.results().size)
        assertFalse(index.results().any { it.source == "binary" })
    }
}
