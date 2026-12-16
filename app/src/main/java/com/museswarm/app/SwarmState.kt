package com.museswarm.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class AgentStatus {
    IDLE, QUEUED, LOADING, DISPATCHING, RUNNING_IN_CLOUD, NEEDS_LOGIN, ERROR
}

data class AgentProfile(
    val id: String,
    val role: String,
    val status: AgentStatus = AgentStatus.IDLE,
    val note: String = ""
)

object SwarmState {
    private val initialProfiles: List<AgentProfile> = buildList {
        add(AgentProfile("MAIN_30B", "Supreme Hub (30B)"))
        for (i in 1..27) {
            val code = "W%02d".format(i)
            add(AgentProfile(code, "Engineer #$i (1B)"))
        }
        for (i in 28..30) {
            val code = "W%02d".format(i)
            add(AgentProfile(code, "Reducer #$i (1B)"))
        }
    }

    private val _profiles = MutableStateFlow(initialProfiles)
    val profiles: StateFlow<List<AgentProfile>> = _profiles.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _activeLog = MutableStateFlow("Ready. Tap any profile to sign in once, then Fire Swarm.")
    val activeLog: StateFlow<String> = _activeLog.asStateFlow()

    fun setRunning(running: Boolean) {
        _isRunning.value = running
    }

    fun log(msg: String) {
        _activeLog.value = msg
    }

    fun updateStatus(id: String, status: AgentStatus, note: String = "") {
        _profiles.update { list ->
            list.map { if (it.id == id) it.copy(status = status, note = note) else it }
        }
    }

    fun resetBatch(ids: List<String>) {
        val set = ids.toSet()
        _profiles.update { list ->
            list.map { if (it.id in set) it.copy(status = AgentStatus.QUEUED, note = "") else it }
        }
    }
}
