package com.musicstudiopro

/** Resolve classifier labels to real separation targets, never the mixed "other" stem. */
internal object InstrumentPreviewTarget {
    private val aliases = mapOf(
        "drum" to "drums", "drum-kit" to "drums", "bass-guitar" to "bass",
        "snare-drum" to "snare", "bass-drum" to "kick", "kick-drum" to "kick",
        "cymbal" to "cymbals", "hi-hat" to "hh", "hihat" to "hh", "ride-cymbal" to "ride", "crash-cymbal" to "crash",
        "synthesizer" to "synth", "fiddle" to "violin", "contrabass" to "double-bass",
        "french-horn" to "french-horn", "electric-piano" to "digital-piano",
        "vocals" to "vocal", "singing" to "vocal"
    )
    private val base = mapOf("bass" to "bass", "drums" to "drums", "guitar" to "guitar",
        "piano" to "piano", "vocal" to "vocals")

    fun resolve(label: String): String? {
        val normalized = label.lowercase(java.util.Locale.ROOT).trim().replace(Regex("[ _]+"), "-")
        val key = aliases[normalized] ?: normalized
        return when {
            key in FiveStemDrumEngine.names || key in Mdx23cDrumEngine.names -> key
            key == "bowed-strings" -> "bowed_strings"
            key in AdvancedStemPipeline.allTargets -> key
            else -> null
        }
    }

    fun baseName(target: String): String? = base[target]

    fun existingName(target: String, names: Set<String>): String? {
        val refined = if (target == "cymbals") target else AdvancedStemPipeline.outputName(target)
        val parent = baseName(target)
        return when {
            refined in names -> refined
            // Combined cymbals are not an isolated ride or crash. Do not label them as such.
            target in setOf("ride","crash") && "cymbals" in names -> "cymbals"
            parent != null && parent in names -> parent
            else -> null
        }
    }
}
