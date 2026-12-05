package com.musicstudiopro.replacement

import com.musicstudiopro.soundpacks.IndianSoundCatalog
import com.musicstudiopro.soundpacks.SoundFontPresets
import java.io.File

/** Worker-thread discovery; only actual installed presets become selectable. */
object ReplacementPresetCatalog {
    data class Entry(val file: File, val preset: SoundFontPresets.Preset,
                     val categories: List<String>) {
        val kind get() = IndianSoundCatalog.playbackKind(preset.name, preset.bank)
        val percussion: Boolean get() = preset.bank == 128
        val bpmHint get() = IndianSoundCatalog.bpmHint(preset.name)
    }
    data class Result(val entries: List<Entry>, val rejected: List<String>)
    private fun reserved(file: File): Boolean = file.name.matches(Regex("(?i)(?:local-)?SSCANINDIA(?:-[0-9]+)?\\.sf2"))
    private fun fingerprint(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    fun discover(files: List<File>): Result {
        val entries = mutableListOf<Entry>()
        val rejected = mutableListOf<String>()
        // Identify byte-identical copies even when their filenames differ.
        val reservedFiles = files.filter { reserved(it) }
        val reservedSizes = reservedFiles.map { it.length() }.toSet() + 256616602L
        val reservedHashes = reservedFiles.mapNotNull { runCatching { fingerprint(it) }.getOrNull() }.toSet() +
            "50297f0182d4b67f27069ef477986b4fbc9c35a44ed4a358216512ff7e96d42d"
        for (file in files.distinctBy { it.absolutePath }) {
            if (reserved(file)) continue
            if (file.length() in reservedSizes) {
                val hash = runCatching { fingerprint(file) }.getOrNull()
                if (hash == null || hash in reservedHashes || reservedHashes.isEmpty()) continue
            }
            try {
                val presets = SoundFontPresets.read(file)
                require(presets.isNotEmpty())
                entries.addAll(presets.map { preset ->
                    Entry(file, preset, IndianSoundCatalog.categoriesFor(preset.name))
                })
            } catch (e: Exception) {
                rejected.add(file.name)
            }
        }
        return Result(entries.sortedWith(compareBy<Entry> { it.preset.name.lowercase(java.util.Locale.ROOT) }
            .thenBy { it.file.name }.thenBy { it.preset.bank }.thenBy { it.preset.program }), rejected)
    }
    fun choices(result: Result, percussion: Boolean, query: String = ""): List<Entry> =
        result.entries.filter { entry -> (if (percussion) entry.percussion else entry.preset.bank != 128) &&
            (query.isBlank() || entry.preset.name.contains(query, true) ||
                entry.categories.any { it.contains(query, true) } ||
                IndianSoundCatalog.matches(entry.preset.name, query)) }
}
