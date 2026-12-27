package com.wangzan101.mika.worker

import com.wangzan101.mika.core.search.DirectFetch
import com.wangzan101.mika.core.search.WebFetchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.nio.file.*
import java.util.concurrent.TimeUnit

/** Keep an open directory handle for the entire walk. Never hand a model-supplied path to a process. */
class Workspace(folder: Path, private val pages: Set<HttpUrl>) {
    private val root = folder.toRealPath()
    private val fetch = DirectFetch(OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build())

    init {
        require(Files.isDirectory(root) && root.parent != null)
        require(pages.all { it.isHttps && it.username.isEmpty() && it.password.isEmpty() })
    }

    private fun read(path: String): ByteArray {
        val relative = Path.of(path)
        require(!relative.isAbsolute && relative.nameCount in 1..16 &&
            relative.none { it.toString() in setOf("", ".", "..") })
        // The macOS JDK does not expose SecureDirectoryStream. Use POSIX openat for every
        // component, including the owner's root. The helper has no inherited credentials.
        val command = ProcessBuilder("/usr/bin/python3", "-IS", "-c", READ, root.toString(), path)
        command.environment().clear()
        val process = command.start()
        try {
            process.outputStream.close()
            val bytes = process.inputStream.use { it.readNBytes(65537) }
            check(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0 && bytes.size <= 65536)
            return bytes
        } finally {
            process.destroyForcibly()
        }
    }

    private companion object {
        const val READ = """
import os, stat, sys
root, path = sys.argv[1:]
fd = os.open("/", os.O_RDONLY | os.O_DIRECTORY)
parts = root.split("/")[1:] + path.split("/")
for i, part in enumerate(parts):
    if part in ("", ".", ".."):
        sys.exit(1)
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
    if i < len(parts) - 1:
        flags |= os.O_DIRECTORY
    nxt = os.open(part, flags, dir_fd=fd)
    os.close(fd)
    fd = nxt
info = os.fstat(fd)
if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > 65536:
    sys.exit(1)
with os.fdopen(fd, "rb") as stream:
    sys.stdout.buffer.write(stream.read(65537))
"""
    }

    suspend fun execute(action: String, target: String): String {
        if (action == "web") {
            val url = pages.single { it.toString() == target }
            return when (val page = fetch.fetch(url.toString())) {
                is WebFetchResult.Success -> page.page.text
                is WebFetchResult.Failure -> "page unavailable"
            }
        }
        return runInterruptible(Dispatchers.IO) {
            val data = read(target)
            if (action == "read") return@runInterruptible data.decodeToString(throwOnInvalidSequence = true)
            val flag = when (action) {
                "lines" -> "-l"
                "words" -> "-w"
                "bytes" -> "-c"
                else -> throw IllegalArgumentException()
            }
            val command = ProcessBuilder("/usr/bin/wc", flag).directory(root.toFile())
            command.environment().clear()
            val process = command.start()
            try {
                process.outputStream.use { it.write(data) }
                check(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0)
                process.inputStream.bufferedReader().use { it.readText().trim().toLong().toString() }
            } finally {
                process.destroyForcibly()
            }
        }
    }
}
