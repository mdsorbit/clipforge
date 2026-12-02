package io.github.rustys90.clipforge

import android.net.Uri
import android.content.ContentValues
import android.provider.MediaStore
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.rustys90.clipforge.ingest.YoutubeIngest
import io.github.rustys90.clipforge.pipeline.Pipeline
import io.github.rustys90.clipforge.stt.ModelManager
import io.github.rustys90.clipforge.ui.editor.EditorScreen
import io.github.rustys90.clipforge.ui.editor.EditorViewModel
import io.github.rustys90.clipforge.ui.theme.EyebrowStyle
import io.github.rustys90.clipforge.ui.theme.ForgeAccents
import io.github.rustys90.clipforge.ui.theme.ClipForgeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** Entry point: home screen → editor screen with full pipeline wired. */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ClipForgeTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AppNavigation()
                }
            }
        }
    }
}

private sealed interface Screen {
    data object Home : Screen
    data object VoiceStudio : Screen
    data class Editor(
        val videoPath: String,
        val videoLabel: String,
        val targetSeconds: Int,
        val speechModel: ModelManager.SpeechModel
    ) : Screen
}

@Composable
private fun AppNavigation() {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val scope = rememberCoroutineScope()
    var isDownloading by remember { mutableStateOf(false) }
    var downloadError by remember { mutableStateOf<String?>(null) }

    when (val s = screen) {
        is Screen.Home -> {
            HomeScreen(
                isLoading = isDownloading,
                error = downloadError,
                onOpenVoiceStudio = { screen = Screen.VoiceStudio },
                onVideoReady = { source, targetSeconds, speechModel ->
                    // HomeScreen already downloaded/copied the video and passes a LocalFile
                    val path = (source as? VideoSource.LocalFile)?.path
                    if (path != null) {
                        val label = File(path).name
                        screen = Screen.Editor(path, label, targetSeconds, speechModel)
                    } else {
                        downloadError = "Unexpected video source"
                    }
                }
            )
        }
        is Screen.Editor -> {
            val viewModel: EditorViewModel = viewModel()
            val context = androidx.compose.ui.platform.LocalContext.current

            // Attach the real pipeline once
            LaunchedEffect(Unit) {
                val pipeline = Pipeline(context, s.speechModel)
                val videoEngine = pipeline.getVideoEngine()
                viewModel.attachPipeline(
                    transcriber = pipeline.createTranscriber(),
                    clipPicker = pipeline.createClipPicker(),
                    exporter = pipeline.createClipExporter(),
                    videoEngine = videoEngine
                )
                // Optional Gemini key for AI virality ranking (user's own key, stays on device)
                viewModel.geminiApiKey = io.github.rustys90.clipforge.data.SettingsStore.getGeminiKey(context)

                // Get video info for duration
                val info = withContext(Dispatchers.IO) {
                    videoEngine.getVideoInfo(s.videoPath)
                }
                // FFprobe may return zero for some phone-recorded/container videos.
                // Fall back to Android's MediaMetadataRetriever before starting analysis.
                val durationMs = info?.durationMs?.takeIf { it > 0L } ?: withContext(Dispatchers.IO) {
                    val retriever = android.media.MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(s.videoPath)
                        retriever.extractMetadata(
                            android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                        )?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    } catch (e: Exception) {
                        Log.w("MDSMomentAI", "Could not read video duration", e)
                        0L
                    } finally {
                        try { retriever.release() } catch (_: Exception) { }
                    }
                }

                // Generate waveform in background
                scope.launch(Dispatchers.IO) {
                    val peaks = videoEngine.generateWaveform(s.videoPath, 500)
                    withContext(Dispatchers.Main) {
                        viewModel.setWaveformPeaks(peaks)
                    }
                }

                viewModel.loadVideo(
                    label = s.videoLabel,
                    path = s.videoPath,
                    durationMs = durationMs,
                    targetSeconds = s.targetSeconds
                )
            }

            EditorScreen(
                viewModel = viewModel,
                onBack = { screen = Screen.Home },
                onExportComplete = { outputPath ->
                    try {
                        withContext(Dispatchers.IO) {
                            saveVideoToGallery(context, File(outputPath))
                        }
                        android.widget.Toast.makeText(
                            context,
                            "Saved to Gallery: Movies/MDS Moment AI",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        true
                    } catch (e: Exception) {
                        Log.e("MainActivity", "Failed to save export to Gallery", e)
                        android.widget.Toast.makeText(
                            context,
                            "Gallery save failed: ${e.message}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        false
                    }
                }
            )
        }
        is Screen.VoiceStudio -> {
            io.github.rustys90.clipforge.voice.VoiceStudioScreen(
                onBack = { screen = Screen.Home },
            )
        }
    }
}

private val YOUTUBE_RE = Regex(
    """(?i)(?:youtube\.com/watch\?.*v=|youtu\.be/|youtube\.com/shorts/|youtube\.com/embed/)([a-zA-Z0-9_-]{11})"""
)

@Composable
fun HomeScreen(
    isLoading: Boolean,
    error: String?,
    onOpenVoiceStudio: () -> Unit,
    onVideoReady: (source: VideoSource, targetSeconds: Int, speechModel: ModelManager.SpeechModel) -> Unit
) {
    var url by remember { mutableStateOf("") }
    var urlError by remember { mutableStateOf<String?>(null) }
    var model by remember { mutableStateOf(SpeechModel.BASE) }
    var clipLength by remember { mutableStateOf(ClipLength.S30) }
    var ytDownloading by remember { mutableStateOf(false) }
    var dlProgress by remember { mutableFloatStateOf(0f) }
    var dlEta by remember { mutableStateOf<String?>(null) }
    var dlStage by remember { mutableStateOf("Downloading video…") }
    val dlEtaEstimator = remember { io.github.rustys90.clipforge.ui.EtaEstimator() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    val pickVideo = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            scope.launch {
                try {
                    val path = copyUriToCache(context, it)
                    onVideoReady(VideoSource.LocalFile(path), clipLength.seconds, model.toEngineModel())
                } catch (e: Exception) {
                    Log.e("MainActivity", "Failed to copy video", e)
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // ---- brand header ------------------------------------------------
        Text(
            "AI VIDEO CLIPPER",
            style = EyebrowStyle,
            color = ForgeAccents.lightBlue
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            // three accent dots: blue / green / red
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(ForgeAccents.lightBlue, ForgeAccents.lightGreen, ForgeAccents.lightRed)
                    .forEach { c ->
                        androidx.compose.foundation.Canvas(modifier = Modifier.size(14.dp)) {
                            drawCircle(color = c)
                        }
                    }
            }
            Spacer(Modifier.width(10.dp))
            Text("MDS Moment AI", style = MaterialTheme.typography.displayMedium)
        }
        Text(
            "Long video se 3 smart Shorts banao — YouTube link ya phone gallery se.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // ---- Voice AI studio entry -------------------------------------
        Card(
            onClick = onOpenVoiceStudio,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "🎙️ Voice AI Studio",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "Text-to-speech, voice cloning, voice changer, sound effects & dubbing — powered by ElevenLabs.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text("→", style = MaterialTheme.typography.headlineSmall)
            }
        }

        OutlinedTextField(
            value = url,
            onValueChange = { url = it; urlError = null },
            label = { Text("YouTube video link paste karo") },
            placeholder = { Text("https://www.youtube.com/watch?v=…") },
            isError = urlError != null,
            supportingText = urlError?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !isLoading
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                val pasted = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                if (pasted.isNotBlank()) {
                    url = pasted.trim()
                    urlError = null
                } else {
                    urlError = "Clipboard mein YouTube link nahi mila."
                }
            }) { Text("Paste Link") }
        }

        Text(
            "Kaise kaam karega: link/video select → AI moments find → 3 clips export → Gallery mein save",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Button(
            onClick = {
                val id = YOUTUBE_RE.find(url.trim())?.groupValues?.get(1)
                if (url.isBlank()) urlError = "URL cannot be empty."
                else if (id == null) urlError = "Enter a valid YouTube video URL."
                else {
                    ytDownloading = true
                    dlProgress = 0f
                    dlEta = null
                    dlStage = "Downloading video…"
                    dlEtaEstimator.reset()
                    urlError = null
                    scope.launch {
                        try {
                            val path = downloadYouTubeVideo(
                                context,
                                url.trim(),
                                onProgress = { p ->
                                    // Progress arrives on a background thread —
                                    // marshal to main for Compose state.
                                    scope.launch(Dispatchers.Main) {
                                        dlProgress = p.coerceIn(0f, 1f)
                                        dlEta = dlEtaEstimator.update(p)
                                    }
                                },
                                onStage = { stage ->
                                    scope.launch(Dispatchers.Main) {
                                        dlStage = stage
                                        // New engine, new measurement.
                                        dlEtaEstimator.reset()
                                        dlEta = null
                                    }
                                },
                            )
                            onVideoReady(VideoSource.LocalFile(path), clipLength.seconds, model.toEngineModel())
                        } catch (e: Exception) {
                            Log.e("MainActivity", "YouTube download failed", e)
                            urlError = e.message ?: "Download failed."
                        } finally {
                            ytDownloading = false
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isLoading && !ytDownloading
        ) {
            if (isLoading || ytDownloading) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
            } else {
                Text("Generate 3 Clips Automatically")
            }
        }
        // Runway loader: the airplane taxis on real download progress and
        // takes off when the bytes genuinely finish arriving. The stage
        // names the engine currently trying.
        if (ytDownloading) {
            Spacer(Modifier.height(8.dp))
            io.github.rustys90.clipforge.ui.RunwayLoader(
                progress = dlProgress,
                stage = dlStage,
                eta = dlEta,
            )
        }

        OutlinedButton(
            onClick = { pickVideo.launch("video/*") },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isLoading
        ) { Text("Choose Video from Phone") }

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }

        // Crash reports from a previous run — surfaced once so the next
        // crash becomes diagnosable instead of a mystery.
        var crashFiles by remember { mutableStateOf(listOf<File>()) }
        var crashText by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            crashFiles = withContext(Dispatchers.IO) {
                io.github.rustys90.clipforge.CrashReporter.pendingReports(context)
            }
        }
        if (crashFiles.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "The app crashed last time it ran.",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        "A crash report was saved. Viewing it helps get the bug fixed — " +
                            "copy it and send it over.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            scope.launch(Dispatchers.IO) {
                                val text = crashFiles.firstOrNull()
                                    ?.readText()?.take(12000)
                                launch(Dispatchers.Main) { crashText = text }
                            }
                        }) { Text("View report") }
                        TextButton(onClick = {
                            scope.launch(Dispatchers.IO) {
                                io.github.rustys90.clipforge.CrashReporter.clear(context)
                                launch(Dispatchers.Main) { crashFiles = emptyList() }
                            }
                        }) { Text("Dismiss") }
                    }
                }
            }
        }
        crashText?.let { text ->
            androidx.compose.ui.window.Dialog(
                onDismissRequest = { crashText = null }
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxHeight(0.85f)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            "Crash report",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            TextButton(
                                onClick = { crashText = null },
                                modifier = Modifier.weight(1f)
                            ) { Text("Close") }
                            Button(
                                onClick = {
                                    io.github.rustys90.clipforge.CrashReporter.copyToClipboard(
                                        context, text ?: ""
                                    )
                                    android.widget.Toast.makeText(
                                        context,
                                        "Copied — paste it into the chat",
                                        android.widget.Toast.LENGTH_LONG
                                    ).show()
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Copy") }
                        }
                    }
                }
            }
        }

        Divider()

        Text("SPEECH MODEL", style = EyebrowStyle, color = ForgeAccents.lightGreen)
        SpeechModel.values().forEach { m ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                RadioButton(
                    selected = model == m,
                    onClick = { model = m }
                )
                Text("${m.label} — ${m.sizeNote}")
            }
        }

        Text("CLIP LENGTH", style = EyebrowStyle, color = ForgeAccents.lightGreen)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ClipLength.values().forEach { c ->
                FilterChip(
                    selected = clipLength == c,
                    onClick = { clipLength = c },
                    label = { Text(c.label) }
                )
            }
        }

        Divider()

        // YouTube sign-in: one-time WebView login with a throwaway Google
        // account. The app never sees the password — only cookies are saved
        // on the phone, and signed-in downloads dodge far more bot checks.
        var ytSignedIn by remember {
            mutableStateOf(io.github.rustys90.clipforge.ingest.CookieAuth.hasCookies(context))
        }
        var showYtLogin by remember { mutableStateOf(false) }
        Text("YOUTUBE SIGN-IN", style = EyebrowStyle, color = ForgeAccents.lightGreen)
        Text(
            "Optional, but strongly recommended: sign in once and downloads " +
                "use your login, defeating most bot checks. Use a throwaway " +
                "Google account — the app never sees your password, only the " +
                "login cookies saved on this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (ytSignedIn) {
            Text(
                "✓ Signed in — cookies saved on this device.",
                style = MaterialTheme.typography.bodySmall,
                color = ForgeAccents.lightGreen,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ytSignedIn) {
                TextButton(
                    onClick = {
                        io.github.rustys90.clipforge.ingest.CookieAuth.signOut(context)
                        ytSignedIn = false
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = ForgeAccents.lightRed
                    ),
                    enabled = !isLoading && !ytDownloading,
                ) { Text("Sign out") }
                TextButton(
                    onClick = { showYtLogin = true },
                    enabled = !isLoading && !ytDownloading,
                ) { Text("Re-login") }
            } else {
                Button(
                    onClick = { showYtLogin = true },
                    enabled = !isLoading && !ytDownloading,
                ) { Text("Sign in to YouTube") }
            }
        }

        if (showYtLogin) {
            androidx.compose.ui.window.Dialog(
                onDismissRequest = { showYtLogin = false }
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxHeight(0.85f),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            "Sign in to YouTube",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "Log in below, then tap Done. Only cookies are kept.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        androidx.compose.ui.viewinterop.AndroidView(
                            factory = { ctx ->
                                android.webkit.WebView(ctx).apply {
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    // Desktop UA: Google's sign-in page refuses
                                    // embedded WebViews identified by the mobile
                                    // "wv" UA ("disallowed_useragent").
                                    settings.userAgentString =
                                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                                        "AppleWebKit/537.36 (KHTML, like Gecko) " +
                                        "Chrome/131.0.0.0 Safari/537.36"
                                    android.webkit.CookieManager.getInstance()
                                        .setAcceptCookie(true)
                                    // Keep every navigation inside this WebView.
                                    // Without a WebViewClient, taps escape to
                                    // the YouTube app / external browser.
                                    webViewClient =
                                        object : android.webkit.WebViewClient() {
                                            override fun shouldOverrideUrlLoading(
                                                view: android.webkit.WebView?,
                                                request: android.webkit.WebResourceRequest?,
                                            ): Boolean = false // WebView handles it

                                            // Google blocks sign-in from embedded WebViews
                                            // ("This browser or app may not be secure").
                                            // The giveaway is the X-Requested-With header
                                            // carrying our package name — the desktop UA
                                            // alone is not enough. Re-issue auth-domain
                                            // requests through OkHttp with that header
                                            // stripped, syncing cookies both ways.
                                            private val authHttp =
                                                okhttp3.OkHttpClient.Builder()
                                                    .followRedirects(true)
                                                    .followSslRedirects(true)
                                                    .build()
                                            private val authDomains =
                                                setOf(
                                                    "accounts.google.com",
                                                    "accounts.youtube.com",
                                                    "www.youtube.com",
                                                    "m.youtube.com",
                                                    "youtube.com",
                                                )

                                            override fun shouldInterceptRequest(
                                                view: android.webkit.WebView?,
                                                request: android.webkit.WebResourceRequest?,
                                            ): android.webkit.WebResourceResponse? {
                                                try {
                                                    val url = request?.url ?: return null
                                                    val host = url.host ?: return null
                                                    if (authDomains.none {
                                                            host == it || host.endsWith(".$it")
                                                        }
                                                    ) return null
                                                    val cm =
                                                        android.webkit.CookieManager.getInstance()
                                                    val builder =
                                                        okhttp3.Request.Builder().url(url.toString())
                                                    // Copy headers except the WebView giveaway.
                                                    for ((k, v) in request.requestHeaders) {
                                                        if (k.equals(
                                                                "X-Requested-With",
                                                                ignoreCase = true,
                                                            )
                                                        ) continue
                                                        builder.header(k, v)
                                                    }
                                                    // WebView -> OkHttp cookie sync.
                                                    cm.getCookie(url.toString())?.let { ck ->
                                                        if (ck.isNotBlank()) builder.header("Cookie", ck)
                                                    }
                                                    val method =
                                                        request.method?.uppercase() ?: "GET"
                                                    if (method == "POST") {
                                                        builder.post(
                                                            okhttp3.RequestBody.create(
                                                                null, ByteArray(0),
                                                            ),
                                                        )
                                                    } else {
                                                        builder.get()
                                                    }
                                                    val resp =
                                                        authHttp.newCall(builder.build()).execute()
                                                    // OkHttp -> WebView cookie sync.
                                                    for (setCookie in resp.headers("Set-Cookie")) {
                                                        cm.setCookie(url.toString(), setCookie)
                                                    }
                                                    cm.flush()
                                                    val body = resp.body?.byteStream()
                                                    val respHeaders =
                                                        resp.headers.toMultimap()
                                                            .mapValues { it.value.joinToString(";") }
                                                            .toMutableMap()
                                                    // Strip hop-by-hop headers WebView can't use.
                                                    respHeaders.remove("Transfer-Encoding")
                                                    return android.webkit.WebResourceResponse(
                                                        resp.body?.contentType()?.toString()
                                                            ?: "text/html",
                                                        "utf-8",
                                                        resp.code,
                                                        "OK",
                                                        respHeaders,
                                                        body,
                                                    )
                                                } catch (e: Exception) {
                                                    android.util.Log.w(
                                                        "YtLogin",
                                                        "intercept failed, falling back",
                                                        e,
                                                    )
                                                    return null
                                                }
                                            }
                                        }
                                    loadUrl("https://www.youtube.com")
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            TextButton(
                                onClick = { showYtLogin = false },
                                modifier = Modifier.weight(1f),
                            ) { Text("Cancel") }
                            Button(
                                onClick = {
                                    val cm = android.webkit.CookieManager.getInstance()
                                    cm.flush()
                                    val header =
                                        cm.getCookie("https://www.youtube.com") ?: ""
                                    val ok =
                                        io.github.rustys90.clipforge.ingest.CookieAuth.saveCookies(
                                            context, header
                                        )
                                    if (ok) ytSignedIn = true
                                    showYtLogin = false
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("Done — save") }
                        }
                    }
                }
            }
        }

        Divider()

        Text(
            "AI RANKING",
            style = EyebrowStyle,
            color = ForgeAccents.lightGreen
        )
        Text(
            "Paste a Gemini API key for AI virality scoring of clips. " +
                    "Without it, clips are ranked by built-in heuristics. " +
                    "The key stays on your phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        var geminiKey by remember {
            mutableStateOf(
                io.github.rustys90.clipforge.data.SettingsStore.getGeminiKey(context) ?: ""
            )
        }
        // Tracks whether the field matches what's saved on the device
        var keySaved by remember {
            mutableStateOf(
                io.github.rustys90.clipforge.data.SettingsStore.hasGeminiKey(context)
            )
        }
        OutlinedTextField(
            value = geminiKey,
            onValueChange = { geminiKey = it },
            label = { Text("Gemini API key") },
            placeholder = { Text("AIza…") },
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !isLoading
        )
        if (keySaved) {
            Text(
                "✓ Key saved on this device — you won't have to enter it again.",
                style = MaterialTheme.typography.bodySmall,
                color = ForgeAccents.lightGreen
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(
                onClick = {
                    io.github.rustys90.clipforge.data.SettingsStore.setGeminiKey(context, geminiKey)
                    keySaved = true
                },
                enabled = !isLoading && geminiKey.isNotBlank(),
                modifier = Modifier.weight(1f)
            ) { Text("Save key") }
            TextButton(
                onClick = {
                    io.github.rustys90.clipforge.data.SettingsStore.clearGeminiKey(context)
                    geminiKey = ""
                    keySaved = false
                },
                enabled = !isLoading && (keySaved || geminiKey.isNotBlank()),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = ForgeAccents.lightRed
                ),
                modifier = Modifier.weight(1f)
            ) { Text("Remove") }
        }
    }
}

/** Copy a content URI to app cache and return the file path. */
private suspend fun copyUriToCache(context: android.content.Context, uri: Uri): String =
    withContext(Dispatchers.IO) {
        val dest = File(context.cacheDir, "input_${System.currentTimeMillis()}.mp4")
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: throw IllegalStateException("Cannot open video file")
        dest.absolutePath
    }

/** Download YouTube video using yt-dlp, falling back to NewPipeExtractor. */
private suspend fun downloadYouTubeVideo(
    context: android.content.Context,
    url: String,
    onProgress: (Float) -> Unit = {},
    onStage: (String) -> Unit = {},
): String = io.github.rustys90.clipforge.ingest.DownloadChain.download(
    context = context,
    url = url,
    onProgress = onProgress,
    onStage = onStage,
)

sealed interface VideoSource {
    data class YouTube(val url: String, val videoId: String) : VideoSource
    data class Local(val uri: Uri) : VideoSource
    data class LocalFile(val path: String) : VideoSource
}

enum class SpeechModel(val label: String, val sizeNote: String, val asset: String) {
    TINY("Tiny English", "~78 MB, fastest", "ggml-tiny.en.bin"),
    BASE("Base", "~148 MB, balanced", "ggml-base.bin"),
    SMALL("Small", "~190 MB, best quality", "ggml-small-q5_1.bin"),
}

enum class ClipLength(val label: String, val seconds: Int) {
    S30("30s", 30),
    S45("45s", 45),
    S60("60s", 60),
}

/** Map the home-screen model picker to the transcription engine's model. */
private fun SpeechModel.toEngineModel(): ModelManager.SpeechModel = when (this) {
    SpeechModel.TINY -> ModelManager.SpeechModel.TINY_EN
    SpeechModel.BASE -> ModelManager.SpeechModel.BASE
    SpeechModel.SMALL -> ModelManager.SpeechModel.SMALL_Q5_1
}


/** Save an exported MP4 through MediaStore, skipping an identical clip already saved. */
private fun saveVideoToGallery(context: android.content.Context, source: File): Uri {
    require(source.isFile && source.length() > 0L) { "Export file is missing or empty." }
    val digest = MessageDigest.getInstance("SHA-256")
    source.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    val contentHash = digest.digest().joinToString("") { "%02x".format(it) }
    val resolver = context.contentResolver
    val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val selection = "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.DESCRIPTION} = ?"
    resolver.query(
        collection,
        arrayOf(MediaStore.Video.Media._ID),
        selection,
        arrayOf("Movies/MDS Moment AI/", contentHash),
        null
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            val existingId = cursor.getLong(0)
            return Uri.withAppendedPath(collection, existingId.toString())
        }
    }
    val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, "MDS_Moment_AI_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}.mp4")
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/MDS Moment AI")
        put(MediaStore.Video.Media.DESCRIPTION, contentHash)
        put(MediaStore.Video.Media.IS_PENDING, 1)
    }
    val uri = resolver.insert(collection, values)
        ?: throw java.io.IOException("Could not create Gallery entry.")
    try {
        var copiedBytes = 0L
        resolver.openOutputStream(uri, "w")?.use { output ->
            source.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    copiedBytes += count
                }
                output.flush()
            }
        } ?: throw java.io.IOException("Could not open Gallery output stream.")
        check(copiedBytes == source.length() && copiedBytes > 0L) {
            "Gallery copy is incomplete."
        }
        val published = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        check(resolver.update(uri, published, null, null) > 0) {
            "Could not publish video in Gallery."
        }
        return uri
    } catch (e: Exception) {
        resolver.delete(uri, null, null)
        throw e
    }
}
