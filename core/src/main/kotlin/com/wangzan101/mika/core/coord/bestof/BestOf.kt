package com.wangzan101.mika.core.coord.bestof

import com.wangzan101.mika.core.agents.AgentSlots
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.swarm.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** No generic task dispatcher. Each arm gets only its private files and the same pre-read web evidence. */
class BestOf(private val slots: AgentSlots) {
    suspend fun run(
        brief: String, arms: List<WorkspaceBranch>, model: ChatModel,
        evidence: List<String> = emptyList(),
        finished: suspend (Int, WorkerTurn) -> Unit,
    ) = coroutineScope {
        require(brief.isNotBlank() && arms.isNotEmpty() && arms.distinct().size == arms.size)
        val tool = ToolSpec("files", "List, read, write or delete UTF-8 files in your private copy. Use relative paths.",
            """{"type":"object","properties":{"action":{"type":"string","enum":["list","read","write","delete"]},"path":{"type":"string"},"content":{"type":"string"}},"required":["action"]}""")
        arms.mapIndexed { index, arm ->
            async {
                slots.working {
                    val spec = MemberSpec("arm$index", brief, "local")
                    val member = Member(spec, MemberPhase.working, 0, 0, false, model.name, "")
                    var step = 0
                    val agent = RemoteAgent(mapOf(model.name to model), listOf(tool)) { _, args ->
                        fun field(key: String) = args.getValue(key).jsonPrimitive.also { require(it.isString) }.content
                        when (val action = field("action")) {
                            "list" -> arm.files().keys.joinToString("\n")
                            "read" -> arm.files().getValue(field("path")).decodeToString(throwOnInvalidSequence = true)
                            "delete", "write" -> {
                                val data = if (action == "delete") null else field("content").encodeToByteArray()
                                require(step < 15)
                                arm.checkpoint(step++)
                                arm.edit(field("path"), data)
                                "saved"
                            }
                            else -> throw IllegalArgumentException()
                        }
                    }
                    finished(index, agent.turn(WorkInput(member, null, evidence)))
                }
            }
        }.awaitAll()
        Unit
    }
}
