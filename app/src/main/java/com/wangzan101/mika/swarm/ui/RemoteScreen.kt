package com.wangzan101.mika.swarm.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.swarm.PhoneLink
import com.wangzan101.mika.swarm.RemotePhone
import com.wangzan101.mika.ui.components.*
import kotlinx.coroutines.*
import java.util.UUID

@Composable
internal fun RemoteScreen(back: () -> Unit) {
    val phone = (LocalContext.current.applicationContext as MikaApp).remotePhone
    val link by phone.link.collectAsState()
    val failed by phone.failed.collectAsState()
    PageScaffold(stringResource(R.string.swarm_remote), back) {
        Column(Modifier.fillMaxWidth().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.swarm_disclosure))
            if (failed) Text(stringResource(R.string.swarm_error), color = MaterialTheme.colorScheme.error)
            val access = link
            if (access == null) Join(phone) else Connected(phone, access)
        }
    }
}

@Composable
private fun Field(label: String, value: String, secret: Boolean = false, change: (String) -> Unit) {
    MikaTextField(value, change, Modifier.fillMaxWidth(), singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        label = { Text(label) })
}

@Composable
private fun Join(phone: RemotePhone) {
    var create by remember { mutableStateOf(false) }
    var server by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var node by remember { mutableStateOf("") }
    var code by remember(create) { mutableStateOf("") }
    val action = rememberAction()
    Row {
        Checkbox(create, { create = it })
        Text(stringResource(R.string.swarm_create))
    }
    Field("HTTPS", server) { server = it }
    Field("ID", id) { id = it }
    Field(stringResource(R.string.models_group_name), label) { label = it }
    if (create) Field("node", node) { node = it }
    Field(if (create) "key" else stringResource(R.string.relay_code), code, true) { code = it }
    MikaButton(stringResource(if (create) R.string.swarm_create else R.string.mcp_connect_connect), {
        val args = listOf(server.trim(), id.trim(), label.trim(), node.trim(), code.trim())
        val owner = create
        action {
            if (owner) phone.create(args[0], args[1], args[2], args[3], args[4])
            else phone.join(args[0], args[1], args[2], args[4])
        }
    }, enabled = server.isNotBlank() && id.isNotBlank() && label.isNotBlank() && code.isNotBlank() && (!create || node.isNotBlank()))
}

private data class RemoteView(val state: BoardState, val messages: List<Message>, val devices: List<RemoteDevice>)

@Composable
private fun Connected(phone: RemotePhone, link: PhoneLink) {
    val action = rememberAction()
    var board by remember(link) { mutableStateOf<RemoteView?>(null) }
    var offline by remember { mutableStateOf(false) }
    val store = link.store
    val id = link.id
    LaunchedEffect(link) {
        while (isActive) {
            try {
                board = withContext(Dispatchers.IO) {
                    val state = store.snapshot(id)
                    val log = store.read(id, (state.head - 100).coerceAtLeast(0)).filter { it.seq <= state.head }
                    RemoteView(state, log, if (link.owner) store.devices(id, "lead") else emptyList())
                }
                offline = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                offline = true
                board = null
            }
            delay(3000)
        }
    }
    SelectionContainer { Text("${link.server}\n$id\n${link.node}") }
    if (offline) Text(stringResource(R.string.swarm_error), color = MaterialTheme.colorScheme.error)
    var grant by remember(link) { mutableStateOf("") }
    if (!link.working) Field(stringResource(R.string.swarm_note), grant, true) { grant = it }
    MikaButton(stringResource(if (link.working) R.string.agent_stop else R.string.agent_start), {
        val note = grant
        action { phone.work(link, !link.working, note) }
    })
    TextButton({ action { phone.forget() } }) { Text(stringResource(R.string.swarm_disconnect)) }
    val view = board ?: return
    if (link.owner) {
        MikaButton(stringResource(R.string.swarm_combine), { action { phone.coordinate(link) } },
            enabled = view.state.used < view.state.limits.tokens && view.messages.isNotEmpty())
        OwnerControls(link, view)
    }
    Text(stringResource(R.string.swarm_tokens) + "  ${view.state.used} / ${view.state.limits.tokens}")
    for (m in view.state.members) {
        HorizontalDivider()
        Text("${m.spec.name} · ${m.spec.role} · ${m.phase}")
        Text(m.spec.node)
        Text(m.appliedModel + if (m.appliedModel == m.desiredModel) "" else " → ${m.desiredModel}")
    }
    for (message in view.messages) {
        HorizontalDivider()
        Text("#${message.seq}  ${message.post.author} · ${message.post.kind}")
        SelectionContainer { Text(message.post.body) }
    }
}

@Composable
private fun OwnerControls(link: PhoneLink, view: RemoteView) {
    val store = link.store
    val id = link.id
    val action = rememberAction()
    var invite by remember(link) { mutableStateOf("") }
    var selected by remember(link) { mutableStateOf(link.node) }
    var name by remember { mutableStateOf("") }
    var brief by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(MemberRole.worker) }
    var request by remember { mutableStateOf(UUID.randomUUID().toString()) }
    TextButton({ action { invite = store.invite(id, "lead") } }) { Text(stringResource(R.string.swarm_invite)) }
    if (invite.isNotEmpty()) SelectionContainer { Text(invite) }
    for (device in view.devices) {
        HorizontalDivider()
        Row {
            RadioButton(selected == device.node, { selected = device.node })
            Text("${device.label} · ${device.kind}\n${device.node}")
        }
    }
    if (selected != link.node) {
        TextButton({
            val target = selected
            action { store.revoke(id, "lead", target) }
        }) { Text(stringResource(R.string.swarm_revoke)) }
    }
    Field(stringResource(R.string.models_group_name), name) { name = it }
    Field(stringResource(R.string.swarm_model), model) { model = it }
    for (r in MemberRole.entries.filter { it != MemberRole.coordinator }) {
        Row {
            RadioButton(role == r, { role = r })
            Text(r.name)
        }
    }
    val target = selected
    val member = name.trim()
    val preferred = model.trim()
    MikaTextField(brief, { brief = it; request = UUID.randomUUID().toString() },
        label = { Text(stringResource(R.string.swarm_post)) })
    val post = Post("lead", request, PostKind.decision, brief)
    val spec = MemberSpec(member, brief, target, role, model = preferred)
    MikaButton(stringResource(R.string.add), { action { store.add(id, "lead", listOf(spec)) } },
        enabled = member.isNotBlank() && brief.isNotBlank() && view.devices.any { it.node == target })
    MikaButton(stringResource(R.string.swarm_post), { action { store.post(id, post) } }, enabled = brief.isNotBlank())
    if (view.state.members.any { it.spec.name == member && !it.stopped && it.spec.role != MemberRole.coordinator }) {
        TextButton({ action { store.control(id, "lead", member, true) } }) { Text(stringResource(R.string.agent_stop)) }
        TextButton({ action { store.control(id, "lead", member, false, preferred) } }, enabled = preferred.isNotEmpty()) {
            Text(stringResource(R.string.swarm_model))
        }
        TextButton({ action { store.reassign(id, "lead", member, target) } }) { Text(stringResource(R.string.swarm_move)) }
    }
    LimitsEditor(view.state.limits) { limits, _ -> store.resize(id, "lead", limits) }
}
