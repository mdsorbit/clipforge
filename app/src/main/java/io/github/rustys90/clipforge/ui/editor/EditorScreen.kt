package io.github.rustys90.clipforge.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.rustys90.clipforge.voice.VoiceLibrary
import io.github.rustys90.clipforge.ui.theme.EyebrowStyle
import io.github.rustys90.clipforge.ui.theme.ForgeAccents
import java.io.File

/**
 * Editor screen: 9:16 preview with draggable captions, waveform, clip chips,
 * caption style picker, and export. The ViewModel owns all state; the video
 * pipeline (transcriber / clip picker / exporter) attaches via
 * [EditorViewModel.attachPipeline].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    viewModel: EditorViewModel = viewModel(),
    onBack: () -> Unit = {},
    onExportComplete: suspend (outputPath: String) -> Boolean = { true }
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Automatically export the three highest-ranked clips, one at a time.
    var autoExportQueue by remember(uiState.videoPath) {
        mutableStateOf<List<String>>(emptyList())
    }
    var autoExportIndex by remember(uiState.videoPath) { mutableStateOf(0) }
    var autoExportStarted by remember(uiState.videoPath) { mutableStateOf(false) }
    var gallerySaveFailed by remember(uiState.videoPath) { mutableStateOf(false) }

    LaunchedEffect(uiState.state, uiState.clips) {
        if (
            uiState.state == EditorState.READY &&
            uiState.clips.isNotEmpty() &&
            !autoExportStarted
        ) {
            autoExportStarted = true
            autoExportQueue = uiState.clips.take(3).map { it.id }
            autoExportIndex = 0
            autoExportQueue.firstOrNull()?.let { firstId ->
                val out = File(
                    context.cacheDir,
                    "MDS_Moment_AI_1_${System.currentTimeMillis()}.mp4"
                ).absolutePath
                viewModel.selectClip(firstId)
                viewModel.exportSelected(out)
            }
        }
    }

    // Export errors leave the queue index unchanged; only explicit Retry
    // or Reset actions below can move the queue forward again.

    // Save each completed export, then automatically start the next best clip.
    LaunchedEffect(uiState.exportedPath) {
        uiState.exportedPath?.let { path ->
            viewModel.consumeExportedPath()
            // Wait until MediaStore saving completes before exporting the next clip.
            val saved = try {
                onExportComplete(path)
            } catch (e: Exception) {
                false
            }
            if (!saved) {
                gallerySaveFailed = true
                return@LaunchedEffect
            }
            gallerySaveFailed = false
            val nextIndex = autoExportIndex + 1
            val nextId = autoExportQueue.getOrNull(nextIndex)
            if (nextId != null) {
                autoExportIndex = nextIndex
                viewModel.selectClip(nextId)
                val out = File(
                    context.cacheDir,
                    "MDS_Moment_AI_${nextIndex + 1}_${System.currentTimeMillis()}.mp4"
                ).absolutePath
                viewModel.exportSelected(out)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(uiState.videoLabel.ifBlank { "Editor" }) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // ---- 9:16 preview -------------------------------------------------
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(9f / 16f),
                contentAlignment = Alignment.Center
            ) {
                // Video player (Media3 ExoPlayer)
                if (uiState.videoPath.isNotBlank()) {
                    VideoPlayer(
                        videoPath = uiState.videoPath,
                        playheadMs = uiState.playheadMs,
                        onPlayheadUpdate = viewModel::updatePlayhead,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                "Loading video…",
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // Draggable caption overlay (only meaningful once we have words)
                if (uiState.words.isNotEmpty()) {
                    DraggableCaption(
                        words = uiState.words,
                        playheadMs = uiState.playheadMs,
                        style = uiState.captionStyle,
                        position = uiState.captionPosition,
                        onPositionChange = viewModel::setCaptionPosition,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // Pipeline state overlays
                when (uiState.state) {
                    EditorState.LOADING, EditorState.TRANSCRIBING -> {
                        Surface(
                            color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxSize(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(32.dp)
                            ) {
                                if (uiState.state == EditorState.TRANSCRIBING) {
                                    // Runway loader on real progress: audio
                                    // extract -> model -> speech detect ->
                                    // whisper inference, with a measured ETA.
                                    io.github.rustys90.clipforge.ui.RunwayLoader(
                                        progress = uiState.transcribeProgress,
                                        stage = uiState.transcribeStage.ifBlank { "Transcribing speech…" },
                                        eta = uiState.transcribeEta,
                                    )
                                } else {
                                    CircularProgressIndicator()
                                    Spacer(Modifier.height(12.dp))
                                    Text("Preparing video…")
                                }
                            }
                        }
                    }
                    EditorState.EXPORTING -> {
                        Surface(
                            color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxSize(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(32.dp)
                            ) {
                                Text("Exporting short…")
                                Spacer(Modifier.height(12.dp))
                                LinearProgressIndicator(
                                    progress = { uiState.exportProgress ?: 0f },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                    else -> Unit
                }
            }

            // ---- waveform ------------------------------------------------------
            WaveformView(
                peaks = uiState.waveformPeaks,
                playheadMs = uiState.playheadMs,
                durationMs = uiState.durationMs,
                selectedStartMs = uiState.selectedClip?.startMs,
                selectedEndMs = uiState.selectedClip?.endMs
            )

            // ---- AI moment results --------------------------------------------
            if (uiState.clips.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("AI MOMENTS FOUND", style = EyebrowStyle)
                        Text(
                            "${uiState.clips.size} clips ready · top moments selected automatically",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            "Exports are saved in Gallery → Movies → MDS Moment AI",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (autoExportQueue.isNotEmpty()) {
                            Text(
                                "Auto-save progress: ${minOf(autoExportIndex + if (uiState.exportedPath == null && uiState.state == EditorState.EXPORTING) 1 else 0, autoExportQueue.size)} / ${autoExportQueue.size}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                Text(
                    "CHOOSE A MOMENT TO PREVIEW",
                    style = EyebrowStyle,
                    color = ForgeAccents.lightBlue
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(uiState.clips, key = { it.id }) { clip ->
                        FilterChip(
                            selected = clip.id == uiState.selectedClipId,
                            onClick = { viewModel.selectClip(clip.id) },
                            label = {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        clip.label.uppercase(),
                                        style = EyebrowStyle.copy(fontSize = 13.sp)
                                    )
                                    Text(
                                        "${clip.startMs / 1000}s – ${clip.endMs / 1000}s",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        )
                    }
                }
                Text(
                    "Tap a moment above to preview it. The app automatically exports the top 3 clips to your Gallery.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // ---- score breakdown -----------------------------------------
                // Why the selected clip scored the way it did (auditable).
                uiState.selectedClip?.breakdown?.takeIf { it.isNotEmpty() }?.let { items ->
                    Spacer(Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items.forEach { item ->
                            SuggestionChip(
                                onClick = {},
                                label = {
                                    Text(
                                        (if (item.passed) "✓ " else "✗ ") + item.label,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                colors = SuggestionChipDefaults.suggestionChipColors(
                                    containerColor = if (item.passed)
                                        MaterialTheme.colorScheme.primaryContainer
                                    else
                                        MaterialTheme.colorScheme.surfaceVariant,
                                    labelColor = if (item.passed)
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    else
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                border = null,
                                modifier = Modifier.height(28.dp)
                            )
                        }
                    }
                }
            }

            // ---- caption style -------------------------------------------------
            Text(
                "CAPTION STYLE",
                style = EyebrowStyle,
                color = ForgeAccents.lightBlue
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                CaptionStyle.values().forEachIndexed { index, style ->
                    SegmentedButton(
                        selected = uiState.captionStyle == style,
                        onClick = { viewModel.setCaptionStyle(style) },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = CaptionStyle.values().size
                        )
                    ) {
                        Text(style.label)
                    }
                }
            }

            // ---- error ---------------------------------------------------------
            uiState.errorMessage?.let { msg ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        msg,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Column {
                        TextButton(
                            onClick = {
                                viewModel.clearError()
                                val clip = uiState.selectedClip
                                if (clip != null) {
                                    val retryPath = File(context.cacheDir, "MDS_Moment_AI_retry_${clip.id}_${System.currentTimeMillis()}.mp4").absolutePath
                                    viewModel.exportSelected(retryPath)
                                }
                            },
                            enabled = uiState.selectedClip != null && uiState.state != EditorState.EXPORTING
                        ) { Text("Retry export & save") }
                        TextButton(
                            onClick = {
                                autoExportQueue = emptyList()
                                autoExportIndex = 0
                                autoExportStarted = true
                                viewModel.clearError()
                            }
                        ) { Text("Reset queue") }
                        TextButton(onClick = viewModel::clearError) { Text("Dismiss") }
                    }
                }
            }

            if (gallerySaveFailed) {
                Text("Gallery save failed. Retry this clip or reset the queue.", color = MaterialTheme.colorScheme.error)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        gallerySaveFailed = false
                        val clip = uiState.selectedClip
                        if (clip != null) {
                            val retryPath = File(context.cacheDir, "MDS_Moment_AI_gallery_retry_${System.currentTimeMillis()}.mp4").absolutePath
                            viewModel.exportSelected(retryPath)
                        }
                    }, enabled = uiState.selectedClip != null) { Text("Retry export & Gallery save") }
                    TextButton(onClick = {
                        gallerySaveFailed = false
                        autoExportQueue = emptyList()
                        autoExportIndex = 0
                        autoExportStarted = true
                    }) { Text("Reset queue") }
                }
            }
            // ---- export ---------------------------------------------------------
            VoiceoverSection(viewModel)

            Button(
                onClick = {
                    val clip = uiState.selectedClip ?: return@Button
                    val out = File(context.cacheDir, "clip_${clip.id}.mp4").absolutePath
                    viewModel.exportSelected(out)
                },
                enabled = uiState.canExport,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Export selected clip again")
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

/**
 * AI voiceover picker: choose a generated voice from the Voice Library to
 * mix under the exported clip, with a volume slider. "None" = clean export.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceoverSection(viewModel: EditorViewModel) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val entries = remember { VoiceLibrary.read(context).filter { it.kind != "sfx" } }
    var expanded by remember { mutableStateOf(false) }
    var volume by remember { mutableFloatStateOf(uiState.voiceoverVolume) }

    val selected = entries.firstOrNull { it.id == uiState.voiceoverEntryId }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "AI VOICEOVER",
            style = EyebrowStyle,
            color = ForgeAccents.lightGreen,
        )
        if (entries.isEmpty()) {
            Text(
                "No voice audio yet — generate one in the 🎙️ Voice AI Studio, then pick it here to narrate your clip.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
                OutlinedTextField(
                    value = selected?.let { "${it.title} (${it.voiceName})" } ?: "None — clean export",
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Voiceover") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(),
                )
                ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(
                        text = { Text("None — clean export") },
                        onClick = {
                            viewModel.setVoiceover(null, null, volume)
                            expanded = false
                        },
                    )
                    entries.forEach { e ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(e.title)
                                    Text(
                                        "${e.kind.uppercase()} · ${e.voiceName}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            onClick = {
                                viewModel.setVoiceover(
                                    e.id,
                                    VoiceLibrary.fileFor(context, e.id),
                                    volume,
                                )
                                expanded = false
                            },
                        )
                    }
                }
            }
            if (selected != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Volume", style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(64.dp))
                    Slider(
                        value = volume,
                        onValueChange = {
                            volume = it
                            viewModel.setVoiceover(
                                selected.id,
                                VoiceLibrary.fileFor(context, selected.id),
                                it,
                            )
                        },
                        valueRange = 0f..1.5f,
                        modifier = Modifier.weight(1f),
                    )
                    Text("%.1f".format(volume), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
