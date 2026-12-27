package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.run.record.Redactor
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** All calls are blocking and belong on an IO dispatcher. Device keys must never follow redirects. */
class RemoteSwarmStore(
    endpoint: HttpUrl, private val deviceKey: String, client: OkHttpClient = OkHttpClient(),
) : SwarmStore {
    private val url = endpoint.newBuilder().encodedPath("/v1/swarm").query(null).fragment(null).build()
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    init {
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
        require(deviceKey.isNotBlank())
    }

    internal fun call(id: String, op: String, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val body = buildJsonObject { put("op", op); put("swarm", id); fields() }
        val request = Request.Builder().url(url).apply { if (op != "pair") header("X-Device-Key", deviceKey) }
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return http.newCall(request).execute().use {
            if (!it.isSuccessful) throw SwarmHttpError(op, it.code)
            json.parseToJsonElement(checkNotNull(it.body).string()).jsonObject
        }
    }

    companion object {
        fun pair(endpoint: HttpUrl, id: String, code: String, label: String, kind: String, client: OkHttpClient = OkHttpClient()): DeviceAccess {
            require(kind == "phone" || kind == "computer")
            require(code.isNotBlank() && label.isNotBlank())
            val result = RemoteSwarmStore(endpoint, "pair", client).call(id, "pair") {
                put("code", code)
                put("label", Redactor.text(label))
                put("kind", kind)
            }
            return DeviceAccess(result.getValue("node").jsonPrimitive.content, result.getValue("key").jsonPrimitive.content)
        }
    }

    fun invite(id: String, actor: String) = call(id, "invite") {
        put("actor", actor)
    }.getValue("code").jsonPrimitive.content

    fun devices(id: String, actor: String): List<RemoteDevice> =
        json.decodeFromJsonElement(call(id, "devices") { put("actor", actor) }.getValue("devices"))

    fun revoke(id: String, actor: String, node: String) {
        call(id, "revoke") { put("actor", actor); put("node", node) }
    }

    fun reassign(id: String, actor: String, member: String, node: String) {
        call(id, "reassign") { put("actor", actor); put("member", member); put("node", node) }
    }

    fun resize(id: String, actor: String, limits: Limits) {
        call(id, "limits") { put("actor", actor); put("limits", json.encodeToJsonElement(limits)) }
    }

    override fun create(id: String, title: String, coordinator: String, limits: Limits) {
        call(id, "create") {
            put("title", Redactor.text(title))
            put("actor", coordinator)
            put("limits", json.encodeToJsonElement(limits))
        }
    }

    override fun add(id: String, actor: String, members: List<MemberSpec>) {
        call(id, "add") {
            put("actor", actor)
            put("members", json.encodeToJsonElement(members.map { it.copy(brief = Redactor.text(it.brief)) }))
        }
    }

    fun snapshot(id: String): BoardState {
        val data = call(id, "members")
        return BoardState(json.decodeFromJsonElement(data.getValue("members")), json.decodeFromJsonElement(data.getValue("limits")),
            data.getValue("used").jsonPrimitive.long, data.getValue("head").jsonPrimitive.long)
    }

    override fun members(id: String): List<Member> = json.decodeFromJsonElement(call(id, "members").getValue("members"))

    override fun post(id: String, post: Post) = call(id, "post") {
        put("actor", post.author)
        put("requestId", post.requestId)
        put("kind", post.kind.name)
        put("body", Redactor.text(post.body))
        put("channel", post.channel)
    }.getValue("seq").jsonPrimitive.long

    override fun read(id: String, after: Long, count: Int): List<Message> =
        json.decodeFromJsonElement(call(id, "read") { put("after", after); put("count", count) }.getValue("messages"))

    override fun acknowledge(id: String, member: String, through: Long) {
        call(id, "ack") { put("actor", member); put("through", through) }
    }

    override fun park(id: String, member: String) =
        call(id, "park") { put("actor", member) }.getValue("parked").jsonPrimitive.boolean

    override fun control(id: String, actor: String, member: String, stop: Boolean, model: String) {
        call(id, "control") {
            put("actor", actor)
            put("member", member)
            put("stop", stop)
            put("model", model)
        }
    }
}
