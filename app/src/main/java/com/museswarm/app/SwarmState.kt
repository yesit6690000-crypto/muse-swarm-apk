package com.museswarm.app

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AgentStatus {
    IDLE, QUEUED, LOADING, DISPATCHING, RUNNING_IN_CLOUD, NEEDS_LOGIN, ERROR
}

data class AgentProfile(
    val id: String,
    val role: String,
    val status: AgentStatus = AgentStatus.IDLE,
    val lastOutput: String = ""
)

data class AttachedItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String
)

data class PipelineLogEntry(
    val time: String,
    val agentId: String,
    val stage: String,
    val message: String,
    val isError: Boolean = false
)

object SwarmState {
    private val initialProfiles: List<AgentProfile> = buildList {
        add(AgentProfile("MAIN_30B", "Supreme Hub (30B)"))
        for (i in 1..27) {
            add(AgentProfile("W%02d".format(i), "Engineer #$i (1B)"))
        }
        for (i in 28..30) {
            add(AgentProfile("W%02d".format(i), "Reducer #$i (1B)"))
        }
    }

    private val _profiles = MutableStateFlow(initialProfiles)
    val profiles: StateFlow<List<AgentProfile>> = _profiles.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _activeBanner = MutableStateFlow("Ready. Tap any profile to log in, attach files/voice, & Fire Swarm.")
    val activeBanner: StateFlow<String> = _activeBanner.asStateFlow()

    private val _logs = MutableStateFlow<List<PipelineLogEntry>>(emptyList())
    val logs: StateFlow<List<PipelineLogEntry>> = _logs.asStateFlow()

    private val _attachments = MutableStateFlow<List<AttachedItem>>(emptyList())
    val attachments: StateFlow<List<AttachedItem>> = _attachments.asStateFlow()

    private val _hybridRelayUrl = MutableStateFlow("")
    val hybridRelayUrl: StateFlow<String> = _hybridRelayUrl.asStateFlow()

    fun setHybridRelayUrl(url: String) {
        _hybridRelayUrl.value = url.trim()
    }

    fun addAttachment(item: AttachedItem) {
        _attachments.update { it + item }
    }

    fun removeAttachment(uri: Uri) {
        _attachments.update { list -> list.filterNot { it.uri == uri } }
    }

    fun clearAttachments() {
        _attachments.value = emptyList()
    }

    fun setRunning(running: Boolean) {
        _isRunning.value = running
    }

    fun banner(msg: String) {
        _activeBanner.value = msg
    }

    fun addLog(agentId: String, stage: String, message: String, isError: Boolean = false) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        _logs.update { current ->
            listOf(PipelineLogEntry(ts, agentId, stage, message, isError)) + current.take(149)
        }
    }

    fun updateStatus(id: String, status: AgentStatus, outputPreview: String = "") {
        _profiles.update { list ->
            list.map {
                if (it.id == id) {
                    it.copy(
                        status = status,
                        lastOutput = if (outputPreview.isNotBlank()) outputPreview else it.lastOutput
                    )
                } else it
            }
        }
    }

    fun resetBatch(ids: List<String>) {
        val set = ids.toSet()
        _profiles.update { list ->
            list.map { if (it.id in set) it.copy(status = AgentStatus.QUEUED) else it }
        }
    }
}
