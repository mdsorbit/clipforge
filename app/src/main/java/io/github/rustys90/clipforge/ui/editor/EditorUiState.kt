package io.github.rustys90.clipforge.ui.editor

/** Lifecycle of one editing session, mirroring the desktop pipeline stages. */
enum class EditorState {
    IDLE,          // nothing loaded yet
    LOADING,       // video / proxy being prepared
    TRANSCRIBING,  // whisper.cpp running on-device
    READY,         // transcript + clips available, user is editing
    EXPORTING,     // rendering the vertical short
    ERROR
}

/**
 * Caption styles, 1:1 with the desktop app.
 * SUBTITLE_BAR: white text on a semi-transparent black bar.
 * CAPCUT_BOX:   CapCut-style bold word-by-word captions, active word highlighted.
 */
enum class CaptionStyle(val label: String) {
    SUBTITLE_BAR("Subtitle bar"),
    CAPCUT_BOX("CapCut box"),
    HORMOZI_RED("Hormozi red"),
    MRBEAST_GREEN("MrBeast green"),
    PODCAST_CLEAN("Podcast clean")
}

/** One auto-cut clip suggestion. Times are milliseconds in source-video time. */
data class Clip(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val label: String,
    /** Why this clip scored the way it did (auditable checklist). */
    val breakdown: List<ScoreItem> = emptyList()
) {
    val durationMs: Long get() = endMs - startMs
}

/** One line of a clip's score breakdown: what was checked and whether it passed. */
data class ScoreItem(
    val label: String,
    val passed: Boolean
)

/** One transcribed word with its timing. Times are milliseconds in source-video time. */
data class CaptionWord(
    val text: String,
    val startMs: Long,
    val endMs: Long
)

data class EditorUiState(
    val state: EditorState = EditorState.IDLE,
    val videoLabel: String = "",
    val videoPath: String = "",
    val durationMs: Long = 0L,
    val waveformPeaks: FloatArray = FloatArray(0),
    val words: List<CaptionWord> = emptyList(),
    val clips: List<Clip> = emptyList(),
    val selectedClipId: String? = null,
    val captionStyle: CaptionStyle = CaptionStyle.SUBTITLE_BAR,
    /** Normalized top-left of the caption box inside the 9:16 preview, 0..1. */
    val captionPosition: Pair<Float, Float> = 0.5f to 0.78f,
    val playheadMs: Long = 0L,
    val exportProgress: Float? = null,
    /** Real 0f..1f transcription progress (audio extract -> model -> whisper). */
    val transcribeProgress: Float = 0f,
    /** Human stage label for the progress bar, e.g. "Transcribing speech…". */
    val transcribeStage: String = "",
    /** Human ETA from the measured rate, null until trustworthy. */
    val transcribeEta: String? = null,
    /** Set when an export finishes; EditorScreen consumes it via consumeExportedPath(). */
    val exportedPath: String? = null,
    /** Voice-library entry id selected as AI voiceover, null = none. */
    val voiceoverEntryId: String? = null,
    /** Voiceover mix level, 0..1.5. */
    val voiceoverVolume: Float = 0.8f,
    val errorMessage: String? = null
) {
    val selectedClip: Clip? get() = clips.firstOrNull { it.id == selectedClipId }
    val canExport: Boolean get() = state == EditorState.READY && selectedClip != null
}
