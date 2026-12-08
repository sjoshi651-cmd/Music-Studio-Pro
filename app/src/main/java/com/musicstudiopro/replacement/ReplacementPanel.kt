package com.musicstudiopro.replacement

import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** One non-destructive replacement session for an immutable set of aligned stems and MIDI files.
 * All file inspection and rendering runs on IO; the host owns playback and document export.
 */
class ReplacementPanel(
    private val activity: AppCompatActivity,
    private val parent: LinearLayout,
    originals: Map<String, File>,
    midi: Map<String, File>,
    private val frames: Long,
    private val canStart: () -> Boolean,
    private val busyChanged: (Boolean) -> Unit,
    private val status: (String) -> Unit,
    private val stopPlayback: () -> Unit,
    private val play: (File, File?, LinearLayout) -> Unit,
    private val export: (File) -> Unit,
    private val saveChoices: (List<ReplacementSession.Track>) -> Unit = {}
) {
    private val originals = originals.toSortedMap()
    private val midi = midi.toMap()
    private val session = ReplacementSession(this.originals.keys.toList(), originalsConfirmed = true)
    private val choices = mutableMapOf<ReplacementSession.Instrument, InstrumentSynthesis.Choice>()
    private val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val preview = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var job: Job? = null
    private var disposed = false
    private var finalMix: File? = null
    private var revision = 0L
    private val progressText = android.widget.TextView(activity).apply { textSize=15f }
    private val cancelButton = Button(activity).apply {
        text = "Cancel replacement operation"
        visibility = android.view.View.GONE
        setOnClickListener {
            isEnabled = false
            status("Cancelling at the next processing boundary...")
            job?.cancel()
        }
    }

    init {
        require(this.midi.keys.all { it in this.originals })
        parent.addView(TextView(activity).apply { text = "6. Replace instruments (experimental)" })
        parent.addView(TextView(activity).apply {
            text = "Only converted MIDI stems can be replaced. Originals are retained. Render each replacement before confirming it. Listening is optional; seek freely."
        })
        parent.addView(cancelButton)
        parent.addView(progressText)
        parent.addView(rows)
        parent.addView(preview)
        refresh()
    }

    fun dispose() {
        disposed = true
        revision++
        job?.cancel()
        parent.removeAllViews()
    }

    fun restoreChoices(saved: Map<String,ReplacementSession.Instrument>) {
        if (saved.isEmpty()) return
        worker("Restoring saved replacement choices...", { cancelled ->
            val synth = InstrumentSynthesis(activity.applicationContext)
            val available = synth.soundFonts(cancelled).associateBy { it.canonicalPath }
            saved.mapNotNull { (id,instrument) ->
                if (cancelled()) throw java.util.concurrent.CancellationException()
                if (id !in midi) return@mapNotNull null
                val file = runCatching { available[File(instrument.soundFontId).canonicalPath] }.getOrNull() ?: return@mapNotNull null
                val preset = runCatching { synth.presets(file).firstOrNull { it.bank==instrument.bank && it.program==instrument.program } }.getOrNull() ?: return@mapNotNull null
                Triple(id,instrument,InstrumentSynthesis.Choice(file,preset))
            }
        }) { restored ->
            for ((id,instrument,choice) in restored) {
                choices[instrument] = choice
                session.select(id,instrument)
            }
            refresh()
            status("Restored "+restored.size+"/"+saved.size+" replacement choices. Preview and confirm again; missing SoundFonts remain original.")
        }
    }

    private fun persistChoices() {
        runCatching { saveChoices(session.snapshot()) }.onFailure { status(it.message ?: "Could not save replacement choices") }
    }

    private fun usable() = !disposed && job?.isActive != true && canStart()

    private fun invalidatePreview() {
        revision++
        finalMix = null
        stopPlayback()
        preview.removeAllViews()
    }

    private fun button(container: LinearLayout, label: String, enabled: Boolean = true, action: () -> Unit) {
        container.addView(Button(activity).apply {
            text = label
            isEnabled = enabled
            setOnClickListener { if (usable()) action() }
        })
    }

    private fun refresh() {
        if (disposed) return
        rows.removeAllViews()
        for (track in session.snapshot()) {
            val id = track.id
            val instrument = track.instrument
            rows.addView(TextView(activity).apply {
                text = id + ": " + (instrument?.let { choices[it]?.preset?.name ?: "Replacement" } ?: "Original") +
                    if (track.confirmed) " — confirmed" else " — not confirmed"
            })
            if (id !in midi) continue
            button(rows, "Choose SoundFont for $id") { choose(id) }
            if (instrument != null) {
                button(rows, "Preview $id") { previewTrack(id) }
                button(rows, "Confirm $id", track.previewed && !track.confirmed) {
                    session.confirm(id)
                    invalidatePreview()
                    refresh()
                }
                button(rows, "Keep original $id") {
                    session.keepOriginal(id)
                    persistChoices()
                    invalidatePreview()
                    refresh()
                }
            }
        }
        button(rows, "Undo selection") {
            if (session.undo()) { persistChoices(); invalidatePreview(); refresh() }
        }
        button(rows, "Redo selection") {
            if (session.redo()) { persistChoices(); invalidatePreview(); refresh() }
        }
        button(rows, "7. Preview complete mix", session.readyForFinalMix()) { previewMix() }
        button(rows, "8. Export final WAV", session.readyForFinalMix() && finalMix?.isFile == true) {
            finalMix?.takeIf { session.readyForFinalMix() && AlignedWav.valid(it,44100,frames) }?.let(export)
                ?: status("Render the current full mix again before export.")
        }
    }

    private fun <T> worker(message: String, task: (() -> Boolean) -> T, done: (T) -> Unit) {
        if (!usable()) return
        busyChanged(true)
        cancelButton.visibility = android.view.View.VISIBLE
        cancelButton.isEnabled = true
        status(message)
        job = com.musicstudiopro.ProcessingProgress.launch(activity,activity.lifecycleScope,message,{ text ->
            if(!disposed) progressText.text=text
        }) {
            try {
                val running = kotlin.coroutines.coroutineContext[Job]
                val result = withContext(Dispatchers.IO) { runCatching { task { running?.isActive == false } } }
                if (!disposed) result.onSuccess(done).onFailure { status(it.message ?: "Replacement operation failed") }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!disposed) status("Replacement operation cancelled. Original audio and choices are retained.")
                throw e
            } finally {
                cancelButton.visibility = android.view.View.GONE
                busyChanged(false)
            }
        }
    }

    private fun choose(id: String) {
        worker("Reading installed SoundFonts...", { cancelled ->
            val synthesis = InstrumentSynthesis(activity.applicationContext)
            synthesis.soundFonts(cancelled).mapNotNull { file ->
                if (cancelled()) throw java.util.concurrent.CancellationException()
                val presets = runCatching { synthesis.presets(file) }.getOrDefault(emptyList())
                if (presets.isEmpty()) null else file to presets
            }
        }) { fonts ->
            if (fonts.isEmpty()) { status("No eligible SoundFonts. Import a standard SF2 in Instrument Library."); return@worker }
            AlertDialog.Builder(activity).setTitle("Choose SoundFont for $id")
                .setItems(fonts.map { it.first.name }.toTypedArray()) { _, index ->
                    if (!usable()) return@setItems
                    val (file, presets) = fonts[index]
                    AlertDialog.Builder(activity).setTitle("Choose instrument preset")
                        .setItems(presets.map { "${it.name} (bank ${it.bank}, program ${it.program})" }.toTypedArray()) { _, i ->
                            if (!usable()) return@setItems
                            val preset = presets[i]
                            val selected = ReplacementSession.Instrument(file.absolutePath, preset.bank, preset.program)
                            choices[selected] = InstrumentSynthesis.Choice(file, preset)
                            session.select(id, selected)
                            persistChoices()
                            invalidatePreview()
                            refresh()
                        }.setNegativeButton("Cancel", null).show()
                }.setNegativeButton("Cancel", null).show()
        }
    }

    private fun previewTrack(id: String) {
        val ticket = session.previewTicket(id)
        val instrument = ticket.instrument ?: return
        val choice = choices[instrument] ?: return
        val source = originals.getValue(id)
        val transcription = midi.getValue(id)
        invalidatePreview()
        val expected = revision
        worker("Rendering replacement preview for $id...", { cancelled ->
            ReplacementMixEngine(activity.applicationContext).render(
                mapOf(id to source), mapOf(id to ReplacementMixEngine.Replacement(transcription, choice)),
                frames, cancelled){ com.musicstudiopro.ProcessingProgress.report("Replacement preview",(it*100000).toLong(),100000) }
        }) { file ->
            if (expected != revision) return@worker
            if (disposed || !AlignedWav.valid(file,44100,frames) || !session.previewRendered(ticket)) {
                status("Replacement preview unavailable or stale.")
                return@worker
            }
            status("Replacement ready. Confirm $id or listen to any portion (optional).")
            refresh()
            play(file, source, preview)
        }
    }

    private fun previewMix() {
        val selection = session.finalSelection().mapNotNull { (id, instrument) ->
            instrument?.let { id to ReplacementMixEngine.Replacement(midi.getValue(id), choices.getValue(it)) }
        }.toMap()
        invalidatePreview()
        val expected = revision
        worker("Rendering aligned full mix...", { cancelled ->
            ReplacementMixEngine(activity.applicationContext).render(originals, selection, frames, cancelled){ com.musicstudiopro.ProcessingProgress.report("Full mix rendering",(it*100000).toLong(),100000) }
        }) { file ->
            if (expected != revision) return@worker
            if (disposed || !session.readyForFinalMix() || !AlignedWav.valid(file,44100,frames)) {
                status("Full mix unavailable or stale.")
                return@worker
            }
            finalMix = file
            status("Full mix ready. Export WAV now or listen to any portion (optional).")
            refresh()
            play(file, null, preview)
        }
    }
}
