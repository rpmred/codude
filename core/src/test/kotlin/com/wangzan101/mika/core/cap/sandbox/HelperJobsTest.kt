package com.wangzan101.mika.core.cap.sandbox

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class HelperJobsTest {
    @Test fun processSurvivesItsLaunchScopeAndStoppingItLeavesTheOtherProcessRunning() = runBlocking {
        val jobs = HelperJobs()
        val processes = mutableListOf<Process>()
        try {
            for (name in listOf("first", "second")) coroutineScope {
                jobs.start(name) {
                    val child = ProcessBuilder("python3", "-IS", "-c",
                        "import time; print('$name',flush=True); time.sleep(60)").start()
                    processes += child
                    object : SandboxProcess {
                        override val stdin = child.outputStream
                        override val stdout = child.inputStream
                        override val stderr = child.errorStream
                        override fun close() { child.destroyForcibly() }
                        override fun awaitExit(timeoutMs: Long) =
                            if (child.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) child.exitValue() else null
                    }
                }
            }
            withTimeout(10000) {
                while (jobs.snapshots().any { it.output.trim() != it.command }) delay(20)
                jobs.stop(jobs.snapshots().first().id)
                while (jobs.snapshots().first().running) delay(20)
            }
            assertFalse(processes.first().isAlive)
            assertTrue(processes.last().isAlive)
            jobs.clear()
            assertEquals("second", jobs.snapshots().single().command)
        } finally { processes.forEach { it.destroyForcibly() } }
    }
}
