package com.clipforge.android

import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import com.clipforge.android.data.SettingsStore
import com.clipforge.android.ingest.CookieAuth
import com.clipforge.android.ingest.DownloadChain
import com.clipforge.android.pipeline.Pipeline
import com.clipforge.android.stt.ModelManager
import com.clipforge.android.ui.EtaEstimator
import com.clipforge.android.ui.antiform.ClickableKnockout
import com.clipforge.android.ui.antiform.clickableNoRipple
import com.clipforge.android.ui.antiform.GrainOverlay
import com.clipforge.android.ui.antiform.Knockout
import com.clipforge.android.ui.antiform.KnockoutKind
import com.clipforge.android.ui.antiform.RansomLogo
import com.clipforge.android.ui.antiform.Scrawl
import com.clipforge.android.ui.antiform.ScrawlArrow
import com.clipforge.android.ui.antiform.Seal
import com.clipforge.android.ui.antiform.Stamp
import com.clipforge.android.ui.antiform.TornPhoto
import com.clipforge.android.ui.antiform.TypewriterLabel
import com.clipforge.android.ui.antiform.ZineButton
import com.clipforge.android.ui.antiform.ZineEntrance
import com.clipforge.android.ui.antiform.ZineOutlineButton
import com.clipforge.android.ui.antiform.ZineSection
import com.clipforge.android.ui.editor.EditorScreen
import com.clipforge.android.ui.editor.EditorViewModel
import com.clipforge.android.ui.theme.Anton
import com.clipforge.android.ui.theme.ArchivoBlack
import com.clipforge.android.ui.theme.Caveat
import com.clipforge.android.ui.theme.ClipforgeTheme
import com.clipforge.android.ui.theme.DmSerifDisplay
import com.clipforge.android.ui.theme.OswaldStampStyle
import com.clipforge.android.ui.theme.ScrawlStyle
import com.clipforge.android.ui.theme.SpaceMono
import com.clipforge.android.ui.theme.SpecialElite
import com.clipforge.android.ui.theme.TypewriterStyle
import com.clipforge.android.ui.theme.ZineBodySerif
import com.clipforge.android.ui.theme.ZineColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Entry point: home screen → editor screen with full pipeline wired. */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ClipforgeTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(ZineColors.paper)
                ) {
                    AppNavigation()
                    GrainOverlay()
                }
            }
        }
    }
}

private sealed interface Screen {
    data object Home : Screen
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
                onVideoReady = { source, targetSeconds, speechModel ->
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
            val context = LocalContext.current

            LaunchedEffect(Unit) {
                val pipeline = Pipeline(context, s.speechModel)
                viewModel.attachPipeline(
                    transcriber = pipeline.createTranscriber(),
                    clipPicker = pipeline.createClipPicker(),
                    exporter = pipeline.createClipExporter()
                )
                viewModel.geminiApiKey = SettingsStore.getGeminiKey(context)

                val videoEngine = pipeline.getVideoEngine()
                val info = withContext(Dispatchers.IO) {
                    videoEngine.getVideoInfo(s.videoPath)
                }
                val durationMs = info?.durationMs ?: 0L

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
                    scope.launch(Dispatchers.IO) {
                        try {
                            val src = File(outputPath)
                            val downloads = android.os.Environment.getExternalStoragePublicDirectory(
                                android.os.Environment.DIRECTORY_DOWNLOADS
                            )
                            val dest = File(downloads, "Clipforge_${System.currentTimeMillis()}.mp4")
                            src.copyTo(dest, overwrite = true)
                            withContext(Dispatchers.Main) {
                                android.widget.Toast.makeText(
                                    context,
                                    "Saved to Downloads: ${dest.name}",
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                        } catch (e: Exception) {
                            Log.e("MainActivity", "Failed to copy export", e)
                            withContext(Dispatchers.Main) {
                                android.widget.Toast.makeText(
                                    context,
                                    "Exported to: $outputPath",
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            )
        }
    }
}

private val YOUTUBE_RE = Regex(
    """(?i)(?:youtube\.com/watch\?.*v=|youtu\.be/|youtube\.com/shorts/|youtube\.com/embed/)([a-zA-Z0-9_-]{11})"""
)

/**
 * Zine text field: flat paper, 3px ink border, Space Mono, red selection.
 * Tilted -1deg per the email-capture spec.
 */
@Composable
private fun ZineTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = true,
    enabled: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    isError: Boolean = false,
) {
    Box(
        modifier = modifier
            .rotate(-1f)
            .background(ZineColors.paper)
            .border(3.dp, if (isError) ZineColors.red else ZineColors.ink)
            .padding(horizontal = 12.dp, vertical = 12.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            enabled = enabled,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            textStyle = TextStyle(
                fontFamily = SpaceMono,
                fontSize = 14.sp,
                color = ZineColors.ink,
            ),
            cursorBrush = SolidColor(ZineColors.red),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(
                        placeholder,
                        style = TextStyle(
                            fontFamily = SpaceMono,
                            fontSize = 14.sp,
                            color = ZineColors.ink.copy(alpha = 0.45f),
                        ),
                    )
                }
                inner()
            },
        )
    }
}

@Composable
fun HomeScreen(
    isLoading: Boolean,
    error: String?,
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
    val dlEtaEstimator = remember { EtaEstimator() }
    val context = LocalContext.current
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
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // ---- ransom-note header ------------------------------------------
        ZineEntrance(index = 0) {
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    RansomLogo(modifier = Modifier.weight(1f))
                    Stamp("ISSUE 00", rotation = 4f)
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Stamp("OPEN SOURCE", rotation = -2f)
                    Stamp("NO SUBSCRIPTIONS", rotation = 2.5f)
                }
            }
        }

        // ---- scrawl --------------------------------------------------------
        ZineEntrance(index = 1) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Scrawl("turn links into bangers", color = ZineColors.red)
                Spacer(Modifier.width(6.dp))
                ScrawlArrow("⤷", color = ZineColors.red)
            }
        }

        // ---- photo collage ---------------------------------------------------
        ZineEntrance(index = 2) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .padding(vertical = 8.dp),
            ) {
                TornPhoto(
                    drawableRes = R.drawable.zine_yt_phone,
                    seed = 11L,
                    rotation = -4f,
                    modifier = Modifier
                        .size(150.dp)
                        .align(Alignment.TopStart)
                        .offset(x = 4.dp),
                )
                TornPhoto(
                    drawableRes = R.drawable.zine_tiktok,
                    seed = 22L,
                    rotation = 3f,
                    modifier = Modifier
                        .size(165.dp)
                        .align(Alignment.Center),
                )
                TornPhoto(
                    drawableRes = R.drawable.zine_instagram,
                    seed = 33L,
                    rotation = -2f,
                    modifier = Modifier
                        .size(140.dp)
                        .align(Alignment.TopEnd)
                        .offset(x = (-6).dp, y = 10.dp),
                )
            }
        }

        // ---- URL input ---------------------------------------------------------
        ZineEntrance(index = 3) {
            ZineSection {
                TypewriterLabel("PASTE THE LINK →")
                Spacer(Modifier.height(8.dp))
                ZineTextField(
                    value = url,
                    onValueChange = { url = it; urlError = null },
                    placeholder = "https://www.youtube.com/watch?v=…",
                    keyboardType = KeyboardType.Uri,
                    enabled = !isLoading,
                    isError = urlError != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                urlError?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        it,
                        style = TextStyle(
                            fontFamily = SpaceMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            color = ZineColors.red,
                        ),
                    )
                }
                Spacer(Modifier.height(10.dp))
                ZineButton(
                    text = if (isLoading || ytDownloading) "WORKING…" else "DOWNLOAD & CLIP",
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
                                            scope.launch(Dispatchers.Main) {
                                                dlProgress = p.coerceIn(0f, 1f)
                                                dlEta = dlEtaEstimator.update(p)
                                            }
                                        },
                                        onStage = { stage ->
                                            scope.launch(Dispatchers.Main) {
                                                dlStage = stage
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
                    enabled = !isLoading && !ytDownloading,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (ytDownloading) {
                    Spacer(Modifier.height(10.dp))
                    com.clipforge.android.ui.RunwayLoader(
                        progress = dlProgress,
                        stage = dlStage,
                        eta = dlEta,
                    )
                }
                Spacer(Modifier.height(10.dp))
                ZineOutlineButton(
                    text = "PICK A VIDEO FILE",
                    onClick = { pickVideo.launch("video/*") },
                    enabled = !isLoading,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        it,
                        style = TextStyle(
                            fontFamily = SpaceMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            color = ZineColors.red,
                        ),
                    )
                }
            }
        }

        // ---- crash report ------------------------------------------------------
        var crashFiles by remember { mutableStateOf(listOf<File>()) }
        var crashText by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            crashFiles = withContext(Dispatchers.IO) {
                com.clipforge.android.CrashReporter.pendingReports(context)
            }
        }
        if (crashFiles.isNotEmpty()) {
            ZineEntrance(index = 4) {
                ZineSection {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(3.dp, ZineColors.red)
                            .background(ZineColors.white)
                            .padding(12.dp),
                    ) {
                        Text(
                            "THE APP CRASHED LAST TIME.",
                            style = TextStyle(
                                fontFamily = ArchivoBlack,
                                fontSize = 16.sp,
                                color = ZineColors.red,
                            ),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "A crash report was saved. Viewing it helps get the bug fixed — copy it and send it over.",
                            style = TextStyle(
                                fontFamily = SpaceMono,
                                fontSize = 12.sp,
                                color = ZineColors.ink,
                            ),
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ZineOutlineButton(
                                text = "VIEW REPORT",
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        val text = crashFiles.firstOrNull()
                                            ?.readText()?.take(12000)
                                        launch(Dispatchers.Main) { crashText = text }
                                    }
                                },
                            )
                            ZineOutlineButton(
                                text = "DISMISS",
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        com.clipforge.android.CrashReporter.clear(context)
                                        launch(Dispatchers.Main) { crashFiles = emptyList() }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        crashText?.let { text ->
            Dialog(onDismissRequest = { crashText = null }) {
                Column(
                    modifier = Modifier
                        .fillMaxHeight(0.85f)
                        .background(ZineColors.paper)
                        .border(4.dp, ZineColors.ink)
                        .padding(16.dp),
                ) {
                    Text(
                        "CRASH REPORT",
                        style = TextStyle(fontFamily = Anton, fontSize = 22.sp),
                        color = ZineColors.ink,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text,
                        style = TextStyle(
                            fontFamily = SpaceMono,
                            fontSize = 11.sp,
                            color = ZineColors.ink,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        ZineOutlineButton(
                            text = "CLOSE",
                            onClick = { crashText = null },
                            modifier = Modifier.weight(1f),
                        )
                        ZineButton(
                            text = "COPY",
                            onClick = {
                                com.clipforge.android.CrashReporter.copyToClipboard(context, text)
                                android.widget.Toast.makeText(
                                    context,
                                    "Copied — paste it into the chat",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // ---- speech model -------------------------------------------------------
        ZineEntrance(index = 5) {
            ZineSection {
                Text(
                    "SPEECH MODEL",
                    style = TextStyle(
                        fontFamily = Anton,
                        fontSize = 20.sp,
                        letterSpacing = 0.08.sp,
                    ),
                    color = ZineColors.ink,
                )
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SpeechModel.values().forEach { m ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickableNoRipple { model = m },
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .border(3.dp, ZineColors.ink)
                                    .background(if (model == m) ZineColors.red else ZineColors.paper),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (model == m) {
                                    Text(
                                        "✕",
                                        style = TextStyle(
                                            fontFamily = SpaceMono,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            color = ZineColors.paper,
                                        ),
                                    )
                                }
                            }
                            Text(
                                "${m.label} — ${m.sizeNote}",
                                style = TextStyle(
                                    fontFamily = SpaceMono,
                                    fontSize = 13.sp,
                                    color = ZineColors.ink,
                                ),
                            )
                        }
                    }
                }
            }
        }

        // ---- clip length ----------------------------------------------------------
        ZineEntrance(index = 6) {
            ZineSection {
                Text(
                    "CLIP LENGTH",
                    style = TextStyle(
                        fontFamily = Anton,
                        fontSize = 20.sp,
                        letterSpacing = 0.08.sp,
                    ),
                    color = ZineColors.ink,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ClipLength.values().forEach { c ->
                        ClickableKnockout(
                            text = c.label,
                            selected = clipLength == c,
                            onClick = { clipLength = c },
                        )
                    }
                }
            }
        }

        // ---- YouTube sign-in ---------------------------------------------------------
        var ytSignedIn by remember {
            mutableStateOf(CookieAuth.hasCookies(context))
        }
        var showYtLogin by remember { mutableStateOf(false) }
        ZineEntrance(index = 7) {
            ZineSection {
                Text(
                    "YOUTUBE SIGN-IN",
                    style = TextStyle(
                        fontFamily = Anton,
                        fontSize = 20.sp,
                        letterSpacing = 0.08.sp,
                    ),
                    color = ZineColors.ink,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Optional, but strongly recommended: import your YouTube cookies once and downloads use your login, defeating most bot checks. Export cookies.txt from a real browser (see the guide), then import it here. Use a throwaway Google account — the app never sees your password.",
                    style = ZineBodySerif.copy(fontSize = 15.sp, lineHeight = 24.sp),
                    color = ZineColors.ink,
                )
                Spacer(Modifier.height(8.dp))
                if (ytSignedIn) {
                    Knockout("SIGNED IN — COOKIES ON THIS DEVICE", KnockoutKind.CHART)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (ytSignedIn) {
                        ZineOutlineButton(
                            text = "SIGN OUT",
                            onClick = {
                                CookieAuth.signOut(context)
                                ytSignedIn = false
                            },
                            enabled = !isLoading && !ytDownloading,
                        )
                        ZineOutlineButton(
                            text = "RE-IMPORT",
                            onClick = { showYtLogin = true },
                            enabled = !isLoading && !ytDownloading,
                        )
                    } else {
                        ZineButton(
                            text = "IMPORT COOKIES",
                            onClick = { showYtLogin = true },
                            enabled = !isLoading && !ytDownloading,
                        )
                    }
                }
            }
        }

        if (showYtLogin) {
            var importError by remember { mutableStateOf<String?>(null) }
            var importSuccess by remember { mutableStateOf<Int?>(null) }
            val pickCookiesFile = rememberLauncherForActivityResult(
                ActivityResultContracts.GetContent()
            ) { uri: Uri? ->
                if (uri == null) return@rememberLauncherForActivityResult
                when (val result = CookieAuth.importCookiesFile(context, uri)) {
                    is CookieAuth.ImportResult.Success -> {
                        importSuccess = result.count
                        importError = null
                        ytSignedIn = true
                    }
                    is CookieAuth.ImportResult.Failure -> {
                        importError = result.reason
                        importSuccess = null
                    }
                }
            }
            Dialog(onDismissRequest = {
                showYtLogin = false
                importError = null
                importSuccess = null
            }) {
                Column(
                    modifier = Modifier
                        .fillMaxHeight(0.85f)
                        .background(ZineColors.paper)
                        .border(4.dp, ZineColors.ink)
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        "IMPORT YOUTUBE COOKIES",
                        style = TextStyle(fontFamily = Anton, fontSize = 22.sp),
                        color = ZineColors.ink,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Google blocks logins inside apps, so Clipforge can't sign you in directly. Instead, export your YouTube cookies from a real browser and import the file here. The app never sees your password.",
                        style = ZineBodySerif.copy(fontSize = 15.sp, lineHeight = 24.sp),
                        color = ZineColors.ink,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "ROUTE A — DESKTOP (EASIEST)",
                        style = TextStyle(
                            fontFamily = SpaceMono,
                            fontSize = 12.sp,
                            letterSpacing = 1.2.sp,
                        ),
                        color = ZineColors.ink,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "1. On your computer, install the \u201cGet cookies.txt LOCALLY\u201d browser extension.\n" +
                        "2. Go to youtube.com and make sure you're signed in.\n" +
                        "3. Click the extension, export cookies for youtube.com.\n" +
                        "4. Send the cookies.txt file to this phone (chat, email, Drive).\n" +
                        "5. Tap IMPORT below and pick the file.",
                        style = ZineBodySerif.copy(fontSize = 14.sp, lineHeight = 22.sp),
                        color = ZineColors.ink,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "ROUTE B — ON THIS PHONE",
                        style = TextStyle(
                            fontFamily = SpaceMono,
                            fontSize = 12.sp,
                            letterSpacing = 1.2.sp,
                        ),
                        color = ZineColors.ink,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "1. Install Firefox for Android + the \u201cCookie-Editor\u201d add-on.\n" +
                        "2. Sign in to youtube.com in Firefox.\n" +
                        "3. Open Cookie-Editor, export cookies.\n" +
                        "4. Tap IMPORT below and pick the exported file.",
                        style = ZineBodySerif.copy(fontSize = 14.sp, lineHeight = 22.sp),
                        color = ZineColors.ink,
                    )
                    Spacer(Modifier.height(12.dp))
                    // Security warning in Caveat scrawl, red
                    Text(
                        "\u21aa use a throwaway Google account! Cookies = full access to that account. Never share your cookies.txt with anyone.",
                        style = TextStyle(
                            fontFamily = Caveat,
                            fontSize = 18.sp,
                            color = ZineColors.red,
                        ),
                    )
                    Spacer(Modifier.height(12.dp))
                    if (importError != null) {
                        Text(
                            importError!!,
                            style = TextStyle(fontFamily = SpaceMono, fontSize = 13.sp),
                            color = ZineColors.red,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    if (importSuccess != null) {
                        Knockout(
                            "IMPORTED ${importSuccess} COOKIES — SIGNED IN",
                            KnockoutKind.CHART,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        ZineOutlineButton(
                            text = "CANCEL",
                            onClick = { showYtLogin = false },
                            modifier = Modifier.weight(1f),
                        )
                        ZineButton(
                            text = "IMPORT FILE",
                            onClick = { pickCookiesFile.launch("*/*") },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }


        // ---- AI ranking / Gemini key ---------------------------------------------------
        ZineEntrance(index = 8) {
            ZineSection {
                Text(
                    "AI RANKING",
                    style = TextStyle(
                        fontFamily = Anton,
                        fontSize = 20.sp,
                        letterSpacing = 0.08.sp,
                    ),
                    color = ZineColors.ink,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Paste a Gemini API key for AI virality scoring of clips. Without it, clips are ranked by built-in heuristics. The key stays on your phone.",
                    style = ZineBodySerif.copy(fontSize = 15.sp, lineHeight = 24.sp),
                    color = ZineColors.ink,
                )
                Spacer(Modifier.height(8.dp))
                var geminiKey by remember {
                    mutableStateOf(SettingsStore.getGeminiKey(context) ?: "")
                }
                var keySaved by remember {
                    mutableStateOf(SettingsStore.hasGeminiKey(context))
                }
                ZineTextField(
                    value = geminiKey,
                    onValueChange = { geminiKey = it },
                    placeholder = "AIza…",
                    password = true,
                    keyboardType = KeyboardType.Password,
                    enabled = !isLoading,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (keySaved) {
                    Spacer(Modifier.height(6.dp))
                    Knockout("KEY SAVED ON THIS DEVICE", KnockoutKind.CHART)
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    // spec: red-box button tilted +1deg
                    Box(modifier = Modifier.weight(1f).rotate(1f)) {
                        ZineButton(
                            text = "SAVE KEY",
                            onClick = {
                                SettingsStore.setGeminiKey(context, geminiKey)
                                keySaved = true
                            },
                            enabled = !isLoading && geminiKey.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    ZineOutlineButton(
                        text = "REMOVE",
                        onClick = {
                            SettingsStore.clearGeminiKey(context)
                            geminiKey = ""
                            keySaved = false
                        },
                        enabled = !isLoading && (keySaved || geminiKey.isNotBlank()),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // ---- footer seal ----------------------------------------------------------
        ZineEntrance(index = 9) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Seal("CLIP FORGE · ISSUE 00 · NOT FOR SALE", rotation = -6f)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "100% FREE · OPEN SOURCE · NO TRACKING",
                style = OswaldStampStyle,
                color = ZineColors.ink,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Spacer(Modifier.height(24.dp))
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

/** Download YouTube video using the download chain. */
private suspend fun downloadYouTubeVideo(
    context: android.content.Context,
    url: String,
    onProgress: (Float) -> Unit = {},
    onStage: (String) -> Unit = {},
): String = DownloadChain.download(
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
