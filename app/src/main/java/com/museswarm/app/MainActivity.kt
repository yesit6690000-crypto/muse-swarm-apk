package com.museswarm.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        SwarmState.loadSavedLogins(applicationContext)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                MuseSwarmRoot()
            }
        }
    }
}

@Composable
fun MuseSwarmRoot() {
    var selectedTab by remember { mutableIntStateOf(0) }
    var inspectProfileId by remember { mutableStateOf<String?>(null) }

    if (inspectProfileId != null) {
        ProfileBrowserScreen(
            profileId = inspectProfileId!!,
            onClose = { inspectProfileId = null }
        )
        return
    }

    Scaffold(
        containerColor = Color(0xFF070B14),
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF0F172A)) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.GridView, contentDescription = null) },
                    label = { Text("Swarm 1+30") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Terminal, contentDescription = null) },
                    label = { Text("Live Pipeline") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Cloud, contentDescription = null) },
                    label = { Text("Outputs & Hybrid") }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> SwarmGridTab(onOpenProfile = { inspectProfileId = it })
                1 -> LivePipelineTab()
                2 -> GitHubAndHybridTab()
            }
        }
    }
}

@Composable
fun SwarmGridTab(onOpenProfile: (String) -> Unit) {
    val context = LocalContext.current
    val profiles by SwarmState.profiles.collectAsState()
    val isRunning by SwarmState.isRunning.collectAsState()
    val activeBanner by SwarmState.activeBanner.collectAsState()
    val attachments by SwarmState.attachments.collectAsState()
    val links by SwarmState.deliverableLinks.collectAsState()

    var commandText by remember { mutableStateOf("") }
    val readyWorkers = profiles.filter { it.id != "MAIN_30B" && it.isLoggedIn }
    val readyWorkersCount = readyWorkers.size
    val doneWorkersCount = readyWorkers.count { it.status == AgentStatus.DONE || it.status == AgentStatus.COLLECTED }
    val readyAll = profiles.filter { it.isLoggedIn }
    val anyStarted = readyAll.any { it.progress > 0 }
    val overallPct = if (anyStarted && readyAll.isNotEmpty()) {
        val avg = readyAll.sumOf { it.progress } / readyAll.size
        if (readyAll.all { it.progress == 100 }) 100 else avg.coerceIn(1, 99)
    } else 0

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        uris.forEach { uri ->
            SwarmState.addAttachment(
                AttachedItem(uri, queryFileName(context, uri), context.contentResolver.getType(uri) ?: "application/octet-stream")
            )
        }
    }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        uris.forEach { uri ->
            SwarmState.addAttachment(
                AttachedItem(uri, queryFileName(context, uri), context.contentResolver.getType(uri) ?: "image/jpeg")
            )
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                commandText = if (commandText.isBlank()) spoken else "$commandText $spoken"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // Cyber-Command Hero Card
        Surface(
            color = Color(0xFF111827),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, Color(0xFF1E293B)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "MuseSwarm v12 · SharedPool + FileBridge",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Ready: $readyWorkersCount/30  ·  Done: $doneWorkersCount/$readyWorkersCount  ·  Files: ${links.size}",
                            color = if (readyWorkersCount > 0) Color(0xFF34D399) else Color(0xFFFBBF24),
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (overallPct > 0) {
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            color = if (overallPct == 100) Color(0xFF065F46) else Color(0xFF1E40AF),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = if (overallPct == 100) "100% ✓" else "$overallPct%",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                softWrap = false,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                if (overallPct > 0) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { overallPct / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = if (overallPct == 100) Color(0xFF34D399) else Color(0xFF38BDF8),
                        trackColor = Color(0xFF1E293B)
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Muse-Style Multimodal Composer Card
        Surface(
            color = Color(0xFF111827),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, Color(0xFF334155)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                OutlinedTextField(
                    value = commandText,
                    onValueChange = { commandText = it },
                    placeholder = { Text("Give goal to Principal Architect (30B) + 30 Senior SWEs...", fontSize = 13.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF38BDF8),
                        unfocusedBorderColor = Color(0xFF1E293B)
                    ),
                    trailingIcon = {
                        Row {
                            IconButton(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                                Icon(Icons.Default.AttachFile, contentDescription = "Attach File", tint = Color(0xFF93C5FD))
                            }
                            IconButton(onClick = { imagePicker.launch("image/*") }) {
                                Icon(Icons.Default.Image, contentDescription = "Attach Image", tint = Color(0xFF34D399))
                            }
                            IconButton(onClick = {
                                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak your Muse Swarm task...")
                                }
                                try { voiceLauncher.launch(intent) } catch (_: Exception) {}
                            }) {
                                Icon(Icons.Default.Mic, contentDescription = "Voice", tint = Color(0xFFFBBF24))
                            }
                        }
                    }
                )

                if (attachments.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        attachments.forEach { item ->
                            InputChip(
                                selected = true,
                                onClick = { SwarmState.removeAttachment(item.uri) },
                                label = { Text(item.displayName, maxLines = 1, fontSize = 11.sp) },
                                trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Remove", modifier = Modifier.size(14.dp)) }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                val freshMode by SwarmState.freshThreadMode.collectAsState()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = freshMode,
                        onClick = { SwarmState.setFreshThreadMode(!freshMode) },
                        label = { Text(if (freshMode) "Fresh Thread: ON" else "Fresh Thread: OFF", fontSize = 11.sp) }
                    )
                    Text("Principal 30B -> 30 Senior SWEs", color = Color(0xFF64748B), fontSize = 10.sp)
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            val readyIds = SwarmState.getReadyWorkerIds()
                            startServiceAction(context, null, commandText.ifBlank { "Run your task" }, readyIds)
                        },
                        enabled = !isRunning && readyWorkersCount > 0,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.RocketLaunch, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Split & Fire ($readyWorkersCount)", fontSize = 12.sp)
                    }

                    Button(
                        onClick = {
                            val readyIds = SwarmState.getReadyWorkerIds()
                            startServiceAction(
                                context,
                                SwarmForegroundService.ACTION_COLLECT_TO_MAIN,
                                commandText.ifBlank { "Synthesize all outputs" },
                                readyIds
                            )
                        },
                        enabled = !isRunning && readyWorkersCount > 0,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0D9488)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Collect -> MAIN", fontSize = 12.sp)
                    }
                }

                if (isRunning) {
                    Spacer(Modifier.height(6.dp))
                    Button(
                        onClick = {
                            context.startService(
                                Intent(context, SwarmForegroundService::class.java).apply {
                                    action = SwarmForegroundService.ACTION_STOP
                                }
                            )
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Stop Swarm")
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(activeBanner, color = Color(0xFF94A3B8), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(8.dp))

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(profiles, key = { it.id }) { item ->
                val isComplete = item.status == AgentStatus.DONE || item.status == AgentStatus.COLLECTED || item.progress == 100
                val bg = when {
                    isComplete -> Color(0xFF052E16)
                    item.status == AgentStatus.RUNNING_IN_CLOUD -> Color(0xFF064E3B)
                    item.status == AgentStatus.PLANNING || item.status == AgentStatus.DISPATCHING || item.status == AgentStatus.LOADING -> Color(0xFF0F294A)
                    item.status == AgentStatus.NEEDS_LOGIN || item.status == AgentStatus.ERROR -> Color(0xFF450A0A)
                    item.isLoggedIn -> Color(0xFF0F172A)
                    else -> Color(0xFF111827)
                }
                val borderCol = when {
                    isComplete -> Color(0xFF10B981)
                    item.progress > 0 -> Color(0xFF38BDF8)
                    item.isLoggedIn -> Color(0xFF334155)
                    else -> Color(0xFF1F2937)
                }

                Surface(
                    color = bg,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, borderCol),
                    modifier = Modifier.clickable { onOpenProfile(item.id) }
                ) {
                    Column(modifier = Modifier.padding(9.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(item.id, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            when {
                                isComplete -> Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = "Done",
                                    tint = Color(0xFF34D399),
                                    modifier = Modifier.size(15.dp)
                                )
                                item.progress > 0 -> Text(
                                    "${item.progress}%",
                                    color = Color(0xFF38BDF8),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                item.isLoggedIn -> Box(
                                    modifier = Modifier.size(8.dp).background(Color(0xFF34D399), CircleShape)
                                )
                                else -> Text("LOGIN", color = Color(0xFFFBBF24), fontSize = 9.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Text(item.role, color = Color(0xFF94A3B8), fontSize = 9.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)

                        if (item.progress > 0) {
                            Spacer(Modifier.height(4.dp))
                            LinearProgressIndicator(
                                progress = { item.progress / 100f },
                                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                                color = if (isComplete) Color(0xFF34D399) else Color(0xFF38BDF8),
                                trackColor = Color(0xFF0F172A)
                            )
                        } else {
                            Spacer(Modifier.height(4.dp))
                        }

                        val noticeText = item.shortNotice.ifBlank {
                            if (item.isLoggedIn) "Ready" else "Tap to sign in"
                        }
                        Text(
                            text = noticeText,
                            color = if (isComplete) Color(0xFF6EE7B7) else if (item.isLoggedIn) Color(0xFFE2E8F0) else Color(0xFFFBBF24),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun LivePipelineTab() {
    val logs by SwarmState.logs.collectAsState()
    val profiles by SwarmState.profiles.collectAsState()
    val snapshots = profiles.filter { it.lastOutput.isNotBlank() }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        val ctx = LocalContext.current
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Live Pipeline & Outputs", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            if (snapshots.isNotEmpty()) {
                FilledTonalButton(
                    onClick = {
                        val report = SwarmState.buildMasterMarkdownReport()
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "MuseSwarm Master Report")
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        ctx.startActivity(Intent.createChooser(sendIntent, "Export Master Report (.md)"))
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.Share, contentDescription = "Export", modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Export .md", fontSize = 11.sp)
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            if (snapshots.isNotEmpty()) {
                item {
                    Text("Collected Agent Outputs (${snapshots.size})", color = Color(0xFF34D399), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                items(snapshots) { agent ->
                    Surface(
                        color = Color(0xFF052E16),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(0xFF065F46)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text("${agent.id} (${agent.progress}% · ${agent.status.name})", color = Color(0xFF34D399), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            if (agent.assignedTask.isNotBlank()) {
                                Text("Task: ${agent.assignedTask}", color = Color(0xFF93C5FD), fontSize = 11.sp)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(agent.lastOutput.take(500), color = Color.White, fontSize = 12.sp)
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }

            item {
                Text("Execution Trace (${logs.size})", color = Color(0xFF93C5FD), fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
            items(logs) { log ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (log.isError) Color(0xFF450A0A) else Color(0xFF111827), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        "${log.time}  |  ${log.agentId}  |  ${log.stage}",
                        color = if (log.isError) Color(0xFFFCA5A5) else Color(0xFF38BDF8),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(log.message, color = Color.White, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
fun GitHubAndHybridTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val relayUrl by SwarmState.hybridRelayUrl.collectAsState()
    val links by SwarmState.deliverableLinks.collectAsState()
    var repoInput by remember { mutableStateOf("yesit6690000-crypto/muse-swarm") }
    var githubToken by remember { mutableStateOf("") }
    var relayInput by remember { mutableStateOf(relayUrl) }
    var outputFiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var fetchStatus by remember { mutableStateOf("Tap any extracted file link below or refresh GitHub outputs/.") }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Deliverables & Hybrid Cloud", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))

        if (links.isNotEmpty()) {
            Text("Direct Extracted Files (${links.size})", color = Color(0xFF34D399), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            LazyColumn(
                modifier = Modifier.heightIn(max = 180.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(links) { item ->
                    Surface(
                        color = Color(0xFF052E16),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(0xFF10B981)),
                        modifier = Modifier.fillMaxWidth().clickable {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.url)))
                            } catch (_: Exception) {}
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, tint = Color(0xFF34D399), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${item.agentId} · ${item.time}", color = Color(0xFF6EE7B7), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Text(item.url, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        OutlinedTextField(
            value = repoInput,
            onValueChange = { repoInput = it },
            label = { Text("Shared GitHub Repo (owner/repo)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = githubToken,
            onValueChange = { githubToken = it },
            label = { Text("GitHub Token (optional if public)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))

        Button(
            onClick = {
                scope.launch {
                    fetchStatus = "Fetching outputs/ from GitHub..."
                    val res = fetchGitHubOutputs(repoInput.trim(), githubToken.trim())
                    outputFiles = res.first
                    fetchStatus = res.second
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Refresh GitHub outputs/")
        }

        Spacer(Modifier.height(6.dp))
        Text(fetchStatus, color = Color(0xFF94A3B8), fontSize = 12.sp)

        Spacer(Modifier.height(8.dp))
        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(outputFiles) { fname ->
                Text(
                    "• $fname",
                    color = Color(0xFF34D399),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF111827), RoundedCornerShape(6.dp))
                        .padding(10.dp)
                )
            }
        }

        HorizontalDivider(color = Color(0xFF1E293B))
        Spacer(Modifier.height(8.dp))
        Text("Hybrid Upgrade (Optional Cloud Relay)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        OutlinedTextField(
            value = relayInput,
            onValueChange = {
                relayInput = it
                SwarmState.setHybridRelayUrl(it)
            },
            label = { Text("Cloud Relay POST URL (leave blank for on-device)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
    }
}

private fun queryFileName(context: android.content.Context, uri: Uri): String {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
    }
    return uri.lastPathSegment ?: "attachment"
}

private suspend fun fetchGitHubOutputs(repo: String, token: String): Pair<List<String>, String> =
    withContext(Dispatchers.IO) {
        try {
            val url = URL("https://api.github.com/repos/$repo/contents/outputs")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Accept", "application/vnd.github+json")
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
                connectTimeout = 10000
                readTimeout = 10000
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext emptyList<String>() to "GitHub returned HTTP $code."
            }
            val raw = conn.inputStream.bufferedReader().readText()
            val arr = JSONArray(raw)
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add("${obj.getString("name")} (${obj.getInt("size")} bytes)")
                }
            }
            list to "Loaded ${list.size} files from $repo/outputs"
        } catch (e: Exception) {
            emptyList<String>() to "Error: ${e.message}"
        }
    }

private fun startServiceAction(
    context: android.content.Context,
    action: String?,
    prompt: String,
    ids: ArrayList<String>
) {
    val intent = Intent(context, SwarmForegroundService::class.java).apply {
        if (action != null) this.action = action
        putExtra(SwarmForegroundService.EXTRA_PROMPT, prompt)
        putStringArrayListExtra(SwarmForegroundService.EXTRA_IDS, ids)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
    } else {
        context.startService(intent)
    }
}

@Composable
fun ProfileBrowserScreen(profileId: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val existingWarm = remember(profileId) { MuseWebViewPool.getExisting(profileId) }
    var urlInput by remember { mutableStateOf(existingWarm?.url?.takeIf { it.isNotBlank() } ?: "https://muse.ai") }
    var isLoading by remember { mutableStateOf(existingWarm?.url.isNullOrBlank()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(existingWarm) }

    DisposableEffect(profileId) {
        onDispose {
            webViewRef?.let { MuseWebViewPool.detachFromParent(it) }
        }
    }
    var fileUploadCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val webFileChooser = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        fileUploadCallback?.onReceiveValue(uris.toTypedArray())
        fileUploadCallback = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070B14))
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0F172A))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = {
                if (webViewRef?.canGoBack() == true) webViewRef?.goBack() else onClose()
            }) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("Profile: $profileId", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(urlInput, color = Color(0xFF94A3B8), fontSize = 11.sp, maxLines = 1)
            }
            IconButton(onClick = {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(urlInput)))
                } catch (_: Exception) {}
            }) {
                Icon(Icons.Default.OpenInBrowser, contentDescription = "Open External", tint = Color.White)
            }
            IconButton(onClick = { webViewRef?.reload() }) {
                Icon(Icons.Default.Refresh, contentDescription = "Reload", tint = Color.White)
            }
            Button(
                onClick = {
                    webViewRef?.evaluateJavascript(
                        "(function(){ return !!document.querySelector('textarea, [contenteditable=\"true\"]'); })();"
                    ) { hasComposer ->
                        val loggedIn = hasComposer?.contains("true") == true
                        SwarmState.markLoggedIn(context, profileId, loggedIn)
                        CookieManager.getInstance().flush()
                        onClose()
                    }
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text("Done", fontSize = 12.sp)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0F172A))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "muse.ai" to "https://muse.ai",
                "muse.ai/login" to "https://muse.ai/login",
                "platform.muse.ai" to "https://platform.muse.ai/login"
            ).forEach { (label, target) ->
                AssistChip(
                    onClick = {
                        urlInput = target
                        webViewRef?.loadUrl(target)
                    },
                    label = { Text(label, fontSize = 11.sp) }
                )
            }
            AssistChip(
                onClick = {
                    val isDesk = webViewRef?.settings?.userAgentString == WebViewConfigurator.CHROME_DESKTOP_UA
                    webViewRef?.settings?.userAgentString = if (isDesk) WebViewConfigurator.CHROME_MOBILE_UA else WebViewConfigurator.CHROME_DESKTOP_UA
                    webViewRef?.reload()
                },
                label = { Text("Desktop UA", fontSize = 11.sp) }
            )
        }

        if (isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Color(0xFF38BDF8))
        }
        if (errorMsg != null) {
            Text(
                "Load issue: $errorMsg",
                color = Color(0xFFFCA5A5),
                fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().background(Color(0xFF450A0A)).padding(8.dp)
            )
        }

        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    MuseWebViewPool.getOrCreate(ctx.applicationContext, profileId).apply {
                        MuseWebViewPool.detachFromParent(this)
                        webChromeClient = object : WebChromeClient() {
                            override fun onShowFileChooser(
                                webView: WebView?,
                                filePathCallback: ValueCallback<Array<Uri>>?,
                                fileChooserParams: FileChooserParams?
                            ): Boolean {
                                fileUploadCallback?.onReceiveValue(null)
                                fileUploadCallback = filePathCallback
                                val acceptTypes = fileChooserParams?.acceptTypes?.filter { it.isNotBlank() }?.toTypedArray()
                                webFileChooser.launch(if (acceptTypes.isNullOrEmpty()) arrayOf("*/*") else acceptTypes)
                                return true
                            }

                            override fun onPermissionRequest(request: PermissionRequest?) {
                                request?.grant(request.resources)
                            }

                            override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                                val msg = cm?.message() ?: ""
                                val isNoise = msg.contains("Content Security Policy", true) ||
                                    msg.contains("Permissions policy", true) ||
                                    msg.contains("accelerometer", true) ||
                                    msg.contains("Minified React error", true) ||
                                    msg.contains("pagead", true) ||
                                    msg.contains("adsctp", true) ||
                                    msg.contains("doubleclick", true) ||
                                    msg.contains("useLandingImages", true) ||
                                    msg.contains("useLandingVideo", true) ||
                                    msg.contains("landing artwork", true) ||
                                    msg.contains("landing video", true)
                                if (cm?.messageLevel() == ConsoleMessage.MessageLevel.ERROR && !isNoise) {
                                    SwarmState.addLog(profileId, "WEB_JS", msg, isError = true)
                                }
                                return true
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                isLoading = true
                                errorMsg = null
                                if (url != null) urlInput = url
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                isLoading = false
                                if (url != null) urlInput = url
                                CookieManager.getInstance().flush()
                                view?.evaluateJavascript(
                                    "(function(){ return !!document.querySelector('textarea, [contenteditable=\"true\"]'); })();"
                                ) { hasComposer ->
                                    if (hasComposer?.contains("true") == true) {
                                        SwarmState.markLoggedIn(context, profileId, true)
                                    }
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                if (request?.isForMainFrame == true) {
                                    isLoading = false
                                    errorMsg = error?.description?.toString()
                                }
                            }
                        }
                        webViewRef = this
                        if (this.url.isNullOrBlank()) {
                            loadUrl(urlInput)
                        } else {
                            isLoading = false
                            urlInput = this.url!!
                        }
                    }
                }
            )

            if (isLoading) {
                Surface(
                    color = Color(0xCC070B14),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color(0xFF38BDF8))
                        Spacer(Modifier.width(10.dp))
                        Text("Hydrating $profileId session...", color = Color.White, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}
