package com.wangzan101.mika.coord

import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.cap.sandbox.SandboxSmokeTest
import com.wangzan101.mika.core.coord.workflow.*
import com.wangzan101.mika.core.swarm.WorkerTurn
import com.wangzan101.mika.miniapp.AndroidSqlDb
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class WorkflowDeviceTest {
    @Test fun bundledPythonResumesUsingPersistedStepAndNewBridgeSession() = runBlocking {
        val dirs = SandboxSmokeTest.prepareTestSandbox()
        val file = File.createTempFile("workflow", ".db", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        val value = UUID.randomUUID().toString()
        val plan = Workflow("""
            import os
            assert not any('API_KEY' in k or 'MODEL_KEY' in k for k in os.environ)
            answer = agent('read', 'get identifier')
            with open('restart', 'a+') as f:
                if f.tell() == 0:
                    f.write('started')
                    raise SystemExit(42)
            print(agent('combine', answer))
        """.trimIndent(), setOf("agent"), 50)
        val calls = mutableListOf<String>()
        try {
            val id = AndroidSqlDb(file, false).use { sql -> WorkflowJournal(sql).approve(plan) }
            repeat(2) { attempt ->
                AndroidSqlDb(file, false).use { sql ->
                    val journal = WorkflowJournal(sql)
                    val bridge = journal.bridge(id, plan) { prompt ->
                        calls += prompt
                        WorkerTurn(if (prompt == "get identifier") value else "verified-$prompt", "test", 11, 3)
                    }
                    val result = WorkflowRunner.execute(dirs, id, plan, bridge)
                    assertFalse(result.network)
                    assertEquals(result.output, if (attempt == 0) 42 else 0, result.exitCode)
                    if (attempt == 1) {
                        assertEquals("verified-$value", result.output.trim())
                        assertEquals(28L, journal.used(id))
                    }
                }
            }
            assertEquals(listOf("get identifier", value), calls)
        } finally {
            android.database.sqlite.SQLiteDatabase.deleteDatabase(file)
        }
    }
}
