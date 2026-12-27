package com.wangzan101.mika.core.cap.sandbox

import org.junit.Assert.*
import org.junit.Test

class PythonDiagnosticsTest {
    @Test(timeout = 15000) fun reportsTheCorrectLineAndParsesWithoutExecuting() {
        fun inspect(source: String): List<String> {
            val process = ProcessBuilder(listOf("python3") + PythonDiagnostics.argv.drop(1)).start()
            return object : SandboxProcess {
                override val stdin = process.outputStream
                override val stdout = process.inputStream
                override val stderr = process.errorStream
                override fun close() { process.destroyForcibly() }
            }.use { PythonDiagnostics.read(it, "子 目录/a.py", source) }
        }
        assertTrue(inspect("raise RuntimeError('must not execute')").isEmpty())
        val issue = inspect("name = '你好'\nif name\n    pass").single()
        assertTrue(issue, issue.startsWith("2:"))
    }
}
