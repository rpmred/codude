package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.Verb
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class HookEvent { beforeSession, afterSession, beforeModel, afterModel, beforeTool, afterTool }
data class Hook(val event: HookEvent, val required: Boolean, val check: suspend (String) -> Boolean)
class HookBlocked : Exception("Required action check failed")

/** One instance per task. A post-action failure cannot undo the action or authorize a retry. */
class RunHooks(
    private val hooks: List<Hook> = emptyList(),
    private val safety: SourceChecks? = null,
) {
    @Volatile private var blocked = false

    suspend fun fire(event: HookEvent, name: String = "") {
        if (blocked) throw HookBlocked()
        for (hook in hooks) {
            if (hook.event != event) continue
            val passed = try { hook.check(name) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            if (!passed && hook.required) {
                blocked = true
                throw HookBlocked()
            }
        }
    }

    suspend fun before(name: String, risk: Risk, args: JsonObject) {
        fire(HookEvent.beforeTool, name)
        if (risk != Risk.External || safety == null) return
        val score = try { safety.score(args) } catch (_: Exception) { null }
        if (score == null || score !in 0..49) {
            blocked = true
            throw HookBlocked()
        }
    }

    suspend fun after(name: String, verb: Verb?, output: JsonObject) {
        safety?.observe(verb, output)
        fire(HookEvent.afterTool, name)
    }
}

enum class ContentOrigin { Owner, Web, File, Agent, Other }

/** Conservative literal provenance for external tool arguments. Never grants an existing denied action. */
class SourceChecks(
    private val ownerText: String,
    private val assess: (Set<ContentOrigin>) -> Int? = { origins ->
        when {
            origins.any { it == ContentOrigin.Web || it == ContentOrigin.File || it == ContentOrigin.Agent } -> 100
            ContentOrigin.Other in origins -> 50
            else -> 0
        }
    },
) {
    private val evidence = mutableListOf<Pair<ContentOrigin, String>>()
    private var remaining = 128 * 1024
    private var incomplete = false

    @Synchronized fun observe(verb: Verb?, output: JsonObject) {
        val origin = when (verb) {
            Verb.WebSearch, Verb.WebFetch, Verb.ReadPage, Verb.Navigate, Verb.EvaluateJs, Verb.SiteCommand -> ContentOrigin.Web
            Verb.ReadFile, Verb.SearchFiles, Verb.JobOutput, Verb.RunCommand -> ContentOrigin.File
            Verb.SpawnAgent, Verb.AgentList, Verb.ReadBoard, Verb.SwarmWait, Verb.AgentMessage -> ContentOrigin.Agent
            else -> return
        }
        val text = output.toString()
        if (text.length > remaining) { incomplete = true; return }
        remaining -= text.length
        evidence.add(origin to text)
    }

    @Synchronized fun score(args: JsonObject): Int? {
        if (incomplete) return null
        val origins = mutableSetOf<ContentOrigin>()
        fun walk(value: JsonElement) {
            when (value) {
                is JsonObject -> value.values.forEach(::walk)
                is JsonArray -> value.forEach(::walk)
                is JsonPrimitive -> if (value.isString && value.content.isNotBlank()) {
                    val text = value.content
                    if (text in ownerText) origins += ContentOrigin.Owner
                    else {
                        val sources = evidence.filter { text in it.second }.map { it.first }
                        origins += sources.ifEmpty { listOf(ContentOrigin.Other) }
                    }
                }
            }
        }
        walk(args)
        if (origins.isEmpty()) return null
        return assess(origins)
    }
}
