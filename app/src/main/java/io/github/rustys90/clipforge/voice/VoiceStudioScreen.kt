package io.github.rustys90.clipforge.voice

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.rustys90.clipforge.ui.theme.EyebrowStyle
import io.github.rustys90.clipforge.ui.theme.ForgeAccents
import java.io.File

private enum class VoiceTab(val label: String) {
    Speak("Speak"),
    Clone("Clone"),
    Change("Change"),
    Sfx("SFX"),
    Dub("Dub"),
    Library("Library"),
}

/**
 * The full ElevenLabs-style voice AI studio, inside ClipForge.
 *
 * Tabs: Speak (TTS) · Clone (instant voice cloning) · Change (voice changer)
 * · SFX (sound effects) · Dub (dubbing) · Library (on-device generations).
 *
 * Runs on the user's own ElevenLabs API key (free tier works).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceStudioScreen(
    vm: VoiceStudioViewModel = viewModel(),
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        vm.bindApi(context)
        vm.refresh(context)
    }

    var tab by remember { mutableStateOf(VoiceTab.Speak) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Voice AI Studio") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("‹ Back") }
                },
            )
        }
    ) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))

            Text(
                "ELEVENLABS POWERED",
                style = EyebrowStyle,
                color = ForgeAccents.lightBlue,
            )
            Text(
                "Generate speech, clone voices, change voices, make sound effects, and dub audio — all from your phone.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!vm.hasKey) {
                KeySetupCard(vm)
            } else {
                vm.quota?.let { QuotaBanner(it) }
                if (vm.keyError != null) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Text(
                            vm.keyError!!,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                ScrollableTabRow(selectedTabIndex = tab.ordinal, edgePadding = 0.dp) {
                    VoiceTab.entries.forEachIndexed { i, t ->
                        Tab(
                            selected = tab.ordinal == i,
                            onClick = { tab = t },
                            text = { Text(t.label) },
                        )
                    }
                }

                when (tab) {
                    VoiceTab.Speak -> SpeakTab(vm)
                    VoiceTab.Clone -> CloneTab(vm)
                    VoiceTab.Change -> ChangeTab(vm)
                    VoiceTab.Sfx -> SfxTab(vm)
                    VoiceTab.Dub -> DubTab(vm)
                    VoiceTab.Library -> LibraryTab(vm)
                }

                vm.lastAudio?.let { g -> ResultCard(vm, g) }

                vm.dubJob?.let { job ->
                    Card {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Dubbing in progress…", style = MaterialTheme.typography.titleSmall)
                            Text("Status: ${job.status}", style = MaterialTheme.typography.bodySmall)
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            if (vm.busy) {
                Card {
                    Row(
                        Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Text(vm.busyLabel.ifEmpty { "Working…" })
                    }
                }
            }

            vm.error?.let { msg ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Row(
                        Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(msg, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { vm.clearError() }) { Text("Dismiss") }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

// ------------------------------------------------------------------
// Key setup + quota
// ------------------------------------------------------------------

@Composable
private fun KeySetupCard(vm: VoiceStudioViewModel) {
    val context = LocalContext.current
    var key by remember { mutableStateOf("") }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Connect ElevenLabs", style = MaterialTheme.typography.titleMedium)
            Text(
                "Paste your own ElevenLabs API key. The free tier includes 10,000 characters/month — plenty for voiceovers. " +
                    "Your key stays on this device and is only sent to api.elevenlabs.io for your generations.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = key,
                onValueChange = { key = it },
                label = { Text("ElevenLabs API key") },
                placeholder = { Text("sk_…") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { vm.saveKey(context, key) },
                enabled = key.isNotBlank() && !vm.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Connect")
            }
            Text(
                "Get a free key at elevenlabs.io → Profile → API keys",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QuotaBanner(q: QuotaInfo) {
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    (q.tier.ifEmpty { "ElevenLabs" }) + " plan",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    "${q.remaining} / ${q.characterLimit} chars left",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            LinearProgressIndicator(
                progress = { 1f - q.usedFraction },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ------------------------------------------------------------------
// Shared: voice picker
// ------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoicePicker(vm: VoiceStudioViewModel) {
    var expanded by remember { mutableStateOf(false) }
    val voices = vm.voices
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = vm.selectedVoice?.displayLabel ?: if (vm.voicesLoading) "Loading voices…" else "Pick a voice",
            onValueChange = {},
            readOnly = true,
            label = { Text("Voice") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            voices.forEach { v ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(v.displayLabel)
                            Text(
                                v.category.ifEmpty { "custom" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        vm.selectVoice(v)
                        expanded = false
                    },
                )
            }
        }
    }
}

// ------------------------------------------------------------------
// Speak (TTS)
// ------------------------------------------------------------------

@Composable
private fun SpeakTab(vm: VoiceStudioViewModel) {
    var text by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(ElevenLabsApi.MODEL_TURBO) }
    var stability by remember { mutableStateOf(0.5f) }
    var similarity by remember { mutableStateOf(0.75f) }
    var style by remember { mutableStateOf(0f) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        VoicePicker(vm)
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text("What should it say?") },
            placeholder = { Text("Type or paste your script…") },
            minLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        Text("${text.length} characters", style = MaterialTheme.typography.bodySmall)

        ModelSelector(model) { model = it }

        SliderRow("Stability", stability, "More stable ↔ more expressive") { stability = it }
        SliderRow("Similarity", similarity, "Voice match strength") { similarity = it }
        SliderRow("Style", style, "Exaggeration (v2/v3 models)") { style = it }

        Button(
            onClick = {
                vm.speak(
                    text, model,
                    VoiceSettings(stability.toDouble(), similarity.toDouble(), style.toDouble()),
                    vm.selectedVoice,
                )
            },
            enabled = !vm.busy && text.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Generate speech")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelSelector(model: String, onPick: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val options = listOf(
        ElevenLabsApi.MODEL_TURBO to "Turbo — fastest, cheapest",
        ElevenLabsApi.MODEL_MULTILINGUAL to "Multilingual v2 — best quality, 32 languages",
        ElevenLabsApi.MODEL_ENGLISH_V3 to "English v3 — most expressive",
    )
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = options.firstOrNull { it.first == model }?.second ?: model,
            onValueChange = {},
            readOnly = true,
            label = { Text("Model") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (id, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        onPick(id)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SliderRow(label: String, value: Float, hint: String, onChange: (Float) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text("%.2f".format(value), style = MaterialTheme.typography.bodySmall)
        }
        Slider(value = value, onValueChange = onChange, modifier = Modifier.fillMaxWidth())
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ------------------------------------------------------------------
// Clone
// ------------------------------------------------------------------

@Composable
private fun CloneTab(vm: VoiceStudioViewModel) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    var samples by remember { mutableStateOf(listOf<File>()) }
    var recording by remember { mutableStateOf(false) }
    val recorder = remember { VoiceRecorder(context) }

    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && recorder.start()) recording = true
    }

    fun ensureMicThen(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) action()
        else micPerm.launch(Manifest.permission.RECORD_AUDIO)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Record 1–3 clear samples (10+ seconds each, no background noise). Cloning is instant.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Voice name") },
            placeholder = { Text("e.g. My Narrator") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!recording) {
                Button(onClick = {
                    ensureMicThen {
                        if (recorder.start()) recording = true
                    }
                }) { Text("● Record sample") }
            } else {
                Button(onClick = {
                    recorder.stop()?.let { samples = samples + it }
                    recording = false
                }) { Text("■ Stop") }
            }
        }
        if (recording) Text("Recording… speak clearly.", color = ForgeAccents.lightRed)

        if (samples.isNotEmpty()) {
            Text("${samples.size} sample(s):", style = MaterialTheme.typography.titleSmall)
            samples.forEachIndexed { i, f ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Sample ${i + 1} — ${f.length() / 1024} KB", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { samples = samples - f; f.delete() }) { Text("Remove") }
                }
            }
        }

        Button(
            onClick = { vm.cloneVoice(context, name, samples) },
            enabled = !vm.busy && samples.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Clone this voice")
        }
    }
}

// ------------------------------------------------------------------
// Change (speech-to-speech)
// ------------------------------------------------------------------

@Composable
private fun ChangeTab(vm: VoiceStudioViewModel) {
    val context = LocalContext.current
    var audioFile by remember { mutableStateOf<File?>(null) }
    var recording by remember { mutableStateOf(false) }
    val recorder = remember { VoiceRecorder(context) }

    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && recorder.start()) recording = true
    }
    val pickAudio = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            try {
                val f = File(context.cacheDir, "sts_in_${System.currentTimeMillis()}.m4a")
                context.contentResolver.openInputStream(it)?.use { ins -> f.outputStream().use { o -> ins.copyTo(o) } }
                if (f.length() > 0) audioFile = f
            } catch (_: Exception) { }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Turn any recording into the target voice — same words, different voice.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        VoicePicker(vm)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!recording) {
                OutlinedButton(onClick = {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        if (recorder.start()) recording = true
                    } else micPerm.launch(Manifest.permission.RECORD_AUDIO)
                }) { Text("● Record") }
            } else {
                OutlinedButton(onClick = {
                    recorder.stop()?.let { audioFile = it }
                    recording = false
                }) { Text("■ Stop") }
            }
            OutlinedButton(onClick = { pickAudio.launch("audio/*") }) { Text("Pick audio") }
        }
        audioFile?.let {
            Text("Input: ${it.name} (${it.length() / 1024} KB)", style = MaterialTheme.typography.bodySmall)
        }

        Button(
            onClick = { vm.changeVoice(audioFile!!, vm.selectedVoice) },
            enabled = !vm.busy && audioFile != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Change voice")
        }
    }
}

// ------------------------------------------------------------------
// SFX
// ------------------------------------------------------------------

@Composable
private fun SfxTab(vm: VoiceStudioViewModel) {
    var prompt by remember { mutableStateOf("") }
    var duration by remember { mutableStateOf(5f) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Describe any sound effect — whooshes, crowds, UI clicks, ambience.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = prompt,
            onValueChange = { prompt = it },
            label = { Text("Sound description") },
            placeholder = { Text("e.g. cinematic whoosh with deep bass drop") },
            minLines = 2,
            modifier = Modifier.fillMaxWidth(),
        )
        SliderRow("Duration", duration, "%.0f seconds".format(duration)) { duration = it }

        Button(
            onClick = { vm.makeSfx(prompt, duration.toDouble()) },
            enabled = !vm.busy && prompt.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Generate sound")
        }
    }
}

// ------------------------------------------------------------------
// Dub
// ------------------------------------------------------------------

private val DUB_LANGS = listOf(
    "es" to "Spanish", "hi" to "Hindi", "fr" to "French", "de" to "German",
    "pt" to "Portuguese", "it" to "Italian", "ja" to "Japanese", "ko" to "Korean",
    "zh" to "Chinese", "ar" to "Arabic", "ru" to "Russian", "tr" to "Turkish",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DubTab(vm: VoiceStudioViewModel) {
    val context = LocalContext.current
    var audioFile by remember { mutableStateOf<File?>(null) }
    var lang by remember { mutableStateOf(DUB_LANGS[0]) }
    var expanded by remember { mutableStateOf(false) }

    val pickAudio = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            try {
                val f = File(context.cacheDir, "dub_in_${System.currentTimeMillis()}.m4a")
                context.contentResolver.openInputStream(it)?.use { ins -> f.outputStream().use { o -> ins.copyTo(o) } }
                if (f.length() > 0) audioFile = f
            } catch (_: Exception) { }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Dub any audio into another language — same timing and emotion. " +
                "Tip: export a clip's audio first, then dub it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedButton(onClick = { pickAudio.launch("audio/*") }, modifier = Modifier.fillMaxWidth()) {
            Text(audioFile?.let { "Audio: ${it.name}" } ?: "Pick audio to dub")
        }

        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            OutlinedTextField(
                value = lang.second,
                onValueChange = {},
                readOnly = true,
                label = { Text("Target language") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(),
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DUB_LANGS.forEach { l ->
                    DropdownMenuItem(
                        text = { Text(l.second) },
                        onClick = {
                            lang = l
                            expanded = false
                        },
                    )
                }
            }
        }

        Button(
            onClick = { vm.startDub(context, audioFile!!, lang.first, lang.second) },
            enabled = !vm.busy && audioFile != null && vm.dubJob == null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Dub to ${lang.second}")
        }
    }
}

// ------------------------------------------------------------------
// Library
// ------------------------------------------------------------------

@Composable
private fun LibraryTab(vm: VoiceStudioViewModel) {
    val context = LocalContext.current
    if (vm.library.isEmpty()) {
        Text(
            "Nothing saved yet. Generate audio in any tab, then tap Keep to store it here on your device.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        vm.library.forEach { e ->
            Card {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(e.title, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${e.kind.uppercase()} · ${e.voiceName}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (vm.playingId == e.id) {
                        TextButton(onClick = { vm.stopPlayback() }) { Text("Stop") }
                    } else {
                        TextButton(onClick = { vm.playEntry(context, e) }) { Text("Play") }
                    }
                    TextButton(onClick = { vm.deleteEntry(context, e.id) }) { Text("Delete") }
                }
            }
        }
    }
}

// ------------------------------------------------------------------
// Generation result
// ------------------------------------------------------------------

@Composable
private fun ResultCard(vm: VoiceStudioViewModel, g: VoiceStudioViewModel.GeneratedAudio) {
    val context = LocalContext.current
    val previewId = "preview_last"
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Ready: ${g.title}", style = MaterialTheme.typography.titleSmall)
            Text(
                "${g.kind.uppercase()} · ${g.voiceName} · ${g.bytes.size / 1024} KB",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (vm.playingId == previewId) {
                    OutlinedButton(onClick = { vm.stopPlayback() }) { Text("Stop") }
                } else {
                    OutlinedButton(onClick = { vm.playBytes(g.bytes, previewId) }) { Text("Play") }
                }
                Button(onClick = { vm.keepLast(context) }) { Text("Keep") }
                TextButton(onClick = { vm.discardLast() }) { Text("Discard") }
            }
        }
    }
}
