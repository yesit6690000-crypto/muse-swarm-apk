package com.museswarm.app

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                MuseSwarmScreen()
            }
        }
    }
}

@Composable
fun MuseSwarmScreen() {
    val context = LocalContext.current
    val profiles by SwarmState.profiles.collectAsState()
    val isRunning by SwarmState.isRunning.collectAsState()
    val activeLog by SwarmState.activeLog.collectAsState()

    var commandText by remember { mutableStateOf("Run your task") }
    var inspectProfileId by remember { mutableStateOf<String?>(null) }

    val multiProfileSupported = remember {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    }

    if (inspectProfileId != null) {
        ProfileLoginWebView(
            profileId = inspectProfileId!!,
            onClose = { inspectProfileId = null }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F172A))
            .padding(16.dp)
    ) {
        Text(
            text = "MuseSwarm 1+30 (60B Hub)",
            color = Color.White,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = if (multiProfileSupported) "ProfileStore Multi-Isolation: READY" else "Update Android System WebView!",
            color = if (multiProfileSupported) Color(0xFF34D399) else Color(0xFFF87171),
            fontSize = 12.sp
        )

        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = commandText,
            onValueChange = { commandText = it },
            label = { Text("Swarm Command") },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 3
        )

        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    val workerIds = ArrayList((1..27).map { "W%02d".format(it) })
                    startSwarm(context, commandText, workerIds)
                },
                enabled = !isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text("Fire W01-W27")
            }

            Button(
                onClick = {
                    val reducerIds = ArrayList((28..30).map { "W%02d".format(it) })
                    startSwarm(context, "Compress your 9 outputs into digest", reducerIds)
                },
                enabled = !isRunning,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0D9488)),
                modifier = Modifier.weight(1f)
            ) {
                Text("Run Reducers")
            }
        }

        if (isRunning) {
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val i = Intent(context, SwarmForegroundService::class.java).apply {
                        action = SwarmForegroundService.ACTION_STOP
                    }
                    context.startService(i)
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Stop Swarm")
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(text = activeLog, color = Color(0xFF94A3B8), fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(profiles, key = { it.id }) { item ->
                val bg = when (item.status) {
                    AgentStatus.RUNNING_IN_CLOUD -> Color(0xFF065F46)
                    AgentStatus.LOADING, AgentStatus.DISPATCHING -> Color(0xFF1D4ED8)
                    AgentStatus.NEEDS_LOGIN, AgentStatus.ERROR -> Color(0xFF991B1B)
                    AgentStatus.QUEUED -> Color(0xFF334155)
                    AgentStatus.IDLE -> Color(0xFF1E293B)
                }
                Column(
                    modifier = Modifier
                        .background(bg, RoundedCornerShape(10.dp))
                        .clickable { inspectProfileId = item.id }
                        .padding(10.dp)
                ) {
                    Text(item.id, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(item.role, color = Color(0xFFCBD5E1), fontSize = 10.sp)
                    Text(item.status.name, color = Color(0xFF93C5FD), fontSize = 10.sp)
                }
            }
        }
    }
}

private fun startSwarm(context: android.content.Context, prompt: String, ids: ArrayList<String>) {
    val intent = Intent(context, SwarmForegroundService::class.java).apply {
        putExtra(SwarmForegroundService.EXTRA_PROMPT, prompt)
        putStringArrayListExtra(SwarmForegroundService.EXTRA_IDS, ids)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
    } else {
        context.startService(intent)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ProfileLoginWebView(profileId: String, onClose: () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().background(Color(0xFF0F172A))) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Profile: $profileId (Log in once)", color = Color.White, fontWeight = FontWeight.Bold)
            Button(onClick = onClose) { Text("Done") }
        }
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                        ProfileStore.getInstance().getOrCreateProfile(profileId)
                        WebViewCompat.setProfile(this, profileId)
                    }
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = WebViewClient()
                    loadUrl("https://muse.ai")
                }
            }
        )
    }
}
