package com.wangzan101.mika.swarm.ui

import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.MikaButton

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.PageScaffold
import kotlinx.coroutines.*
import java.util.UUID

@Composable
fun SwarmScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val hub = (context.applicationContext as MikaApp).swarms
    var remote by remember { mutableStateOf(false) }
    if (remote) {
        BackHandler { remote = false }
        RemoteScreen { remote = false }
        return
    }
    val flags = remember { FeatureFlags.get(context) }
    var enabled by remember { mutableStateOf(flags.localSwarm()) }
    val sessions by hub.live.collectAsState()
    var selected by remember { mutableStateOf<String?>(null) }
    val id = selected
    if (id != null) {
        BackHandler { selected = null }
        BoardScreen(hub.store, id, sessions[id]) { selected = null }
        return
    }
    val history by produceState(emptyMap<String, String>(), sessions) {
        value = withContext(Dispatchers.IO) { hub.store.archive() }
    }
    PageScaffold(stringResource(R.string.swarm_title), onBack, scrollState = rememberScrollState()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.swarm_enable), Modifier.weight(1f))
                MikaSwitch(enabled, { flags.setLocalSwarm(it); enabled = it }, Modifier.testTag("swarm-enabled"))
            }
            TextButton({ remote = true }, Modifier.testTag("remote-swarm")) { Text(stringResource(R.string.swarm_remote)) }
            LimitsEditor(hub.defaults(), hub.deviceLimit()) { limits, device -> hub.configure(limits, device!!) }
            for ((key, title) in history) {
                HorizontalDivider()
                TextButton(onClick = { selected = key }, Modifier.testTag("board-$key")) { Text(title) }
            }
        }
    }
}

@Composable
internal fun LimitsEditor(initial: Limits, device: Int? = null, save: (Limits, Int?) -> Unit) {
    var working by remember(initial) { mutableStateOf(initial.working.toString()) }
    var members by remember(initial) { mutableStateOf(initial.members.toString()) }
    var tokens by remember(initial) { mutableStateOf(initial.tokens.toString()) }
    var slots by remember(device) { mutableStateOf(device.toString()) }
    @Composable fun field(label: Int, tag: String, value: String, change: (String) -> Unit) {
        MikaTextField(value, change, Modifier.fillMaxWidth().testTag(tag), label = { Text(stringResource(label)) },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
    if (device != null) field(R.string.swarm_device, "device", slots) { slots = it }
    field(R.string.swarm_working_limit, "working", working) { working = it }
    field(R.string.swarm_members, "members", members) { members = it }
    field(R.string.swarm_tokens, "tokens", tokens) { tokens = it }
    val w = working.toIntOrNull() ?: 0
    val m = members.toIntOrNull() ?: 0
    val t = tokens.toLongOrNull() ?: 0L
    val d = slots.toIntOrNull()
    val focus = LocalFocusManager.current
    val action = rememberAction()
    MikaButton(stringResource(R.string.save), onClick = { focus.clearFocus(); action { save(Limits(w, m, t), d) } }, Modifier.testTag("save-limits"),
        enabled = w > 0 && m > 0 && t > 0 && (device == null || (d ?: 0) > 0))
}

@Composable
internal fun rememberAction(): (suspend () -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    if (failed) Text(stringResource(R.string.swarm_error), color = MaterialTheme.colorScheme.error)
    return { block ->
        scope.launch {
            failed = try {
                withContext(Dispatchers.IO) { block() }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                true
            }
        }
    }
}

@Composable
internal fun BoardScreen(store: SqliteSwarmStore, id: String, session: SwarmSession?, back: () -> Unit) {
    val snapshot by produceState<BoardState?>(null, id, session) {
        if (session != null) session.state.collect { value = it }
        else value = withContext(Dispatchers.IO) { store.snapshot(id) }
    }
    val board = snapshot ?: return
    var through by remember(id) { mutableStateOf<Long?>(null) }
    val cursor = through ?: (board.head - 100).coerceAtLeast(0)
    val posts by produceState(emptyList<Message>(), id, board.head, cursor) {
        value = withContext(Dispatchers.IO) { store.read(id, cursor) }
    }
    val focus = LocalFocusManager.current
    var body by remember(id) { mutableStateOf("") }
    var request by remember(id) { mutableStateOf(UUID.randomUUID().toString()) }
    LaunchedEffect(posts, request) {
        if (posts.any { it.post.author == "lead" && it.post.requestId == request }) {
            body = ""
            request = UUID.randomUUID().toString()
        }
    }
    PageScaffold(session?.title ?: stringResource(R.string.swarm_read), back, scrollState = rememberScrollState()) {
        Column(Modifier.fillMaxWidth().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val action = rememberAction()
            for (member in board.members) key(member.spec.name) {
                val name = member.spec.name
                HorizontalDivider()
                Text(name, style = MaterialTheme.typography.titleMedium)
                val phase = when (member.phase) {
                    MemberPhase.idle -> R.string.swarm_idle
                    MemberPhase.queued -> R.string.swarm_queued
                    MemberPhase.working -> R.string.swarm_working
                    MemberPhase.stuck -> R.string.swarm_stuck
                    MemberPhase.quota -> R.string.swarm_quota
                    MemberPhase.stopped -> R.string.swarm_stopped
                    MemberPhase.error -> R.string.swarm_error
                }
                Text(stringResource(phase) + " · " + member.spec.node)
                if (member.appliedModel.isNotBlank()) Text(member.appliedModel)
                if (member.desiredModel != member.appliedModel && member.desiredModel.isNotBlank()) Text("→ " + member.desiredModel)
                if (session != null && member.spec.role != MemberRole.coordinator && !member.stopped) {
                    Row {
                        TextButton({ action { session.control(name, true) } }, Modifier.testTag("stop-$name")) {
                            Text(stringResource(R.string.agent_stop))
                        }
                        var choosing by remember { mutableStateOf(false) }
                        Column {
                            TextButton({ choosing = !choosing }, Modifier.testTag("model-$name")) { Text(stringResource(R.string.swarm_model)) }
                            if (choosing) for (model in session.models) {
                                TextButton({
                                    choosing = false
                                    action { session.control(name, false, model) }
                                }) { Text(model) }
                            }
                        }
                    }
                }
            }
            HorizontalDivider()
            Text(stringResource(R.string.swarm_tokens) + "  ${board.used} / ${board.limits.tokens}")
            if (board.used >= board.limits.tokens) Text(stringResource(R.string.swarm_quota))
            if (session != null) {
                LimitsEditor(board.limits) { limits, _ -> session.resize(limits) }
                MikaTextField(body, { body = it; request = UUID.randomUUID().toString() },
                    Modifier.testTag("message").fillMaxWidth(), label = { Text(stringResource(R.string.swarm_post)) })
                MikaButton(stringResource(R.string.swarm_post), {
                    focus.clearFocus()
                    val text = body
                    val key = request
                    action { session.post(key, PostKind.fyi, text) }
                }, Modifier.testTag("post"), enabled = body.isNotBlank() && body.length <= 16000)
                if (session.canFork) {
                    var forkBrief by remember { mutableStateOf("") }
                    MikaTextField(forkBrief, { forkBrief = it }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.arms_goal)) })
                    TextButton({
                        val text = forkBrief
                        forkBrief = ""
                        action { session.fork(text) }
                    }, Modifier.testTag("fork-member"), enabled = forkBrief.isNotBlank() && forkBrief.length <= 4000) {
                        Text(stringResource(R.string.swarm_fork))
                    }
                }
            }
            if (cursor > 0) TextButton({ through = (cursor - 100).coerceAtLeast(0) }) { Text("← #$cursor") }
            for ((seq, post) in posts) {
                HorizontalDivider()
                Text("#$seq  ${post.author} · ${post.kind}" + post.channel.takeIf { it.isNotBlank() }?.let { " #$it" }.orEmpty())
                Text(post.body)
            }
            if (cursor + 100 < board.head) TextButton({ through = (cursor + 100).takeIf { it + 100 < board.head } }) {
                Text("#${cursor + 101} →")
            }
        }
    }
}
