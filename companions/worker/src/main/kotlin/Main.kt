package com.wangzan101.mika.worker

import com.wangzan101.mika.core.model.*
import com.wangzan101.mika.core.swarm.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.io.IOException

private fun setting(key: String) = requireNotNull(System.getenv(key)?.takeIf(String::isNotBlank)) { "Set $key" }

fun main(args: Array<String>) = runBlocking {
    val server = setting("SWARM_URL").toHttpUrl()
    val id = setting("SWARM_ID")
    val credentials = Path.of(setting("SWARM_CREDENTIALS")).toAbsolutePath()
    val mode = PosixFilePermissions.fromString("rw-------")
    if (args.contentEquals(arrayOf("pair"))) {
        Files.createFile(credentials, PosixFilePermissions.asFileAttribute(mode))
        val access = RemoteSwarmStore.pair(server, id, setting("SWARM_INVITE"), setting("SWARM_LABEL"), "computer")
        Files.write(credentials, listOf(server.toString(), id, access.node, access.key))
        println("Paired device ${access.node}")
        return@runBlocking
    }
    require(args.contentEquals(arrayOf("run"))) { "Use pair or run" }
    val root = Path.of(setting("SWARM_FOLDER")).toRealPath()
    require(!credentials.toRealPath().startsWith(root) && Files.getPosixFilePermissions(credentials) == mode)
    val lines = Files.readAllLines(credentials)
    require(lines.size == 4 && lines[0] == server.toString() && lines[1] == id)
    val worker = RemoteWorker(RemoteSwarmStore(server, lines[3]), lines[2])
    val pages = System.getenv("SWARM_PAGES").orEmpty().lines().filter(String::isNotBlank).map { it.toHttpUrl() }.toSet()
    val folder = Workspace(root, pages)
    val base = setting("MODEL_URL").toHttpUrl()
    require(base.isHttps && base.username.isEmpty() && base.password.isEmpty())
    val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    val models = setting("MODEL_NAMES").split(',').associateWith {
        OpenAiCompatModel(base.toString(), setting("MODEL_KEY"), it, Capabilities(true, false, 128000, false), http)
    }
    val tool = ToolSpec("workspace", "Read a UTF-8 file or count lines, words or bytes using wc. Use relative paths. " +
        "Web reads are limited to URLs explicitly allowed by the owner.",
        """{"type":"object","properties":{"action":{"type":"string","enum":["read","lines","words","bytes","web"]},"target":{"type":"string"}},"required":["action","target"]}""")
    val agent = RemoteAgent(models, listOf(tool)) { _, input ->
        folder.execute(input.getValue("action").jsonPrimitive.content, input.getValue("target").jsonPrimitive.content)
    }
    while (isActive) {
        try {
            if (!worker.runNext(id, agent::turn)) delay(2000)
        } catch (e: IOException) {
            if (e is SwarmHttpError && e.status == 403) throw e
            delay(5000)
        }
    }
}
