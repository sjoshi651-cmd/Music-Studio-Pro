package com.musicstudiopro.replacement

import android.content.Context
import java.io.File
import java.util.concurrent.CancellationException

/** Worker-thread rendering. Melodic MIDI must be supplied by the existing conversion pipeline. */
class ReplacementPreviewRenderer(private val context: Context) {
    data class PairAudio(val original: File, val modified: File, val frames: Long)
    fun render(originals: Map<String, File>, request: FullMixPreview.Request,
               choices: Map<String, InstrumentSynthesis.Choice>, melodicMidi: Map<String, File>,
               percussionNotes: Map<String, Int>, cancelled: () -> Boolean = { false },
               progress: (Double) -> Unit = {}): PairAudio {
        require(originals.isNotEmpty())
        require(request.tracks.map { it.id }.toSet() == originals.keys)
        require(choices.keys == request.tracks.filter { it.instrument != null }.map { it.id }.toSet())
        val frames = (originals.values.first().length()-44)/4
        require(frames > 0 && originals.values.all { it.length() == 44+frames*4 })
        val work = File(context.cacheDir, "preview-midi-"+java.util.UUID.randomUUID())
        check(work.mkdirs())
        var original: File? = null
        var modified: File? = null
        try {
            val replacements = linkedMapOf<String, ReplacementMixEngine.Replacement>()
            for ((id, choice) in choices) {
                if (cancelled()) throw CancellationException()
                val selected = requireNotNull(request.tracks.first { it.id == id }.instrument)
                require(choice.soundFont.absolutePath == selected.soundFontId &&
                    choice.preset.bank == selected.bank && choice.preset.program == selected.program)
                replacements[id] = if (choice.preset.bank == 128) {
                    val note = requireNotNull(percussionNotes[id]) { "Choose percussion note for $id" }
                    PercussionReplacement.prepare(originals.getValue(id), choice, note,
                        File(work, "drum-${replacements.size}.mid"), cancelled)
                } else {
                    val midi = requireNotNull(melodicMidi[id]) { "Convert $id to MIDI first" }
                    require(midi.isFile && midi.length() > 0)
                    ReplacementMixEngine.Replacement(midi, choice)
                }
            }
            val engine = ReplacementMixEngine(context)
            val a = engine.render(originals, emptyMap(), frames, cancelled) { progress(it*0.4) }
            original = a
            val b = engine.render(originals, replacements, frames, cancelled) { progress(0.4+it*0.6) }
            modified = b
            if (cancelled()) throw CancellationException()
            return PairAudio(a, b, frames)
        } catch (e: Throwable) {
            original?.delete()
            modified?.delete()
            throw e
        } finally { work.deleteRecursively() }
    }
}
