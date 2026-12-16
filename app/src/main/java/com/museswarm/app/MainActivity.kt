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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewFeature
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
        containerColor = Color(0xFF0F172A),
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF1E293B)) {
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

    var commandText by remember { mutableStateOf("Run your task") }
    val multiProfileSupported = remember {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        uris.forEach { uri ->
            val name = queryFileName(context, uri)
            val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
            SwarmState.addAttachment(AttachedItem(uri, name, mime))
        }
    }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        uris.forEach { uri ->
            val name = queryFileName(context, uri)
            val mime = context.contentResolver.getType(uri) ?: "image/jpeg"
            SwarmState.addAttachment(AttachedItem(uri, name, mime))
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                commandText = if (commandText == "Run your task" || commandText.isBlank()) {
                    spoken
                } else {
                    "$commandText $spoken"
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Text("MuseSwarm v3 · 1+30 (60B)", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
        Text(
            text = if (multiProfileSupported) "ProfileStore + Multimodal: READY" else "Update Android System WebView!",
            color = if (multiProfileSupported) Color(0xFF34D399) else Color(0xFFF87171),
            fontSize = 12.sp
        )

        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = commandText,
            onValueChange = { commandText = it },
            label = { Text("Muse Multimodal Command") },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 3,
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
                        try {
                            voiceLauncher.launch(intent)
                        } catch (_: Exception) {
                            SwarmState.banner("Voice input unavailable on this device.")
                        }
                    }) {
                        Icon(Icons.Default.Mic, contentDescription = "Voice Command", tint = Color(0xFFFBBF24))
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

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    val workerIds = ArrayList((1..27).map { "W%02d".format(it) })
                    startSwarm(context, commandText, workerIds)
                },
                enabled = !isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text("Fire W01-W27", fontSize = 13.sp)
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
                Text("Run Reducers", fontSize = 13.sp)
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
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Stop Swarm")
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(activeBanner, color = Color(0xFF94A3B8), fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))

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
                        .clickable { onOpenProfile(item.id) }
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

@Composable
fun LivePipelineTab() {
    val logs by SwarmState.logs.collectAsState()
    val profiles by SwarmState.profiles.collectAsState()

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Live Pipeline Telemetry", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Real-time trace + WebView JS console diagnostics", color = Color(0xFF94A3B8), fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))

        if (logs.isEmpty()) {
            Text(
                "No pipeline runs yet. Tap any tile to open Muse, log in, or tap Fire W01-W27.",
                color = Color(0xFF64748B),
                fontSize = 13.sp
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                items(logs) { log ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                if (log.isError) Color(0xFF450A0A) else Color(0xFF1E293B),
                                RoundedCornerShape(8.dp)
                            )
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

        val activePreviews = profiles.filter { it.lastOutput.isNotBlank() }
        if (activePreviews.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("Latest Agent Snapshots (${activePreviews.size})", color = Color(0xFF34D399), fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun GitHubAndHybridTab() {
    val scope = rememberCoroutineScope()
    val relayUrl by SwarmState.hybridRelayUrl.collectAsState()
    var repoInput by remember { mutableStateOf("yesit6690000-crypto/muse-swarm") }
    var githubToken by remember { mutableStateOf("") }
    var relayInput by remember { mutableStateOf(relayUrl) }
    var outputFiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var fetchStatus by remember { mutableStateOf("Enter your shared GitHub repo to inspect outputs/ directly.") }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Outputs & Hybrid Cloud", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))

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

        Spacer(Modifier.height(10.dp))
        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(outputFiles) { fname ->
                Text(
                    "• $fname",
                    color = Color(0xFF34D399),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1E293B), RoundedCornerShape(6.dp))
                        .padding(10.dp)
                )
            }
        }

        HorizontalDivider(color = Color(0xFF334155))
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

@Composable
fun ProfileBrowserScreen(profileId: String, onClose: () -> Unit) {
    val context = LocalContext.current
    var urlInput by remember { mutableStateOf("https://muse.ai") }
    var isLoading by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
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
            .background(Color(0xFF0F172A))
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF1E293B))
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
                    CookieManager.getInstance().flush()
                    onClose()
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text("Done", fontSize = 12.sp)
            }
        }

        // Quick URL Switcher Chips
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
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (errorMsg != null) {
            Text(
                "Load issue: $errorMsg",
                color = Color(0xFFFCA5A5),
                fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().background(Color(0xFF450A0A)).padding(8.dp)
            )
        }

        AndroidView(
            modifier = Modifier.fillMaxSize().weight(1f),
            factory = { ctx ->
                WebView(ctx).apply {
                    WebViewConfigurator.configureForMuse(this, profileId)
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
                                msg.contains("pagead", true) ||
                                msg.contains("adsctp", true) ||
                                msg.contains("doubleclick", true)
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
                    loadUrl(urlInput)
                }
            }
        )
    }
}
