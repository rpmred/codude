package com.wangzan101.mika.swarm

import android.os.SystemClock
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import com.wangzan101.mika.task.TaskModelSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File

class PhoneLink(val server: String, val id: String, val node: String, val owner: Boolean,
                internal val key: String, internal val grant: String, val working: Boolean) {
    val store by lazy { RemoteSwarmStore(server.toHttpUrl(), key) }
}

/** Encrypted as a single record so a stale key can never be used with a newly entered host. */
internal class PhoneLinkFile(private val file: File, private val cipher: KeyCipher) {
    fun read(): PhoneLink? {
        if (!file.exists()) return null
        val plain = cipher.decrypt(file.readBytes())
        try {
            val obj = Json.parseToJsonElement(plain.decodeToString()).jsonObject
            fun text(name: String) = obj.getValue(name).jsonPrimitive.content
            return PhoneLink(text("server"), text("id"), text("node"), text("owner").toBooleanStrict(),
                text("key"), text("grant"), text("working").toBooleanStrict())
        } finally { plain.fill(0) }
    }

    fun write(link: PhoneLink?) {
        if (link == null) {
            check(!file.exists() || file.delete())
            return
        }
        val plain = buildJsonObject {
            put("server", link.server)
            put("id", link.id)
            put("node", link.node)
            put("owner", link.owner)
            put("key", link.key)
            put("grant", link.grant)
            put("working", link.working)
        }.toString().encodeToByteArray()
        try {
            check(AtomicFiles.write(file, cipher.encrypt(plain), durable = true))
        } finally { plain.fill(0) }
    }
}

class RemotePhone(private val app: MikaApp) {
    private val saved = PhoneLinkFile(app.noBackupFilesDir.resolve("swarm.bin"), KeystoreKeyCipher("mika-swarm"))
    private val state = MutableStateFlow<PhoneLink?>(null)
    val link = state.asStateFlow()
    private val failure = MutableStateFlow(false)
    val failed = failure.asStateFlow()
    private var job: Job? = null

    @Synchronized fun restore() {
        if (state.value != null) return
        try { activate(saved.read()) } catch (_: Exception) { failure.value = true }
    }

    @Synchronized fun join(server: String, id: String, label: String, code: String) {
        check(state.value == null)
        val endpoint = server.toHttpUrl()
        val credentials = RemoteSwarmStore.pair(endpoint, id, code, label, "phone")
        save(PhoneLink(endpoint.toString(), id, credentials.node, false, credentials.key, "", false))
    }

    @Synchronized fun create(server: String, id: String, title: String, node: String, key: String) {
        check(state.value == null)
        val access = PhoneLink(server.toHttpUrl().toString(), id, node, true, key, "", false)
        val store = access.store
        try {
            store.create(id, title, "lead", app.swarms.defaults())
        } catch (e: SwarmHttpError) {
            if (e.status != 409) throw e
        }
        require(store.members(id).single { it.spec.role == MemberRole.coordinator }.spec.node == node)
        save(access)
    }

    @Synchronized fun work(current: PhoneLink, enabled: Boolean, grant: String) {
        check(state.value === current)
        save(PhoneLink(current.server, current.id, current.node, current.owner, current.key, if (enabled) grant else "", enabled))
    }

    suspend fun coordinate(current: PhoneLink) {
        require(current.owner && current === state.value)
        app.agentSlots.working {
            val worker = RemoteWorker(current.store, current.node, SystemClock::elapsedRealtime)
            check(worker.coordinate(current.id) { input ->
                check(current === state.value)
                val model = TaskModelSnapshot.capture(app.providers, ModelSession.of("${current.id}/lead")).main
                RemoteAgent(listOfNotNull(model).associateBy { it.name }).turn(input)
                    .also { check(current === state.value) }
            })
        }
    }

    @Synchronized fun forget() = save(null)

    private fun save(value: PhoneLink?) {
        saved.write(value)
        activate(value)
    }

    private fun activate(value: PhoneLink?) {
        job?.cancel()
        state.value = value
        failure.value = false
        if (value == null || !value.working) return
        job = app.appScope.launch(Dispatchers.IO) {
            val worker = RemoteWorker(value.store, value.node, SystemClock::elapsedRealtime)
            while (isActive) {
                try {
                    val ran = worker.runNext(value.id) { input ->
                        app.agentSlots.working {
                            val snapshot = TaskModelSnapshot.capture(app.providers, ModelSession.of("${value.id}/${input.member.spec.name}"))
                            val models = (listOfNotNull(snapshot.main, snapshot.light) + snapshot.mainFallbacks + snapshot.lightFallbacks)
                                .distinctBy { it.name }.associateBy { it.name }
                            val tools = if (value.grant.isBlank()) emptyList() else listOf(
                                ToolSpec("read_shared_note", "Read the note this phone's owner shared with this team.",
                                    """{"type":"object","properties":{}}"""))
                            RemoteAgent(models, tools) { _, _ -> value.grant }.turn(input)
                        }
                    }
                    failure.value = false
                    if (!ran) delay(3000)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure.value = true
                    if (e is SwarmHttpError && e.status == 403) break
                    delay(5000)
                }
            }
        }
    }
}
