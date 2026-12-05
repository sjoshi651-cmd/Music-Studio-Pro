package com.musicstudiopro.replacement

import java.io.File

object PercussionReplacement {
    fun prepare(stem: File, choice: InstrumentSynthesis.Choice, note: Int,
                midi: File, cancelled: () -> Boolean = { false }): ReplacementMixEngine.Replacement {
        require(choice.preset.bank == 128) { "Select a percussion kit" }
        require(note in 0..127)
        val hits = PercussionOnsetDetector.detect(stem, note, cancelled)
        require(hits.isNotEmpty()) { "No percussion hits detected; keep original stem" }
        if (cancelled()) throw java.util.concurrent.CancellationException()
        PercussionMidiWriter.write(hits, midi)
        return ReplacementMixEngine.Replacement(midi, choice)
    }
}
