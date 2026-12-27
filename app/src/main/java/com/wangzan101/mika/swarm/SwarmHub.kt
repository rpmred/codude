package com.wangzan101.mika.swarm

import android.app.ActivityManager
import android.content.Context
import com.wangzan101.mika.core.agents.AgentSlots
import com.wangzan101.mika.core.swarm.*
import com.wangzan101.mika.miniapp.AndroidSqlDb
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The owner edits limits here. Agents only receive snapshots through their tools. */
class SwarmHub(context: Context) {
    private val prefs = context.getSharedPreferences("swarm", Context.MODE_PRIVATE)
    private val low = context.getSystemService(ActivityManager::class.java).isLowRamDevice
    val slots = AgentSlots(deviceLimit())
    val store by lazy {
        SqliteSwarmStore(AndroidSqlDb(context.filesDir.resolve("swarm.db"), false), "local").apply { recover() }
    }
    private val sessions = MutableStateFlow<Map<String, SwarmSession>>(emptyMap())
    val live = sessions.asStateFlow()

    fun defaults() = Limits(prefs.getInt("working", if (low) 2 else 4),
        prefs.getInt("members", 16), prefs.getLong("tokens", 5_000_000L))

    fun deviceLimit() = prefs.getInt("background_slots", if (low) 1 else 3)

    fun configure(limits: Limits, device: Int) {
        require(device > 0)
        check(prefs.edit().putInt("working", limits.working).putInt("members", limits.members)
            .putLong("tokens", limits.tokens).putInt("background_slots", device).commit())
        slots.resize(device)
        sessions.value.values.forEach { if (it.state.value.limits != limits) it.resize(limits) }
    }

    fun attach(session: SwarmSession) {
        sessions.update { it + (session.id to session) }
        session.onClose { sessions.update { it - session.id } }
    }
}
