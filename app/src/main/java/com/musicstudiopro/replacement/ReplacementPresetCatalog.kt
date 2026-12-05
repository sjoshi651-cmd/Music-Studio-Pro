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
    fun discover(files: List<File>): Result {
        val entries = mutableListOf<Entry>()
        val rejected = mutableListOf<String>()
        for (file in files.distinctBy { it.absolutePath }) {
            if (file.name.matches(Regex("(?i)(?:local-)?SSCANINDIA(?:-[0-9]+)?\\.sf2"))) continue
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
