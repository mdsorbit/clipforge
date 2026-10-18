package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log
import java.io.File
import java.util.zip.ZipFile

/**
 * Manages yt-dlp plugin files for the on-device PO Token provider.
 *
 * The `clipforge_pot.zip` plugin ships in the APK's assets
 * (`app/src/main/assets/plugins/clipforge_pot.zip`). [ensurePlugins] copies it
 * into the app's files dir and extracts `clipforge_pot.py` beside it — the
 * returned directory is what [YtDlpEngine.DownloadStrategy.pluginDir] expects
 * (passed to yt-dlp as `--plugin-dirs`).
 *
 * Re-copies and re-extracts only when the bundled zip actually changed
 * (compared by content), so repeated app starts cost one small file read.
 */
object PluginManager {

    private const val TAG = "PluginManager"
    private const val ASSET_PATH = "plugins/clipforge_pot.zip"
    private const val ZIP_NAME = "clipforge_pot.zip"
    private const val PY_NAME = "clipforge_pot.py"

    /**
     * Copies the plugin zip from assets to `filesDir/plugins/` and extracts
     * the provider module beside it. Returns the plugins directory, or null
     * on any failure (never throws).
     */
    fun ensurePlugins(context: Context): File? {
        return try {
            val dir = File(context.filesDir, "plugins").apply { mkdirs() }
            val zipFile = File(dir, ZIP_NAME)
            val changed = copyAssetIfChanged(context, zipFile)
            extractModule(zipFile, dir, changed)
            dir
        } catch (e: Exception) {
            Log.w(TAG, "ensurePlugins failed: ${e.message}")
            null
        }
    }

    /**
     * Builds the extractor-args fragment that selects our provider and points
     * it at the localhost [PotServer]. The caller appends it to the `youtube:`
     * extractor-args string (semicolon-separated), e.g.
     * `youtube:player_skip=webpage,configs;youtubepot-clipforge:base_url=http://127.0.0.1:PORT`.
     */
    fun providerExtractorArg(port: Int): String =
        "youtubepot-clipforge:base_url=http://127.0.0.1:$port"

    // ------------------------------------------------------------------ internals

    /** Copies the asset zip to [dest] unless identical content is already there. */
    private fun copyAssetIfChanged(context: Context, dest: File): Boolean {
        val assetBytes = context.assets.open(ASSET_PATH).use { it.readBytes() }
        if (dest.isFile && dest.length() == assetBytes.size.toLong()) {
            if (dest.readBytes().contentEquals(assetBytes)) return false
        }
        dest.writeBytes(assetBytes)
        Log.i(TAG, "plugin zip updated (${assetBytes.size} bytes)")
        return true
    }

    /** Unzips [PY_NAME] next to the zip when the zip changed or the module is missing. */
    private fun extractModule(zipFile: File, dir: File, changed: Boolean) {
        val pyFile = File(dir, PY_NAME)
        if (!changed && pyFile.isFile) return
        ZipFile(zipFile).use { zip ->
            val entry = zip.getEntry(PY_NAME)
                ?: throw IllegalStateException("$PY_NAME missing from plugin zip")
            zip.getInputStream(entry).use { input ->
                pyFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        Log.i(TAG, "extracted $PY_NAME (${pyFile.length()} bytes)")
    }
}
