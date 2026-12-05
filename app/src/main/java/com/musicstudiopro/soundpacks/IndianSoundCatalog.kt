package com.musicstudiopro.soundpacks

import java.util.Locale

/** Discovery metadata only: does not imply samples are installed or licensed. */
object IndianSoundCatalog {
    data class Category(val name: String, val instruments: List<String>)
    val categories = listOf(
        Category("Indian Classical", listOf("Sitar","Sarod","Santoor","Veena","Sarangi","Tanpura")),
        Category("Indian Percussion", listOf("Tabla","Dholak","Dhol","Naal","Pakhawaj","Mridangam","Kanjira","Duff")),
        Category("Indian Winds", listOf("Bansuri","Shehnai","Nadaswaram","Algoza")),
        Category("Indian Folk", listOf("Ektara","Tumbi","Ravanahatha","Khartal","Chimta","Manjira","Ghungroo")),
        Category("Bollywood Orchestra", listOf("Harmonium","Violin","Strings Ensemble","Brass","Flute","Piano")),
        Category("Modern Bollywood", listOf("Synth Bass","Electronic Drums","Synth Pad","Synth Lead")),
        Category("Cinematic Effects", listOf("Riser","Impact","Whoosh","Reverse Cymbal"))
    )
    val styles = linkedMapOf(
        "Classic Bollywood" to listOf("Sitar","Sarangi","Tabla","Strings Ensemble","Flute"),
        "90s Bollywood" to listOf("Dholak","Tabla","Bansuri","Strings Ensemble"),
        "Modern Bollywood" to listOf("Synth Bass","Electronic Drums","Dhol","Synth Pad"),
        "Punjabi and Bhangra" to listOf("Dhol","Tumbi","Algoza"),
        "Sufi and Qawwali" to listOf("Harmonium","Tabla","Dholak"),
        "Wedding and Garba" to listOf("Shehnai","Dhol","Naal","Manjira"),
        "Bollywood Cinematic" to listOf("Strings Ensemble","Brass","Riser","Impact","Whoosh")
    )
    private fun normalize(value: String) = value.lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9]+"), " ").trim()
    private val aliases = mapOf("tanpura" to listOf("tambura","tampura"),
        "bansuri" to listOf("bamboo flute","bansri"), "santoor" to listOf("santur"),
        "dholak" to listOf("dholki"), "shehnai" to listOf("shanai","shahnai"))
    fun matches(presetName: String, instrument: String): Boolean {
        val name = " " + normalize(presetName) + " "
        val terms = listOf(normalize(instrument)) + aliases[normalize(instrument)].orEmpty()
        return terms.any { it.isNotBlank() && name.contains(" " + it + " ") }
    }
    fun categoriesFor(presetName: String): List<String> = categories.filter { category ->
        category.instruments.any { matches(presetName, it) }
    }.map { it.name }
}
