package io.github.rustys90.clipforge.voice

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * On-device library of generated voice audio.
 *
 * Files live in filesDir/voice_library/<id>.mp3; metadata in
 * SharedPreferences "clipforge_voice_lib" (capped at 200 entries).
 */
object VoiceLibrary {

    private const val PREFS = "clipforge_voice_lib"
    private const val KEY_ITEMS = "items"
    private const val MAX_ITEMS = 200

    data class Entry(
        val id: String,
        val title: String,
        val kind: String, // tts | clone-sample | changed | sfx | dubbed
        val voiceName: String,
        val createdAt: Long,
    )

    fun dir(context: Context): File = File(context.filesDir, "voice_library").apply { mkdirs() }

    fun fileFor(context: Context, id: String): File = File(dir(context), "$id.mp3")

    /** Save generated MP3 bytes; returns the entry. */
    fun save(context: Context, bytes: ByteArray, title: String, kind: String, voiceName: String): Entry {
        val id = "v_${System.currentTimeMillis()}"
        fileFor(context, id).writeBytes(bytes)
        val entry = Entry(id, title.take(80), kind, voiceName.take(40), System.currentTimeMillis())
        val items = read(context).toMutableList()
        items.add(0, entry)
        while (items.size > MAX_ITEMS) {
            val dropped = items.removeLast()
            try { fileFor(context, dropped.id).delete() } catch (_: Exception) { }
        }
        write(context, items)
        return entry
    }

    fun read(context: Context): List<Entry> {
        val out = ArrayList<Entry>()
        try {
            val arr = JSONArray(
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_ITEMS, "[]") ?: "[]"
            )
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Entry(
                        o.optString("id"), o.optString("title"), o.optString("kind"),
                        o.optString("voiceName"), o.optLong("createdAt"),
                    )
                )
            }
        } catch (e: Exception) {
            Log.w("VoiceLibrary", "read failed", e)
        }
        return out
    }

    fun delete(context: Context, id: String) {
        try { fileFor(context, id).delete() } catch (_: Exception) { }
        write(context, read(context).filter { it.id != id })
    }

    fun clear(context: Context) {
        try { dir(context).listFiles()?.forEach { it.delete() } } catch (_: Exception) { }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_ITEMS).apply()
    }

    private fun write(context: Context, items: List<Entry>) {
        val arr = JSONArray()
        for (e in items) {
            arr.put(
                JSONObject()
                    .put("id", e.id).put("title", e.title).put("kind", e.kind)
                    .put("voiceName", e.voiceName).put("createdAt", e.createdAt)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ITEMS, arr.toString()).apply()
    }
}
