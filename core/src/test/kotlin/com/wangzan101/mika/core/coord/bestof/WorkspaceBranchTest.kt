package com.wangzan101.mika.core.coord.bestof

import com.wangzan101.mika.core.workspace.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.io.IOException

class WorkspaceBranchTest {
    @get:Rule val folder = TemporaryFolder()
    private val source get() = folder.root.resolve("project")
    private val original get() = source.resolve("original")
    private val branchDir get() = folder.root.resolve("branch")
    private val tree = SandboxTree()
    private fun branch(sys: FdSys = NioFdSys) = WorkspaceBranch(source, branchDir, WorkspaceFileGate(sys), tree, 1024)

    @Test fun childWorkspaceIsSeparateUntilResolutionAndNeverOverwritesAnExistingDirectory() = runBlocking {
        source.mkdir()
        original.writeText("before")
        val workspace = folder.root.resolve("child")
        fun child() = WorkspaceBranch(source, branchDir, WorkspaceFileGate(NioFdSys), tree, 1024, workspace)
        workspace.mkdir()
        val path = workspace.resolve("original")
        path.writeText("existing")
        assertTrue(runCatching { child().fork() }.isFailure)
        assertEquals("existing", path.readText())
        assertTrue(workspace.deleteRecursively())
        child().fork()
        assertEquals("before", path.readText())
        path.writeText("proposal")
        assertEquals("before", original.readText())
        assertEquals(setOf("original"), child().changes())
        assertTrue(child().resolve(MergeChoice.Safe).applied)
        assertEquals("proposal", original.readText())
        assertFalse(workspace.exists())
        child().fork()
        path.writeText("x".repeat(1025))
        assertTrue(runCatching { child().changes() }.isFailure)
        assertTrue(child().resolve(MergeChoice.Discard).applied)
        assertEquals("proposal", original.readText())
        assertFalse(workspace.exists())
    }

    @Test fun forkRewindAndConcurrentOwnerEditsSurviveRestart() = runBlocking {
        source.mkdir()
        original.writeText("before")
        val arm = branch()
        arm.fork()
        arm.edit("original", "proposed".toByteArray())
        arm.edit("new", byteArrayOf(0, 1, 2))
        arm.checkpoint(1)
        arm.edit("original", null)
        arm.edit("extra", "removed".toByteArray())
        assertEquals("before", original.readText())
        assertEquals(listOf("original"), source.list()!!.toList())
        val reopened = branch()
        reopened.rewind(1)
        assertEquals(setOf("new", "original"), reopened.changes())
        original.writeText("owner edit")
        source.resolve("unrelated").writeText("preserve")
        val safe = reopened.resolve(MergeChoice.Safe)
        assertFalse(safe.applied)
        assertEquals(setOf("original"), safe.conflicts)
        assertFalse(source.resolve("new").exists())
        assertTrue(reopened.resolve(MergeChoice.KeepConflicts).applied)
        assertEquals("owner edit", original.readText())
        assertEquals("proposed", source.resolve("original.candidate").readText())
        assertArrayEquals(byteArrayOf(0, 1, 2), source.resolve("new").readBytes())
        assertEquals("preserve", source.resolve("unrelated").readText())
        assertFalse(branchDir.exists())
    }

    @Test fun refusingOversizeOrLinkedTreesAndDiscardNeverChangesSource() = runBlocking {
        source.mkdir()
        original.writeBytes(ByteArray(1025))
        assertTrue(runCatching { branch().fork() }.isFailure)
        assertFalse(branchDir.exists())
        original.writeText("before")
        val link = source.resolve("link").toPath()
        Files.createSymbolicLink(link, folder.root.toPath())
        assertTrue(runCatching { branch().fork() }.isFailure)
        Files.delete(link)
        val arm = branch()
        arm.fork()
        assertTrue(runCatching { arm.edit("../escape", "bad".toByteArray()) }.isFailure)
        arm.edit("original", null)
        arm.resolve(MergeChoice.Discard)
        assertFalse(branchDir.exists())
        assertEquals("before", original.readText())
    }

    @Test fun mergeFailureRestoresEarlierWritesAndLeavesCandidateForRetry() = runBlocking {
        source.mkdir()
        original.writeText("base")
        branch().fork()
        branch().edit("a", "new".toByteArray())
        branch().edit("original", "candidate".toByteArray())
        original.writeText("owner")
        val failing = object : FdSys by NioFdSys {
            override fun rename(dir: OpenFd, from: String, to: String) {
                if (to == "original") throw IOException("disk full")
                NioFdSys.rename(dir, from, to)
            }
        }
        assertTrue(runCatching { branch(failing).resolve(MergeChoice.Overwrite) }.isFailure)
        assertEquals("owner", original.readText())
        assertFalse(source.resolve("a").exists())
        assertTrue(branch().resolve(MergeChoice.Overwrite).applied)
        assertEquals("candidate", original.readText())
        assertEquals("new", source.resolve("a").readText())
    }
}
