package com.museswarm.app

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AgentStatus {
    IDLE, QUEUED, PLANNING, LOADING, DISPATCHING, RUNNING_IN_CLOUD, DONE, COLLECTED, NEEDS_LOGIN, ERROR
}

data class AgentProfile(
    val id: String,
    val role: String,
    val isLoggedIn: Boolean = false,
    val status: AgentStatus = AgentStatus.IDLE,
    val progress: Int = 0,
    val shortNotice: String = "",
    val assignedTask: String = "",
    val lastOutput: String = ""
)

data class AttachedItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String
)

data class DeliverableLink(
    val agentId: String,
    val url: String,
    val time: String
)

data class PipelineLogEntry(
    val time: String,
    val agentId: String,
    val stage: String,
    val message: String,
    val isError: Boolean = false
)

object SwarmState {
    private const val PREFS_NAME = "muse_swarm_prefs"
    private const val KEY_LOGGED_IN = "logged_in_ids"

    private val initialProfiles: List<AgentProfile> = buildList {
        add(AgentProfile("MAIN_30B", "Principal Architect (30B)"))
        for (i in 1..27) {
            add(AgentProfile("W%02d".format(i), "Senior SWE #$i (1B)"))
        }
        for (i in 28..30) {
            add(AgentProfile("W%02d".format(i), "Senior QA SWE #$i (1B)"))
        }
    }

    private val _profiles = MutableStateFlow(initialProfiles)
    val profiles: StateFlow<List<AgentProfile>> = _profiles.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _freshThreadMode = MutableStateFlow(true)
    val freshThreadMode: StateFlow<Boolean> = _freshThreadMode.asStateFlow()

    private val _activeBanner = MutableStateFlow("Tap profiles to sign in once. Principal Architect + 30 Senior SWEs ready.")
    val activeBanner: StateFlow<String> = _activeBanner.asStateFlow()

    private val _logs = MutableStateFlow<List<PipelineLogEntry>>(emptyList())
    val logs: StateFlow<List<PipelineLogEntry>> = _logs.asStateFlow()

    private val _attachments = MutableStateFlow<List<AttachedItem>>(emptyList())
    val attachments: StateFlow<List<AttachedItem>> = _attachments.asStateFlow()

    private val _deliverableLinks = MutableStateFlow<List<DeliverableLink>>(emptyList())
    val deliverableLinks: StateFlow<List<DeliverableLink>> = _deliverableLinks.asStateFlow()

    private val _hybridRelayUrl = MutableStateFlow("")
    val hybridRelayUrl: StateFlow<String> = _hybridRelayUrl.asStateFlow()

    fun loadSavedLogins(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getStringSet(KEY_LOGGED_IN, emptySet()) ?: emptySet()
        _profiles.update { list ->
            list.map {
                val logged = it.id in saved
                it.copy(
                    isLoggedIn = logged,
                    shortNotice = if (logged) "Ready" else "Tap to login"
                )
            }
        }
    }

    fun markLoggedIn(context: Context, id: String, loggedIn: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = (prefs.getStringSet(KEY_LOGGED_IN, emptySet()) ?: emptySet()).toMutableSet()
        if (loggedIn) current.add(id) else current.remove(id)
        prefs.edit().putStringSet(KEY_LOGGED_IN, current).apply()

        _profiles.update { list ->
            list.map {
                if (it.id == id) {
                    it.copy(
                        isLoggedIn = loggedIn,
                        status = if (loggedIn && it.status == AgentStatus.NEEDS_LOGIN) AgentStatus.IDLE else it.status,
                        shortNotice = if (loggedIn) "Ready" else "Tap to login"
                    )
                } else it
            }
        }
    }

    fun getReadyWorkerIds(): ArrayList<String> {
        return ArrayList(
            _profiles.value
                .filter { it.id != "MAIN_30B" && it.isLoggedIn }
                .map { it.id }
        )
    }

    fun setFreshThreadMode(enabled: Boolean) {
        _freshThreadMode.value = enabled
    }

    fun addDeliverableLinks(agentId: String, urls: List<String>) {
        if (urls.isEmpty()) return
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        _deliverableLinks.update { existing ->
            val existingUrls = existing.map { it.url }.toSet()
            val fresh = urls.filter { it !in existingUrls }.map { DeliverableLink(agentId, it, ts) }
            fresh + existing
        }
    }

    fun setHybridRelayUrl(url: String) {
        _hybridRelayUrl.value = url.trim()
    }

    fun addAttachment(item: AttachedItem) {
        _attachments.update { it + item }
    }

    fun removeAttachment(uri: Uri) {
        _attachments.update { list -> list.filterNot { it.uri == uri } }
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

    fun updateStatus(
        id: String,
        status: AgentStatus,
        outputPreview: String = "",
        assignedTask: String = "",
        progress: Int? = null,
        shortNotice: String? = null
    ) {
        _profiles.update { list ->
            list.map {
                if (it.id == id) {
                    it.copy(
                        status = status,
                        progress = progress?.coerceIn(0, 100) ?: it.progress,
                        shortNotice = shortNotice ?: it.shortNotice,
                        assignedTask = if (assignedTask.isNotBlank()) assignedTask else it.assignedTask,
                        lastOutput = if (outputPreview.isNotBlank()) outputPreview else it.lastOutput
                    )
                } else it
            }
        }
    }

    fun resetBatch(ids: List<String>) {
        val set = ids.toSet()
        _profiles.update { list ->
            list.map {
                if (it.id in set) {
                    it.copy(
                        status = AgentStatus.QUEUED,
                        progress = 5,
                        shortNotice = "Queued...",
                        lastOutput = ""
                    )
                } else it
            }
        }
    }

    fun buildMasterMarkdownReport(): String {
        val sb = StringBuilder()
        sb.appendLine("# MuseSwarm v9 — Master Engineering Report")
        sb.appendLine()
        val main = _profiles.value.firstOrNull { it.id == "MAIN_30B" }
        if (main != null && main.lastOutput.isNotBlank()) {
            sb.appendLine("## Principal Architect (MAIN_30B)")
            sb.appendLine(main.lastOutput)
            sb.appendLine()
        }
        val workers = _profiles.value.filter { it.id != "MAIN_30B" && it.lastOutput.isNotBlank() }
        if (workers.isNotEmpty()) {
            sb.appendLine("## Senior Software Engineers (${workers.size})")
            workers.forEach { w ->
                sb.appendLine("### ${w.id} · ${w.role} (${w.progress}%)")
                if (w.assignedTask.isNotBlank()) sb.appendLine("**Task:** ${w.assignedTask}")
                sb.appendLine(w.lastOutput)
                sb.appendLine()
            }
        }
        val links = _deliverableLinks.value
        if (links.isNotEmpty()) {
            sb.appendLine("## Extracted Deliverable Links")
            links.forEach { sb.appendLine("- [${it.agentId}] ${it.url}") }
        }
        return sb.toString()
    }
}
