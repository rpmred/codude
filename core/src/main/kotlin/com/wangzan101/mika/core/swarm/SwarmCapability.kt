package com.wangzan101.mika.core.swarm

import com.wangzan101.mika.core.agents.AgentSession
import com.wangzan101.mika.core.capability.*
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.tool.*
import kotlinx.serialization.json.*

internal object SwarmCapability : Capability {
    override val id = "swarm"
    override val folds = true
    override fun status() = CapabilityStatus.Available
    override fun sections(env: PromptEnv) = emptyList<String>()
    override fun tools() = swarmTools
}

private class BoardTool(
    name: String, override val verb: Verb, props: Map<String, JsonObject> = emptyMap(),
    required: List<String> = emptyList(), override val entry: Entry? = null,
    private val action: suspend SwarmSession.(Args) -> JsonObject,
) : AgentTool {
    override val capability = "swarm"
    override val offScreen = true
    override val needsResultRead = false
    override val risk = if (verb in setOf(Verb.ReadBoard, Verb.SwarmWait)) Risk.Read else Risk.Write
    override val def = ToolDef(name, Prompts.tool(name), props, required)
    override fun available(ctx: ToolContext) = (ctx.config.childHost as? AgentSession)?.swarm != null
    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val session = checkNotNull((ctx.config.childHost as AgentSession).swarm)
        return try {
            session.open()
            ToolExecution(session.action(a))
        } catch (_: IllegalArgumentException) {
            ToolExecution(buildJsonObject { put("ok", false); put("error", "Check member name, model and limits.") })
        }
    }
}

private fun SwarmSession.summary(log: List<Message>? = null) = buildJsonObject {
    val board = state.value
    put("ok", true)
    put("models", JsonArray(models.map(::JsonPrimitive)))
    put("head", board.head)
    put("used", board.used)
    put("working_limit", board.limits.working)
    put("member_limit", board.limits.members)
    put("token_limit", board.limits.tokens)
    put("members", buildJsonArray {
        for (m in board.members) add(buildJsonObject {
            put("name", m.spec.name)
            put("role", m.spec.role.name)
            put("state", m.phase.name)
            put("stop_requested", m.stopped)
            put("model", m.appliedModel)
            put("requested_model", m.desiredModel)
        })
    })
    if (log != null) put("messages", buildJsonArray {
        for ((seq, post) in log) add(buildJsonObject {
            put("seq", seq)
            put("author", post.author)
            put("channel", post.channel)
            put("kind", post.kind.name)
            put("body", Untrusted.wrap(post.body))
        })
    })
}

internal val swarmTools: List<AgentTool> = listOf(
    BoardTool("manage_swarm", Verb.ManageSwarm, mapOf(
        "action" to str("Operation", listOf("list", "add", "stop", "model")),
        "name" to str("Unique member name. Start with a lowercase ASCII letter."),
        "brief" to str("Bounded task for one member."),
        "role" to str("Member role", listOf("worker", "verifier", "monitor", "narrator")),
        "channels" to str("Comma-separated channel names."),
        "model" to str("A configured model from list."),
    ), listOf("action"), Entry.Opens) { a ->
        when (a.str("action")) {
            "add" -> add(requireNotNull(a.str("name")), requireNotNull(a.str("brief")),
                MemberRole.valueOf(a.str("role") ?: "worker"),
                a.str("channels")?.split(',')?.map { it.trim() }?.toSet().orEmpty(), a.str("model").orEmpty())
            "stop" -> control(requireNotNull(a.str("name")), true)
            "model" -> control(requireNotNull(a.str("name")), false, requireNotNull(a.str("model")))
            "list" -> Unit
            else -> throw IllegalArgumentException()
        }
        summary()
    },
    BoardTool("post_message", Verb.PostMessage, mapOf(
        "request_id" to str("Unique per post. Reuse for retries."),
        "body" to str("Message, with optional @name, @prefix, @all or @#channel."),
        "channel" to str("Channel name."),
        "kind" to str("Post type", PostKind.entries.map { it.name }),
    ), listOf("request_id", "body")) { a ->
        val seq = post(a.str("request_id", max = 128)!!, PostKind.valueOf(a.str("kind") ?: "fyi"),
            a.str("body", max = 16000)!!, a.str("channel").orEmpty())
        buildJsonObject { put("ok", true); put("seq", seq) }
    },
    BoardTool("read_board", Verb.ReadBoard) { summary(unread()) },
    BoardTool("swarm_wait", Verb.SwarmWait) { waitUntilChange(); summary(unread()) },
)
