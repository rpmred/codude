package com.wangzan101.mika.worker

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class WorkspaceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun wcReceivesOnlyChosenFileAndCannotFollowLinksOrRunShell() = runBlocking {
        val root = folder.newFolder("granted").toPath()
        val secret = folder.newFile("outside").toPath()
        Files.writeString(secret, "private")
        Files.createDirectories(root.resolve("sub"))
        Files.writeString(root.resolve("sub/file"), "one two\nthree\n")
        Files.createSymbolicLink(root.resolve("link"), secret)
        Files.createSymbolicLink(root.resolve("parent"), secret.parent)
        val workspace = Workspace(root, emptySet())
        assertEquals("3", workspace.execute("words", "sub/file"))
        assertEquals("2", workspace.execute("lines", "sub/file"))
        assertEquals("one two\nthree\n", workspace.execute("read", "sub/file"))
        for (path in listOf("../outside", "link", "parent/outside", secret.toString())) {
            assertTrue(path, runCatching { workspace.execute("read", path) }.isFailure)
        }
        assertTrue(runCatching { workspace.execute("lines; echo extra", "sub/file") }.isFailure)
        assertTrue(runCatching { workspace.execute("web", "https://example.com/") }.isFailure)
    }
}
