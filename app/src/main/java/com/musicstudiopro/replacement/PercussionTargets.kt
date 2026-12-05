package com.musicstudiopro.replacement

/** General MIDI note choices; custom SoundFonts may use different mappings. */
object PercussionTargets {
    data class Target(val label: String, val note: Int)
    fun choices(stem: String): List<Target> = when (stem.lowercase(java.util.Locale.ROOT)) {
        "kick", "bass-drum" -> listOf(Target("Acoustic bass drum",35), Target("Bass drum",36))
        "snare", "snare-drum" -> listOf(Target("Acoustic snare",38), Target("Electric snare",40), Target("Side stick",37))
        "cymbals", "cymbal", "hi-hat" -> listOf(Target("Closed hi-hat",42), Target("Open hi-hat",46), Target("Crash",49), Target("Ride",51))
        "toms", "tom" -> listOf(Target("Low tom",45), Target("Mid tom",47), Target("High tom",50))
        else -> emptyList()
    }
}
