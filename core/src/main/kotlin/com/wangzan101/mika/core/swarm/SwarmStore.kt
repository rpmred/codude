package com.wangzan101.mika.core.swarm

import kotlinx.serialization.Serializable

@Serializable enum class PostKind { decision, failure, review, stuck, quota, error, fyi }
@Serializable enum class MemberPhase { idle, queued, working, stuck, quota, stopped, error }
@Serializable enum class MemberRole { coordinator, worker, verifier, monitor, narrator }

@Serializable data class MemberSpec(
    val name: String, val brief: String, val node: String, val role: MemberRole = MemberRole.worker,
    val channels: Set<String> = emptySet(), val model: String = "",
)
@Serializable data class Member(
    val spec: MemberSpec, val phase: MemberPhase, val lastRead: Long, val lastNudged: Long,
    val stopped: Boolean, val desiredModel: String, val appliedModel: String,
)
@Serializable data class Post(
    val author: String, val requestId: String, val kind: PostKind, val body: String, val channel: String = "",
)
@Serializable data class Message(val seq: Long, val post: Post)
@Serializable data class Limits(val working: Int = 4, val members: Int = 16, val tokens: Long = 5_000_000) {
    init { require(working > 0 && members > 0 && tokens > 0) }
}

/** Bound to a device. Reading for display must not move any worker's cursor. */
interface SwarmStore {
    fun create(id: String, title: String, coordinator: String, limits: Limits = Limits())
    fun add(id: String, actor: String, members: List<MemberSpec>)
    fun members(id: String): List<Member>
    fun post(id: String, post: Post): Long
    fun read(id: String, after: Long, count: Int = 100): List<Message>
    fun acknowledge(id: String, member: String, through: Long)
    fun park(id: String, member: String): Boolean
    fun control(id: String, actor: String, member: String, stop: Boolean, model: String = "")
}

internal fun checkName(name: String) {
    require(name.matches(Regex("[a-z][a-z0-9_-]{0,62}")) && name != "all")
}

internal fun Post.targets(members: List<Member>): Set<String> {
    val result = mutableSetOf<String>()
    if (kind in setOf(PostKind.stuck, PostKind.error, PostKind.quota, PostKind.failure, PostKind.review)) {
        result += members.single { it.spec.role == MemberRole.coordinator }.spec.name
    }
    for (match in Regex("""(?<![\w@])@(#?[a-z][a-z0-9_-]*)(?![\w-])""").findAll(body)) {
        val token = match.groupValues[1]
        val targets = when {
            token == "all" -> members
            token.startsWith('#') -> members.filter { token.drop(1) in it.spec.channels }
            else -> members.filter { it.spec.name == token }.ifEmpty { members.filter { it.spec.name.startsWith(token) } }
        }
        result += targets.map { it.spec.name }
    }
    result.remove(author)
    return result
}
