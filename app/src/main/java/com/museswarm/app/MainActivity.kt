package com.museswarm.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.ValueCallback
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var pendingPickerCallback: ValueCallback<Array<Uri>>? = null
    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            pendingPickerCallback?.onReceiveValue(uris.toTypedArray())
            pendingPickerCallback = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileBridge.init(applicationContext)
        LocalIntercomServer.start()

        val svcIntent = Intent(this, SwarmForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }

        MuseWebViewPool.onFileChooserCallback = { callback ->
            pendingPickerCallback = callback
            filePickerLauncher.launch(arrayOf("*/*"))
            true
        }

        val profiles = listOf("MAIN_30B") + (1..30).map { "W%02d".format(it) }

        setContent {
            MaterialTheme {
                var selectedProfile by remember { mutableStateOf("MAIN_30B") }
                var userGoal by remember { mutableStateOf("") }
                var statusText by remember { mutableStateOf("Ready • Intercom http://127.0.0.1:8765") }
                val scope = rememberCoroutineScope()

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0F172A))
                        .padding(8.dp)
                ) {
                    Text(
                        text = "MuseSwarm v16 • $statusText",
                        color = Color(0xFF38BDF8),
                        style = MaterialTheme.typography.labelLarge
                    )

                    Spacer(Modifier.height(6.dp))

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(profiles) { id ->
                            val isSelected = id == selectedProfile
                            FilterChip(
                                selected = isSelected,
                                onClick = { selectedProfile = id },
                                label = { Text(id) }
                            )
                        }
                    }

                    Spacer(Modifier.height(6.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = userGoal,
                            onValueChange = { userGoal = it },
                            placeholder = { Text("Enter master goal for MAIN_30B...") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                    }

                    Spacer(Modifier.height(6.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(onClick = {
                            val runId = "R${System.currentTimeMillis() % 10000}"
                            val activeWorkers = (1..5).map { "W%02d".format(it) }
                            val plannerPrompt = SwarmBus.buildPlannerPrompt(runId, userGoal, activeWorkers)
                            val mainWv = MuseWebViewPool.getOrCreate("MAIN_30B", this@MainActivity)
                            WebViewConfigurator.injectPrompt(mainWv, plannerPrompt)
                            statusText = "Dispatched planner ($runId) to MAIN_30B"
                        }) { Text("1. Split & Fire") }

                        Button(onClick = {
                            scope.launch {
                                val runId = "R${System.currentTimeMillis() % 10000}"
                                val deliverables = FileBridge.workerPayloads.map { (id, raw) ->
                                    val d = SwarmBus.extractDeepContent(id, raw, raw)
                                    FileBridge.saveTextFile(d.fileName, d.rawContent)
                                    d
                                }
                                if (deliverables.isEmpty()) {
                                    statusText = "No worker payloads captured yet"
                                    return@launch
                                }
                                val files = deliverables.mapNotNull { FileBridge.getFile(it.fileName) }
                                FileBridge.queueFilesForMainUpload(files)
                                val auditPrompt = SwarmBus.buildPrincipalAuditPrompt(runId, userGoal, deliverables)
                                val mainWv = MuseWebViewPool.getOrCreate("MAIN_30B", this@MainActivity)
                                WebViewConfigurator.injectPrompt(mainWv, auditPrompt)
                                delay(500)
                                statusText = "Collected ${deliverables.size} files -> MAIN_30B Audit"
                            }
                        }) { Text("2. Collect -> MAIN") }
                    }

                    Spacer(Modifier.height(6.dp))

                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        factory = { ctx -> FrameLayout(ctx) },
                        update = { container ->
                            MuseWebViewPool.detachFromParent(selectedProfile)
                            val wv = MuseWebViewPool.getOrCreate(selectedProfile, this@MainActivity)
                            container.removeAllViews()
                            container.addView(wv)
                        }
                    )
                }
            }
        }
    }
}
