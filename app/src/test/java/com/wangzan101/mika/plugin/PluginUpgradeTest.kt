package com.wangzan101.mika.plugin

import com.wangzan101.mika.core.agent.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.*

class PluginUpgradeTest {
    @get:Rule val folder = TemporaryFolder()

    private fun archive(version: String, exit: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"schema":1,"id":"team.reader","name":"reader","version":"$version",
                "agents":[{"name":"proof","role":"reader","instructions":"Compare both drafts"}],
                "permissions":["run-scripts"],"hooks":[{"event":"beforeModel","script":"check.sh"}],
                "mcpServers":[{"name":"reader","url":"https://example.org/mcp"}]}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("check.sh"))
            zip.write("cat >/dev/null\nexit $exit\n".toByteArray())
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

    @Test fun previewDoesNotActivateAndUninstallRemovesEveryContributionAndPriorVersion() = runBlocking {
        val installer = PluginInstaller(folder.root, cacheDir = folder.root.resolve("cache"))
        fun registry() = PluginRegistry(folder.root, this)
        val active = registry()
        val id = "team.reader"
        val bytes = archive("1.0.0", 1)
        val review = installer.review(bytes.inputStream(), "test-provider")
        bytes.fill(0)
        assertNull(active.record(id))
        assertTrue(active.servers().isEmpty())
        active.install(review.approve().getOrThrow())
        val runner = PluginScriptRunner("sh")
        suspend fun blocked(): Boolean = try {
            active.runHooks(null, runner)!!.fire(HookEvent.beforeModel, "test")
            false
        } catch (_: HookBlocked) { true }
        assertTrue(blocked())
        assertEquals("team.reader/proof", active.agentDefinitions().single().name)
        assertEquals("restricted", active.servers().single().trust)
        val update = installer.review(archive("2.0.0", 0).inputStream(), "test-provider")
        assertTrue(blocked())
        active.install(update.approve().getOrThrow())
        assertFalse(blocked())
        assertEquals("test-provider", registry().record(id)?.origin)
        active.rollback(checkNotNull(active.previous(id)))
        assertTrue(blocked())
        assertEquals("1.0.0", active.record(id)?.version)
        active.install(update.approve().getOrThrow())
        assertTrue(active.uninstall(id))
        val next = registry()
        assertTrue(next.servers().isEmpty())
        assertTrue(next.agentDefinitions().isEmpty())
        assertNull(next.runHooks(null, runner))
        assertNull(next.previous(id))
        assertNull(next.record(id))
    }
}
