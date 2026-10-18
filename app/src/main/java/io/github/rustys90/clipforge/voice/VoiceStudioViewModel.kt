package io.github.rustys90.clipforge.voice

import android.content.Context
import android.media.MediaPlayer
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.rustys90.clipforge.data.SettingsStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * State + actions for the Voice AI studio.
 *
 * One ViewModel owns every tab (Speak, Clone, Change, SFX, Dub, Library)
 * so generated audio flows into the shared on-device library and the
 * clip editor's voiceover picker without re-fetching.
 */
class VoiceStudioViewModel : ViewModel() {

    // ---- key / quota ----
    var hasKey by mutableStateOf(false); private set
    var quota by mutableStateOf<QuotaInfo?>(null); private set
    var keyError by mutableStateOf<String?>(null); private set

    // ---- voices ----
    var voices by mutableStateOf<List<Voice>>(emptyList()); private set
    var voicesLoading by mutableStateOf(false); private set
    var selectedVoice by mutableStateOf<Voice?>(null); private set

    // ---- generation ----
    var busy by mutableStateOf(false); private set
    var busyLabel by mutableStateOf(""); private set
    var error by mutableStateOf<String?>(null); private set
    var lastAudio: GeneratedAudio? by mutableStateOf(null); private set

    // ---- library ----
    val library = mutableStateListOf<VoiceLibrary.Entry>()

    // ---- dubbing poll ----
    var dubJob by mutableStateOf<DubStatus?>(null); private set
    private var dubPollJob: Job? = null

    private var player: MediaPlayer? = null
    var playingId by mutableStateOf<String?>(null); private set

    data class GeneratedAudio(
        val bytes: ByteArray,
        val title: String,
        val kind: String,
        val voiceName: String,
    )

    fun refresh(context: Context) {
        val app = context.applicationContext
        hasKey = SettingsStore.hasElevenLabsKey(app)
        keyError = null
        if (hasKey) {
            viewModelScope.launch {
                try {
                    val api = ElevenLabsApi(SettingsStore.getElevenLabsKey(app)!!)
                    quota = api.quota()
                    loadVoices(app, api)
                } catch (e: ElevenLabsException) {
                    keyError = e.message
                    if (e.httpCode == 401) hasKey = false
                } catch (e: Exception) {
                    Log.w("VoiceStudio", "refresh failed", e)
                }
            }
        }
        library.clear()
        library.addAll(VoiceLibrary.read(app))
    }

    fun saveKey(context: Context, key: String) {
        viewModelScope.launch {
            keyError = null
            try {
                ElevenLabsApi(key.trim()).validateKey()
                SettingsStore.setElevenLabsKey(context.applicationContext, key)
                refresh(context)
            } catch (e: ElevenLabsException) {
                keyError = e.message
            } catch (e: Exception) {
                keyError = "Couldn't reach ElevenLabs: ${e.message}"
            }
        }
    }

    fun clearKey(context: Context) {
        SettingsStore.clearElevenLabsKey(context.applicationContext)
        hasKey = false
        quota = null
        voices = emptyList()
        selectedVoice = null
    }

    private suspend fun loadVoices(context: Context, api: ElevenLabsApi) {
        if (voices.isNotEmpty()) return
        voicesLoading = true
        try {
            voices = api.listVoices()
            if (selectedVoice == null) selectedVoice = voices.firstOrNull()
        } catch (e: Exception) {
            Log.w("VoiceStudio", "voices failed", e)
        } finally {
            voicesLoading = false
        }
    }

    fun selectVoice(v: Voice) {
        selectedVoice = v
    }

    private fun api(context: Context): ElevenLabsApi? {
        val key = SettingsStore.getElevenLabsKey(context.applicationContext) ?: return null
        return ElevenLabsApi(key)
    }

    private fun <T> runJob(label: String, block: suspend (ElevenLabsApi) -> T, onOk: (T) -> Unit) {
        error = null
        busy = true
        busyLabel = label
        viewModelScope.launch {
            try {
                val a = apiRef ?: throw ElevenLabsException(401, "")
                onOk(block(a))
            } catch (e: ElevenLabsException) {
                error = e.message
            } catch (e: Exception) {
                error = "Failed: ${e.message}"
                Log.w("VoiceStudio", label, e)
            } finally {
                busy = false
                busyLabel = ""
            }
        }
    }

    // set per refresh; simpler than threading context through runJob
    private var apiRef: ElevenLabsApi? = null

    fun bindApi(context: Context) {
        apiRef = api(context)
    }

    // ---- Speak ----

    fun speak(text: String, modelId: String, settings: VoiceSettings, voice: Voice?) {
        val v = voice ?: selectedVoice ?: run { error = "Pick a voice first."; return }
        if (text.isBlank()) {
            error = "Type something to speak."
            return
        }
        runJob("Generating speech…", { a -> a.textToSpeech(v.voiceId, text.trim(), modelId, settings) }) { bytes ->
            lastAudio = GeneratedAudio(bytes, text.trim().take(60), "tts", v.name)
        }
    }

    // ---- Clone ----

    fun cloneVoice(context: Context, name: String, samples: List<File>) {
        if (name.isBlank()) {
            error = "Name your voice."
            return
        }
        if (samples.isEmpty()) {
            error = "Record at least one sample first."
            return
        }
        runJob("Cloning voice…", { a -> a.addVoice(name.trim(), samples) }) { voiceId ->
            lastAudio = null
            viewModelScope.launch {
                try {
                    voices = apiRef!!.listVoices()
                    selectedVoice = voices.firstOrNull { it.voiceId == voiceId } ?: selectedVoice
                } catch (_: Exception) { }
            }
        }
    }

    // ---- Change (speech to speech) ----

    fun changeVoice(audio: File, voice: Voice?) {
        val v = voice ?: selectedVoice ?: run { error = "Pick a voice first."; return }
        runJob("Changing voice…", { a -> a.speechToSpeech(v.voiceId, audio) }) { bytes ->
            lastAudio = GeneratedAudio(bytes, "Voice changed → ${v.name}", "changed", v.name)
        }
    }

    // ---- SFX ----

    fun makeSfx(prompt: String, durationSeconds: Double) {
        if (prompt.isBlank()) {
            error = "Describe the sound."
            return
        }
        runJob("Generating sound…", { a -> a.generateSoundEffect(prompt.trim(), durationSeconds) }) { bytes ->
            lastAudio = GeneratedAudio(bytes, prompt.trim().take(60), "sfx", "SFX")
        }
    }

    // ---- Dubbing ----

    fun startDub(context: Context, audio: File, targetLang: String, targetName: String) {
        dubPollJob?.cancel()
        runJob("Starting dub…", { a -> a.startDubbing(audio, targetLang) }) { dubId ->
            viewModelScope.launch { pollDub(dubId, targetLang, targetName) }
        }
    }

    private suspend fun pollDub(dubId: String, lang: String, targetName: String) {
        val a = apiRef ?: return
        dubPollJob = viewModelScope.launch {
            var tries = 0
            while (tries < 120) { // up to ~10 min
                delay(5000)
                tries++
                try {
                    val st = a.dubbingStatus(dubId)
                    dubJob = st
                    if (st.isDone) {
                        val bytes = a.dubbingAudio(dubId, lang)
                        lastAudio = GeneratedAudio(bytes, "Dubbed → $targetName", "dubbed", targetName)
                        dubJob = null
                        return@launch
                    }
                    if (st.isFailed) {
                        error = "Dubbing failed: ${st.error.take(160)}"
                        dubJob = null
                        return@launch
                    }
                } catch (e: Exception) {
                    Log.w("VoiceStudio", "dub poll", e)
                }
            }
            error = "Dubbing timed out — check history later."
            dubJob = null
        }
    }

    // ---- Library ----

    /** Persist [lastAudio] into the on-device library. */
    fun keepLast(context: Context) {
        val g = lastAudio ?: return
        val entry = VoiceLibrary.save(
            context.applicationContext, g.bytes, g.title, g.kind, g.voiceName
        )
        library.add(0, entry)
        lastAudio = null
    }

    fun discardLast() {
        lastAudio = null
    }

    fun deleteEntry(context: Context, id: String) {
        VoiceLibrary.delete(context.applicationContext, id)
        library.removeAll { it.id == id }
        if (playingId == id) stopPlayback()
    }

    // ---- Playback ----

    fun playBytes(bytes: ByteArray, id: String, onDone: () -> Unit = {}) {
        stopPlayback()
        try {
            val tmp = File.createTempFile("preview_", ".mp3")
            tmp.writeBytes(bytes)
            tmp.deleteOnExit()
            player = MediaPlayer().apply {
                setDataSource(tmp.absolutePath)
                prepare()
                setOnCompletionListener { stopPlayback(); onDone() }
                start()
            }
            playingId = id
        } catch (e: Exception) {
            Log.w("VoiceStudio", "play failed", e)
            error = "Couldn't play audio."
        }
    }

    fun playEntry(context: Context, entry: VoiceLibrary.Entry) {
        val f = VoiceLibrary.fileFor(context.applicationContext, entry.id)
        if (f.isFile) playBytes(f.readBytes(), entry.id)
    }

    fun stopPlayback() {
        try { player?.stop() } catch (_: Exception) { }
        try { player?.release() } catch (_: Exception) { }
        player = null
        playingId = null
    }

    fun clearError() {
        error = null
    }

    override fun onCleared() {
        super.onCleared()
        stopPlayback()
        dubPollJob?.cancel()
    }
}
