package com.clipforge.android.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.clipforge.android.ui.antiform.ClickableKnockout
import com.clipforge.android.ui.antiform.GrainOverlay
import com.clipforge.android.ui.antiform.Knockout
import com.clipforge.android.ui.antiform.KnockoutKind
import com.clipforge.android.ui.antiform.Scrawl
import com.clipforge.android.ui.antiform.ZineButton
import com.clipforge.android.ui.antiform.ZineEntrance
import com.clipforge.android.ui.antiform.ZineOutlineButton
import com.clipforge.android.ui.antiform.ZineSection
import com.clipforge.android.ui.antiform.clickableNoRipple
import com.clipforge.android.ui.theme.Anton
import com.clipforge.android.ui.theme.ArchivoBlack
import com.clipforge.android.ui.theme.SpaceMono
import com.clipforge.android.ui.theme.ZineColors
import java.io.File

/**
 * Editor screen, antiform reskin: 9:16 preview with draggable captions,
 * waveform, clip chips, caption style picker, and export. The ViewModel
 * owns all state; the video pipeline attaches via
 * [EditorViewModel.attachPipeline]. Functionality unchanged from v1.9.5.
 */
@Composable
fun EditorScreen(
    viewModel: EditorViewModel = viewModel(),
    onBack: () -> Unit = {},
    onExportComplete: (outputPath: String) -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(uiState.exportedPath) {
        uiState.exportedPath?.let { path ->
            viewModel.consumeExportedPath()
            onExportComplete(path)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ZineColors.paper)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            // ---- zine top bar -------------------------------------------------
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ZineColors.ink)
                    .padding(horizontal = 8.dp, vertical = 10.dp),
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = ZineColors.paper,
                    )
                }
                Text(
                    text = uiState.videoLabel.ifBlank { "EDITOR" }.uppercase(),
                    style = TextStyle(
                        fontFamily = Anton,
                        fontSize = 20.sp,
                        letterSpacing = 0.06.sp,
                    ),
                    color = ZineColors.paper,
                    modifier = Modifier.weight(1f),
                )
                Knockout("CUT IT UP", KnockoutKind.RED, rotation = 2f)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(ZineColors.red)
            )

            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Spacer(Modifier.height(8.dp))

                // ---- 9:16 preview ----------------------------------------------
                ZineEntrance(index = 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(9f / 16f)
                            .border(4.dp, ZineColors.ink)
                            .background(ZineColors.ink),
                        contentAlignment = Alignment.Center
                    ) {
                        if (uiState.videoPath.isNotBlank()) {
                            VideoPlayer(
                                videoPath = uiState.videoPath,
                                playheadMs = uiState.playheadMs,
                                onPlayheadUpdate = viewModel::updatePlayhead,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(ZineColors.paper),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "LOADING VIDEO…",
                                    textAlign = TextAlign.Center,
                                    style = TextStyle(
                                        fontFamily = SpaceMono,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp,
                                    ),
                                    color = ZineColors.ink,
                                )
                            }
                        }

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

                        when (uiState.state) {
                            EditorState.LOADING, EditorState.TRANSCRIBING -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(ZineColors.paper.copy(alpha = 0.92f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center,
                                        modifier = Modifier.padding(32.dp)
                                    ) {
                                        if (uiState.state == EditorState.TRANSCRIBING) {
                                            com.clipforge.android.ui.RunwayLoader(
                                                progress = uiState.transcribeProgress,
                                                stage = uiState.transcribeStage.ifBlank { "Transcribing speech…" },
                                                eta = uiState.transcribeEta,
                                            )
                                        } else {
                                            Knockout("PREPARING VIDEO…", KnockoutKind.INK)
                                        }
                                    }
                                }
                            }
                            EditorState.EXPORTING -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(ZineColors.paper.copy(alpha = 0.92f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.padding(32.dp)
                                    ) {
                                        Text(
                                            "EXPORTING SHORT…",
                                            style = TextStyle(
                                                fontFamily = ArchivoBlack,
                                                fontSize = 18.sp,
                                            ),
                                            color = ZineColors.ink,
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        // zine progress: flat ink track, red fill, no rounding
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(18.dp)
                                                .border(3.dp, ZineColors.ink)
                                                .background(ZineColors.paper),
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxHeight()
                                                    .fillMaxWidth(
                                                        (uiState.exportProgress ?: 0f)
                                                            .coerceIn(0f, 1f)
                                                    )
                                                    .background(ZineColors.red),
                                            )
                                        }
                                    }
                                }
                            }
                            else -> Unit
                        }
                    }
                }

                // ---- waveform ------------------------------------------------------
                ZineEntrance(index = 1) {
                    ZineSection {
                        WaveformView(
                            peaks = uiState.waveformPeaks,
                            playheadMs = uiState.playheadMs,
                            durationMs = uiState.durationMs,
                            selectedStartMs = uiState.selectedClip?.startMs,
                            selectedEndMs = uiState.selectedClip?.endMs
                        )
                    }
                }

                // ---- clip chips ----------------------------------------------------
                if (uiState.clips.isNotEmpty()) {
                    ZineEntrance(index = 2) {
                        ZineSection {
                            Text(
                                "THE CUTS",
                                style = TextStyle(
                                    fontFamily = Anton,
                                    fontSize = 20.sp,
                                    letterSpacing = 0.08.sp,
                                ),
                                color = ZineColors.ink,
                            )
                            Spacer(Modifier.height(8.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(uiState.clips, key = { it.id }) { clip ->
                                    ClickableKnockout(
                                        text = clip.label.uppercase(),
                                        selected = clip.id == uiState.selectedClipId,
                                        onClick = { viewModel.selectClip(clip.id) },
                                    )
                                }
                            }
                            uiState.selectedClip?.breakdown?.takeIf { it.isNotEmpty() }?.let { items ->
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    items.forEach { item ->
                                        Knockout(
                                            text = (if (item.passed) "✓ " else "✗ ") + item.label,
                                            kind = if (item.passed) KnockoutKind.CHART else KnockoutKind.INK,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // ---- caption style -------------------------------------------------
                ZineEntrance(index = 3) {
                    ZineSection {
                        Text(
                            "CAPTION STYLE",
                            style = TextStyle(
                                fontFamily = Anton,
                                fontSize = 20.sp,
                                letterSpacing = 0.08.sp,
                            ),
                            color = ZineColors.ink,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            CaptionStyle.values().forEach { style ->
                                ClickableKnockout(
                                    text = style.label.uppercase(),
                                    selected = uiState.captionStyle == style,
                                    onClick = { viewModel.setCaptionStyle(style) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                // ---- error ---------------------------------------------------------
                uiState.errorMessage?.let { msg ->
                    ZineSection {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                msg,
                                style = TextStyle(
                                    fontFamily = SpaceMono,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    color = ZineColors.red,
                                ),
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            ZineOutlineButton(
                                text = "DISMISS",
                                onClick = viewModel::clearError,
                            )
                        }
                    }
                }

                // ---- export ---------------------------------------------------------
                ZineEntrance(index = 4) {
                    Scrawl(
                        "make it viral ⤷",
                        color = ZineColors.red,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    ZineButton(
                        text = "EXPORT VERTICAL SHORT",
                        onClick = {
                            val clip = uiState.selectedClip ?: return@ZineButton
                            val out = File(context.cacheDir, "clip_${clip.id}.mp4").absolutePath
                            viewModel.exportSelected(out)
                        },
                        enabled = uiState.canExport,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
        GrainOverlay()
    }
}
