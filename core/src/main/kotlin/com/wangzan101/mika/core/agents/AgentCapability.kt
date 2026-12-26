package com.wangzan101.mika.core.agents

import com.wangzan101.mika.core.capability.Capability
import com.wangzan101.mika.core.capability.CapabilityStatus
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.screen.observation.Untrusted
import com.wangzan101.mika.core.tool.*
import kotlinx.serialization.json.*

internal const val AGENTS = "agents"

internal object AgentCapability : Capability {
    override val id = AGENTS
    override val folds = true
    override fun status() = CapabilityStatus.Available
    override fun sections(env: PromptEnv) = emptyList<String>()
    override fun tools() = agentTools
}

private val profileFields = mapOf(
    "name" to str("Worker name or a saved definition in this conversation."),
    "role" to str("Responsibility of this worker."),
    "instructions" to str("Additional guidance for the worker."),
    "model" to str("A configured model from agent_list. Omit for the current model."),
)

private class AgentToolImpl(
    name: String, override val verb: Verb, props: Map<String, JsonObject>, required: List<String>,
    override val entry: Entry? = null,
    private val action: AgentSession.(Args) -> JsonObject,
) : AgentTool {
    override fun available(ctx: ToolContext) = (ctx.config.childHost as? AgentSession)?.backgroundEnabled == true
    override val capability = AGENTS
    override val offScreen = true
    override val needsResultRead = false
    override val risk = if (verb == Verb.AgentList) Risk.Read else Risk.Write
    override val def = ToolDef(name, Prompts.tool(name), props, required)
    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val session = ctx.config.childHost as AgentSession
        return try {
            ToolExecution(session.action(a))
        } catch (e: IllegalArgumentException) {
            ToolExecution(buildJsonObject { put("ok", false); put("error", "invalid agent profile or model") })
        }
    }
}

private fun Args.profile(defaults: AgentDefinition? = null) = AgentDefinition(
    str("name", max = 64)!!, str("role", max = 200) ?: defaults?.role.orEmpty(),
    str("instructions", max = 4000) ?: defaults?.instructions.orEmpty(), str("model", max = 200) ?: defaults?.model,
)

private fun receipt(ok: Boolean) = buildJsonObject {
    put("ok", ok)
    if (!ok) put("error", "agent is not active in this run")
}

internal val agentTools: List<AgentTool> = listOf(
    AgentToolImpl("agent_list", Verb.AgentList, emptyMap(), emptyList(), Entry.Opens) {
        buildJsonObject {
            put("ok", true)
            put("models", JsonArray(models.map(::JsonPrimitive)))
            put("definitions", JsonArray(definitions().map { JsonPrimitive(Untrusted.wrap(it.name)) }))
            put("agents", buildJsonArray {
                for (child in children()) add(buildJsonObject {
                    put("id", child.id)
                    put("name", Untrusted.wrap(nameOf(child.id) ?: child.goal))
                    put("status", child.phase.name.lowercase())
                    child.result?.let { put("result", Untrusted.wrap(it)) }
                })
            })
        }
    },
    AgentToolImpl("agent_start", Verb.AgentStart, profileFields + mapOf(
        "goal" to str("One bounded assignment."), "format" to str("Result format.", listOf("text", "json"))),
        listOf("name", "goal")) { a ->
        val profile = a.profile(definitions().find { it.name == a.str("name") })
        val id = start(a.str("goal", max = 4000)!!, profile, a.str("format"))
        buildJsonObject { put("ok", true); put("id", id) }
    },
    AgentToolImpl("agent_define", Verb.AgentDefine, profileFields, listOf("name", "instructions")) { a ->
        define(a.profile())
        receipt(true)
    },
    AgentToolImpl("agent_message", Verb.AgentMessage, mapOf("id" to str("Worker ID."), "text" to str("Update.")),
        listOf("id", "text")) { a -> receipt(message(a.str("id")!!, a.str("text", max = 4000)!!)) },
    AgentToolImpl("agent_stop", Verb.AgentStop, mapOf("id" to str("Worker ID.")), listOf("id")) { a ->
        receipt(stop(a.str("id")!!))
    },
)
