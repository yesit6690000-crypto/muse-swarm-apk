package com.museswarm.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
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

class MainActivity : ComponentActivity() {

    private var pendingPickerCallback: ValueCallback<Array<Uri>>? = null
    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            pendingPickerCallback?.onReceiveValue(uris.toTypedArray())
            pendingPickerCallback = null
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileBridge.init(applicationContext)
        LocalIntercomServer.start(applicationContext)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val svcIntent = Intent(this, SwarmForegroundService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
        } catch (e: Exception) {
            FileBridge.log("Service start fallback: ${e.message}")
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
                val phase by SwarmOrchestrator.phase.collectAsState()

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0B1120))
                        .padding(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "MuseSwarm v17 • $phase",
                            color = Color(0xFF38BDF8),
                            style = MaterialTheme.typography.labelLarge
                        )
                        TextButton(onClick = {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:8765")))
                        }) {
                            Text("Web UI :8765", color = Color(0xFF34D399))
                        }
                    }

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(profiles) { id ->
                            FilterChip(
                                selected = id == selectedProfile,
                                onClick = { selectedProfile = id },
                                label = { Text(id) }
                            )
                        }
                    }

                    Spacer(Modifier.height(6.dp))

                    OutlinedTextField(
                        value = userGoal,
                        onValueChange = { userGoal = it },
                        placeholder = { Text("Enter master goal for MAIN_30B...") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Spacer(Modifier.height(6.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(onClick = {
                            val active = (1..5).map { "W%02d".format(it) }
                            SwarmOrchestrator.startSwarm(this@MainActivity, userGoal, active)
                        }) { Text("1. Auto Swarm") }

                        Button(onClick = {
                            SwarmOrchestrator.collectAndAudit(this@MainActivity, userGoal)
                        }) { Text("2. Audit -> MAIN") }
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
