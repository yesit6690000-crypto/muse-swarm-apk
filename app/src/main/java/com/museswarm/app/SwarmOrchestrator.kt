package com.museswarm.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

object SwarmOrchestrator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    val phase = MutableStateFlow("IDLE")
    val activeRunId = MutableStateFlow("")

    fun startSwarm(context: Context, goal: String, workerIds: List<String>) {
        if (goal.isBlank()) return
        val runId = "R${System.currentTimeMillis() % 10000}"
        activeRunId.value = runId
        phase.value = "PLANNING"
        FileBridge.workerPayloads.remove("MAIN_30B")
        FileBridge.log("Starting Swarm $runId for ${workerIds.size} workers")

        val plannerPrompt = SwarmBus.buildPlannerPrompt(runId, goal, workerIds)
        mainHandler.post {
            val mainWv = MuseWebViewPool.getOrCreate("MAIN_30B", context)
            WebViewConfigurator.injectPrompt(mainWv, plannerPrompt)
        }

        scope.launch {
            // Wait up to 45s for MAIN_30B planner output
            var plannerOutput = ""
            repeat(45) {
                delay(1000)
                val captured = FileBridge.workerPayloads["MAIN_30B"] ?: ""
                if (captured.contains("@@@END") || captured.length > 300) {
                    plannerOutput = captured
                    return@repeat
                }
            }

            val tasks = SwarmBus.parseWorkerTasks(plannerOutput, workerIds, goal)
            phase.value = "DISPATCHING"

            // Dispatch in bounded waves of 4 workers to match 5-slot LRU pool
            tasks.entries.chunked(4).forEach { wave ->
                wave.forEach { (id, task) ->
                    FileBridge.workerStates[id] = "RUNNING"
                    val env = SwarmBus.buildWorkerEnvelope(runId, id, "Senior SWE", goal, task)
                    mainHandler.post {
                        val wv = MuseWebViewPool.getOrCreate(id, context)
                        WebViewConfigurator.injectPrompt(wv, env)
                    }
                    delay(1200)
                }
                delay(8000)
            }
            phase.value = "READY_TO_COLLECT"
            FileBridge.log("Wave dispatch complete for $runId")
        }
    }

    fun collectAndAudit(context: Context, goal: String) {
        val runId = activeRunId.value.ifBlank { "R${System.currentTimeMillis() % 10000}" }
        phase.value = "AUDITING"

        scope.launch {
            val deliverables = FileBridge.workerPayloads
                .filterKeys { it != "MAIN_30B" }
                .map { (id, raw) ->
                    val d = SwarmBus.extractDeepContent(id, raw, raw)
                    FileBridge.saveTextFile(d.fileName, d.rawContent)
                    FileBridge.workerStates[id] = "AUDITED"
                    d
                }

            if (deliverables.isEmpty()) {
                phase.value = "IDLE"
                FileBridge.log("Collect skipped: no worker payloads yet")
                return@launch
            }

            val manifestJson = SwarmBus.buildManifestJson(runId, goal, deliverables)
            val manifestFile = FileBridge.saveTextFile("SWARM_MANIFEST_$runId.json", manifestJson)
            val files = deliverables.mapNotNull { FileBridge.getFile(it.fileName) } + manifestFile
            FileBridge.queueFilesForMainUpload(files)

            val auditPrompt = SwarmBus.buildPrincipalAuditPrompt(runId, goal, deliverables)
            mainHandler.post {
                val mainWv = MuseWebViewPool.getOrCreate("MAIN_30B", context)
                WebViewConfigurator.injectPrompt(mainWv, auditPrompt)
            }
            phase.value = "COMPLETE"
            FileBridge.log("Audit dispatched to MAIN_30B (${deliverables.size} files)")
        }
    }
}
