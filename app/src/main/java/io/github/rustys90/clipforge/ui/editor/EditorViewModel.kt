package io.github.rustys90.clipforge.ui.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// Pipeline seams. Real implementations (whisper.cpp JNI, FFmpeg export, clip
// picking) plug in here later; the UI only talks to these interfaces.
// ---------------------------------------------------------------------------

/** On-device speech-to-text. Returns word-timed captions for the video file. */
interface Transcriber {
    suspend fun transcribe(
        videoPath: String,
        onProgress: (fraction: Float) -> Unit
    ): List<CaptionWord>
}

/** Picks auto-cut clip candidates from the transcript. */
interface ClipPicker {
    suspend fun pickClips(
        videoPath: String,
        words: List<CaptionWord>,
        durationMs: Long,
        targetSeconds: Int
    ): List<Clip>
}

/** Renders the selected clip to a vertical MP4 with burned-in captions. */
interface ClipExporter {
    suspend fun export(
        videoPath: String,
        clip: Clip,
        words: List<CaptionWord>,
        style: CaptionStyle,
        /** Normalized top-left of the caption box in the 9:16 frame, 0..1. */
        captionPosition: Pair<Float, Float>,
        outputPath: String,
        onProgress: (fraction: Float) -> Unit
    ): String // returns the exported file path
}

// ---------------------------------------------------------------------------

class EditorViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private var transcriber: Transcriber? = null
    private var clipPicker: ClipPicker? = null
    private var exporter: ClipExporter? = null
    private var videoEngine: io.github.rustys90.clipforge.video.VideoEngine? = null

    /** AI voiceover MP3 to mix under the export (null = none). Set from the editor UI. */
    private var voiceoverFile: java.io.File? = null

    /** Select an AI voiceover for the next export. */
    fun setVoiceover(entryId: String?, file: java.io.File?, volume: Float) {
        voiceoverFile = file?.takeIf { it.isFile }
        _uiState.update {
            it.copy(
                voiceoverEntryId = entryId,
                voiceoverVolume = volume.coerceIn(0f, 1.5f)
            )
        }
    }

    /** Optional user-supplied Gemini API key for AI virality ranking (null = heuristics only). */
    var geminiApiKey: String? = null
    private var videoPath: String? = null
    private var targetSeconds: Int = 30

    /** Called once the native pipeline pieces are ready; safe to call again. */
    fun attachPipeline(
        transcriber: Transcriber,
        clipPicker: ClipPicker,
        exporter: ClipExporter,
        videoEngine: io.github.rustys90.clipforge.video.VideoEngine
    ) {
        this.transcriber = transcriber
        this.clipPicker = clipPicker
        this.exporter = exporter
        this.videoEngine = videoEngine
    }

    /**
     * Begins a session. [peaks] is the precomputed waveform (0..1 per bucket);
     * pass an empty array and call [setWaveformPeaks] later if it isn't ready yet.
     */
    fun loadVideo(
        label: String,
        path: String,
        durationMs: Long,
        peaks: FloatArray = FloatArray(0),
        targetSeconds: Int = 30
    ) {
        videoPath = path
        this.targetSeconds = targetSeconds
        _uiState.update {
            it.copy(
                state = EditorState.LOADING,
                videoLabel = label,
                videoPath = path,
                durationMs = durationMs,
                waveformPeaks = peaks,
                words = emptyList(),
                clips = emptyList(),
                selectedClipId = null,
                playheadMs = 0L,
                exportedPath = null,
                errorMessage = null
            )
        }
        startTranscription()
    }

    fun setWaveformPeaks(peaks: FloatArray) {
        _uiState.update { it.copy(waveformPeaks = peaks) }
    }

    fun startTranscription() {
        val path = videoPath
        val tr = transcriber
        if (path == null || tr == null) {
            _uiState.update {
                it.copy(
                    state = EditorState.ERROR,
                    errorMessage = "Transcription engine not ready yet."
                )
            }
            return
        }
        _uiState.update { it.copy(state = EditorState.TRANSCRIBING, errorMessage = null) }
        val eta = io.github.rustys90.clipforge.ui.EtaEstimator()
        eta.reset()
        viewModelScope.launch {
            try {
                val words = tr.transcribe(path) { p ->
                    // Stage label from the pipeline's real progress bands:
                    // 0.00-0.20 audio extraction, 0.20-0.30 model download,
                    // 0.30-0.35 speech detection, 0.35-1.00 whisper inference.
                    val stage = when {
                        p < 0.20f -> "Extracting audio…"
                        p < 0.30f -> "Loading speech model…"
                        p < 0.35f -> "Finding speech…"
                        else -> "Transcribing speech…"
                    }
                    _uiState.update {
                        it.copy(
                            transcribeProgress = p,
                            transcribeStage = stage,
                            transcribeEta = eta.update(p),
                        )
                    }
                }
                // Gemini first proposes moments from the timed transcript; if unavailable,
                // retain the on-device scene/speech-aware picker as a reliable fallback.
                val geminiMoments = geminiApiKey?.takeIf { it.isNotBlank() }?.let { key ->
                    io.github.rustys90.clipforge.pipeline.ViralityScorer.detectMomentsWithGemini(
                        words, _uiState.value.durationMs, targetSeconds, key
                    )
                }
                val durationMs = _uiState.value.durationMs
                // An empty Gemini response is not a successful result: fall back to
                // the on-device picker instead of leaving the editor with no moments.
                val pickedByEngine = geminiMoments?.takeIf { it.isNotEmpty() }
                    ?: clipPicker?.pickClips(path, words, durationMs, targetSeconds).orEmpty()
                // If speech recognition returns no words (or the picker finds no
                // candidate), still create a safe video segment so export can proceed.
                val picked = if (pickedByEngine.isNotEmpty()) {
                    pickedByEngine
                } else if (durationMs > 0L) {
                    // No transcript / no ranked moments: still produce up to three
                    // non-overlapping clips so offline processing never silently
                    // lands on a player-only screen.
                    val clipLengthMs = (targetSeconds * 1000L).coerceAtMost(durationMs)
                    val fallbackClips = mutableListOf<Clip>()
                    var startMs = 0L
                    while (fallbackClips.size < 3 && startMs < durationMs) {
                        val endMs = (startMs + clipLengthMs).coerceAtMost(durationMs)
                        if (endMs - startMs >= 5_000L) {
                            fallbackClips += Clip(
                                id = java.util.UUID.randomUUID().toString(),
                                startMs = startMs,
                                endMs = endMs,
                                label = "Auto clip " + (fallbackClips.size + 1)
                            )
                        }
                        startMs += clipLengthMs
                    }
                    fallbackClips
                } else {
                    emptyList()
                }
                // Rank the proposed moments (Gemini checklist when keyed, local heuristics otherwise).
                val ranked = io.github.rustys90.clipforge.pipeline.ViralityScorer
                    .rank(words, picked, geminiApiKey)
                val clips = ranked.mapIndexed { i, rc ->
                    rc.clip.copy(
                        label = "Clip ${i + 1} (${targetSeconds}s) · ${(rc.score * 100).toInt()}",
                        breakdown = rc.breakdown
                    )
                }
                _uiState.update {
                    it.copy(
                        state = EditorState.READY,
                        words = words,
                        clips = clips,
                        selectedClipId = clips.firstOrNull()?.id
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        state = EditorState.ERROR,
                        errorMessage = "Transcription failed: ${e.message}"
                    )
                }
            }
        }
    }

    fun selectClip(id: String) {
        _uiState.update { state ->
            val clip = state.clips.firstOrNull { it.id == id } ?: return
            state.copy(selectedClipId = id, playheadMs = clip.startMs)
        }
    }

    fun setCaptionStyle(style: CaptionStyle) {
        _uiState.update { it.copy(captionStyle = style) }
    }

    /** Normalized 0..1 position of the caption box's top-left corner in the preview. */
    fun setCaptionPosition(x: Float, y: Float) {
        _uiState.update {
            it.copy(captionPosition = x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f))
        }
    }

    /** Called by the player as playback advances. */
    fun updatePlayhead(playheadMs: Long) {
        _uiState.update { it.copy(playheadMs = playheadMs) }
    }

    fun exportSelected(outputPath: String) {
        val clip = _uiState.value.selectedClip
        val path = videoPath
        val ex = exporter
        if (clip == null || path == null || ex == null) {
            _uiState.update {
                it.copy(
                    state = EditorState.ERROR,
                    errorMessage = "Export engine not ready yet."
                )
            }
            return
        }
        _uiState.update { it.copy(state = EditorState.EXPORTING, exportProgress = 0f) }
        viewModelScope.launch {
            try {
                val done = _uiState.value
                val exported = ex.export(
                    videoPath = path,
                    clip = clip,
                    words = done.words,
                    style = done.captionStyle,
                    captionPosition = done.captionPosition,
                    outputPath = outputPath,
                    onProgress = { f -> _uiState.update { it.copy(exportProgress = f) } }
                )
                // AI voiceover: mix the selected voice MP3 under the exported clip.
                var finalPath = exported
                val voFile = voiceoverFile
                val eng = videoEngine
                if (voFile != null && eng != null) {
                    _uiState.update { it.copy(exportProgress = 0.97f) }
                    val mixed = java.io.File(
                        java.io.File(outputPath).parent,
                        "vo_${System.currentTimeMillis()}.mp4"
                    ).absolutePath
                    if (eng.mixVoiceover(exported, voFile.absolutePath, done.voiceoverVolume, mixed)) {
                        try {
                            java.io.File(exported).delete()
                            java.io.File(mixed).renameTo(java.io.File(outputPath))
                            finalPath = outputPath
                        } catch (_: Exception) {
                            java.io.File(mixed).copyTo(java.io.File(outputPath), overwrite = true)
                            finalPath = outputPath
                        }
                    } else {
                        android.util.Log.w("EditorViewModel", "voiceover mix failed, keeping clean export")
                    }
                }
                _uiState.update {
                    it.copy(
                        state = EditorState.READY,
                        exportProgress = null,
                        exportedPath = finalPath
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        state = EditorState.ERROR,
                        exportProgress = null,
                        errorMessage = "Export failed: ${e.message}"
                    )
                }
            }
        }
    }

    /** Returns the finished export path once, then clears it. */
    fun consumeExportedPath(): String? {
        val p = _uiState.value.exportedPath ?: return null
        _uiState.update { it.copy(exportedPath = null) }
        return p
    }

    fun clearError() {
        _uiState.update {
            it.copy(
                errorMessage = null,
                state = if (it.state == EditorState.ERROR) EditorState.READY else it.state
            )
        }
    }
}
