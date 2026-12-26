package com.wangzan101.mika.cap.sandbox

import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.workspace.SandboxTree
import com.wangzan101.mika.task.outputWorkspace
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChildWorkspaceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun sameNamedFilesDoNotOverwriteSiblingsOrProject() {
        val dirs = SandboxDirs(folder.newFolder(), folder.newFolder(), folder.newFolder(), JVM_GATE, SandboxTree())
        val project = WorkspaceKey.Project("sample")
        fun output(id: String, parallel: Boolean) = RunSpec(RunId(id), "task", "thread", parallelChild = parallel)
            .outputWorkspace(project).let { dirs.workspace(WorkspaceKey.parse(it.wire)) }
            .apply { mkdirs() }.resolve("result.txt")
        dirs.workspace(project).mkdirs()
        dirs.workspace(project).resolve("result.txt").writeText("original")
        for (id in listOf("A", "B")) output(id, true).writeText(id)
        assertEquals("original", output("single", false).readText())
        assertEquals("A", output("A", true).readText())
        assertEquals("B", output("B", true).readText())
    }
}
