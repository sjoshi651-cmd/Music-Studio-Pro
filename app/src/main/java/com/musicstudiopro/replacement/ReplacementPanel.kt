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
    private val saveChoices: (List<ReplacementSession.Track>) -> Unit = {},
    private val invalidateApprovedExport: () -> Unit = {},
    initialLastPreset: ReplacementSession.Instrument? = null,
    private val presetSelected: (ReplacementSession.Instrument) -> Unit = {},
    initialBestHistory: Map<String,BestInstrumentHistory> = emptyMap(),
    private val bestHistoryChanged: (Map<String,BestInstrumentHistory>) -> Unit = {}
) {
    private val originals = originals.toSortedMap()
    private val midi = midi.toMutableMap()
    private val included = this.originals.keys.toMutableSet()
    private val groupSelected = mutableSetOf<String>()
    private val groupPreview = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var selectionVisible = false
    private var lastPreset = initialLastPreset
    private val bestHistory=initialBestHistory.filterKeys { it in midi }.toMutableMap()
    fun bestHistorySnapshot()=bestHistory.toMap()
    fun tracksSnapshot() = session.snapshot()
    fun includedSnapshot() = included.toSet()
    fun selectionWasVisible() = selectionVisible
    fun addMidi(files: Map<String,File>) {
        require(files.keys.all { it in originals } && files.values.all { com.musicstudiopro.MidiWriter.isComplete(it) })
        require(files.all { (id,file) -> midi[id]?.let { it == file } ?: true })
        midi.putAll(files)
        refresh()
    }
    fun restoreMixSelection(ids: Set<String>, visible: Boolean) {
        require(ids.all { it in originals })
        included.clear(); included.addAll(ids); selectionVisible = visible
        invalidatePreview(); refresh()
    }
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
        parent.addView(groupPreview)
        parent.addView(preview)
        refresh()
    }

    fun dispose() {
        disposed = true
        revision++
        job?.cancel()
        parent.removeAllViews()
    }

    fun restoreChoices(saved: Map<String,ReplacementSession.Instrument>, confirmed: Set<String> = emptySet()) {
        if (saved.isEmpty()) return
        worker("Restoring saved replacement choices...", { cancelled ->
            val synth = InstrumentSynthesis(activity.applicationContext)
            val available = synth.soundFonts(cancelled).associateBy { it.canonicalPath }
            saved.mapNotNull { (id,instrument) ->
                if (cancelled()) throw java.util.concurrent.CancellationException()
                if (id !in midi) return@mapNotNull null
                val file = runCatching { available[File(instrument.soundFontId).canonicalPath] }.getOrNull() ?: return@mapNotNull null
                val preset = runCatching { synth.presets(file).firstOrNull { it.bank==instrument.bank && it.program==instrument.program } }.getOrNull() ?: return@mapNotNull null
                val choice = InstrumentSynthesis.Choice(file,preset)
                val verified = id in confirmed && runCatching {
                    val rendered = ReplacementMixEngine(activity.applicationContext).render(mapOf(id to originals.getValue(id)),
                        mapOf(id to ReplacementMixEngine.Replacement(midi.getValue(id),choice)),frames,cancelled)
                    AlignedWav.valid(rendered,44100,frames)
                }.getOrDefault(false)
                Triple(id,instrument,choice to verified)
            }
        }) { restored ->
            for ((id,instrument) in saved) if (id in midi) session.select(id,instrument)
            for ((id,instrument,result) in restored) {
                choices[instrument] = result.first
                if (result.second && session.previewRendered(session.previewTicket(id))) session.confirm(id)
            }
            persistChoices()
            refresh()
            status("Restored "+restored.size+"/"+saved.size+" choices. Unavailable or unverified replacements need a new SoundFont selection or preview.")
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
        groupPreview.removeAllViews()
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
            rows.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(activity).apply {
                    text = id + ": " + (instrument?.let { choices[it]?.preset?.name ?: "Replacement" } ?: "Original") +
                        if (track.confirmed) " — confirmed" else " — not confirmed"
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                if (id in midi) addView(CheckBox(activity).apply {
                    text = "Group"
                    contentDescription = "$id MIDI group playback"
                    isChecked = id in groupSelected
                    setOnCheckedChangeListener { check, checked ->
                        if (!usable()) {
                            if (checked != (id in groupSelected)) check.isChecked = id in groupSelected
                            return@setOnCheckedChangeListener
                        }
                        if (checked == (id in groupSelected)) return@setOnCheckedChangeListener
                        if (checked) groupSelected.add(id) else groupSelected.remove(id)
                        if (groupPreview.childCount > 0) {
                            stopPlayback()
                            groupPreview.removeAllViews()
                        }
                        status("Group selection changed. Play Group to hear the selected MIDI tracks.")
                    }
                })
            })
            if (id !in midi) continue
            button(rows, "Replace with Best Instrument — $id") { best(id) }
            button(rows, "Choose SoundFont for $id") { choose(id) }
            if (instrument != null) {
                button(rows, "Preview $id") { previewTrack(id) }
                button(rows, "Confirm $id", track.previewed && !track.confirmed) {
                    session.confirm(id)
                    persistChoices()
                    invalidatePreview()
                    refresh()
                }
            }
            button(rows, "Keep original $id") {
                if(runCatching { invalidateApprovedExport() }.isFailure) { status("Cannot invalidate previous approved export.");return@button }
                session.keepOriginal(id)
                persistChoices()
                invalidatePreview()
                refresh()
                status("Original $id confirmed.")
            }
        }
        if (midi.isNotEmpty()) {
            rows.addView(TextView(activity).apply { text = "Group audition: select converted MIDI tracks on the right. Original and replacement choices can play together without confirmation." })
            button(rows, "Play Group") { previewGroup() }
        }
        button(rows, "Undo selection") {
            if (session.undo()) { persistChoices(); invalidatePreview(); refresh() }
        }
        button(rows, "Redo selection") {
            if (session.redo()) { persistChoices(); invalidatePreview(); refresh() }
        }
        button(rows, if (selectionVisible) "7. Preview updated mix" else "7. Preview complete mix", session.readyForFinalMix() && included.isNotEmpty()) { previewMix() }
        if (selectionVisible) {
            rows.addView(TextView(activity).apply { text = "Select instruments for final export" })
            for (track in session.snapshot()) {
                rows.addView(CheckBox(activity).apply {
                    text = track.id + if (track.instrument != null) " — Replaced SoundFont" else " — Original audio"
                    isChecked = track.id in included
                    setOnCheckedChangeListener { check, checked ->
                        if (!usable()) {
                            if (checked != (track.id in included)) check.isChecked = track.id in included
                            return@setOnCheckedChangeListener
                        }
                        if (checked == (track.id in included)) return@setOnCheckedChangeListener
                        if (runCatching { invalidateApprovedExport() }.isFailure) {
                            status("Cannot invalidate previous approved export."); check.isChecked = track.id in included; return@setOnCheckedChangeListener
                        }
                        if (checked) included.add(track.id) else included.remove(track.id)
                        invalidatePreview(); refresh()
                        status("Selection changed. Preview updated mix before export.")
                    }
                })
            }
            button(rows,"Select all export tracks") { if (runCatching { invalidateApprovedExport() }.isSuccess) { included.addAll(originals.keys); invalidatePreview(); refresh() } else status("Cannot invalidate previous approved export.") }
            button(rows,"Clear all export tracks") { if (runCatching { invalidateApprovedExport() }.isSuccess) { included.clear(); invalidatePreview(); refresh() } else status("Cannot invalidate previous approved export.") }
        }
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

    private fun best(id:String,restart:Boolean=false) {
        val prior=if(restart)null else bestHistory[id]
        if(prior!=null && prior.remaining(prior.ranked.toSet()).isEmpty()) {
            offerRestart(id);return
        }
        val source=originals.getValue(id);val transcription=midi.getValue(id)
        worker("Finding next best instrument for $id...",{ cancelled ->
            BestInstrumentEngine(activity.applicationContext).next(id,source,transcription,frames,prior,cancelled)
        }) { result ->
            val candidate=result.candidate;val file=result.preview
            if(candidate==null || file==null) {
                bestHistory[id]=result.history
                bestHistoryChanged(bestHistorySnapshot());persistChoices()
                status("No more playable matching presets. Previous selection retained.")
                offerRestart(id)
                return@worker
            }
            if(!AlignedWav.valid(file,44100,frames)) { status("AI replacement render invalid. Previous choice retained.");return@worker }
            if(runCatching { invalidateApprovedExport() }.isFailure) {
                status("Cannot invalidate previous approved export.");return@worker
            }
            session.select(id,candidate.instrument,force=true)
            choices[candidate.instrument]=candidate.choice
            check(session.previewRendered(session.previewTicket(id)))
            bestHistory[id]=result.history
            bestHistoryChanged(bestHistorySnapshot())
            lastPreset=candidate.instrument;presetSelected(candidate.instrument)
            persistChoices();invalidatePreview();refresh()
            val rank=result.history.ranked.indexOf(candidate.instrument)+1
            status("AI match $rank/"+result.history.ranked.size+": "+candidate.choice.preset.name+" — preview or confirm; press again for next best.")
            play(file,source,preview)
        }
    }
    private fun offerRestart(id:String) {
        if(disposed)return
        AlertDialog.Builder(activity).setTitle("Matching presets exhausted")
            .setMessage("Keep the current selection, choose a SoundFont manually, or rank the available presets again from the beginning.")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Start again") { _,_ -> if(usable()) best(id,true) }
            .show()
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
            val previous=PresetMemory.rememberedFont(fonts,lastPreset)
            if(previous>=0) showPresets(id,fonts,previous) else showFonts(id,fonts)
        }
    }

    private fun showFonts(id:String,fonts:List<Pair<File,List<com.musicstudiopro.soundpacks.SoundFontPresets.Preset>>>) {
        if(disposed)return
        AlertDialog.Builder(activity).setTitle("Choose SoundFont for $id")
            .setItems(fonts.map { it.first.name }.toTypedArray()) { _,index ->
                if(usable()) showPresets(id,fonts,index)
            }.setNegativeButton("Cancel",null).show()
    }

    private fun showPresets(id:String,fonts:List<Pair<File,List<com.musicstudiopro.soundpacks.SoundFontPresets.Preset>>>,fontIndex:Int) {
        if(disposed)return
        val (file,presets)=fonts[fontIndex]
        var checked=PresetMemory.checkedIndex(file,presets,lastPreset)
        val dialog=AlertDialog.Builder(activity).setTitle("Choose instrument preset")
            .setSingleChoiceItems(presets.map { "${it.name} (bank ${it.bank}, program ${it.program})" }.toTypedArray(),checked) { d,i ->
                checked=i
                (d as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled=true
            }
            .setNegativeButton("Back") { _,_ -> if(usable()) showFonts(id,fonts) }
            .setNeutralButton("Cancel",null)
            .setPositiveButton("Select") { _,_ ->
                if(!usable() || checked !in presets.indices)return@setPositiveButton
                if(!file.isFile) { status("SoundFont is no longer installed. Choose another SoundFont."); return@setPositiveButton }
                if(runCatching { invalidateApprovedExport() }.isFailure) {
                    status("Cannot invalidate previous approved export.");return@setPositiveButton
                }
                val preset=presets[checked]
                val selected=ReplacementSession.Instrument(file.absolutePath,preset.bank,preset.program)
                choices[selected]=InstrumentSynthesis.Choice(file,preset)
                session.select(id,selected)
                lastPreset=selected
                presetSelected(selected)
                persistChoices()
                invalidatePreview()
                refresh()
            }.create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled=checked in presets.indices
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

    private fun previewGroup() {
        if (groupSelected.isEmpty()) {
            status("Tick one or more MIDI Group checkboxes first.")
            return
        }
        val ids = groupSelected.toSet()
        val active = originals.filterKeys { it in ids }
        val selection = runCatching {
            session.groupSelection(ids).mapNotNull { (id, instrument) ->
                instrument?.let {
                    val choice = choices[it] ?: error("Choose an available SoundFont for $id before group playback.")
                    id to ReplacementMixEngine.Replacement(midi.getValue(id), choice)
                }
            }.toMap()
        }.getOrElse { status(it.message ?: "Group selection unavailable"); return }
        // Audition is deliberately independent of final mix, confirmation and export approval.
        stopPlayback()
        preview.removeAllViews()
        groupPreview.removeAllViews()
        val expected = revision
        worker("Preparing synchronized MIDI group...", { cancelled ->
            ReplacementMixEngine(activity.applicationContext).render(active, selection, frames, cancelled) {
                com.musicstudiopro.ProcessingProgress.report("MIDI group rendering",(it*100000).toLong(),100000)
            }
        }) { file ->
            if (disposed || expected != revision || ids != groupSelected || !AlignedWav.valid(file,44100,frames)) {
                status("Group preview unavailable or stale.")
                return@worker
            }
            status("MIDI group ready. Play, pause or seek all selected tracks together.")
            play(file, null, groupPreview)
            button(groupPreview, "Stop Group") { stopPlayback() }
        }
    }

    private fun previewMix() {
        val active = com.musicstudiopro.ProjectTrackState.includedTracks(originals,included)
        if (active.isEmpty()) return
        val selection = session.finalSelection().filterKeys { it in active }.mapNotNull { (id, instrument) ->
            instrument?.let { id to ReplacementMixEngine.Replacement(midi.getValue(id), choices.getValue(it)) }
        }.toMap()
        invalidatePreview()
        val expected = revision
        worker("Rendering aligned full mix...", { cancelled ->
            ReplacementMixEngine(activity.applicationContext).render(active, selection, frames, cancelled){ com.musicstudiopro.ProcessingProgress.report("Full mix rendering",(it*100000).toLong(),100000) }
        }) { file ->
            if (expected != revision) return@worker
            if (disposed || !session.readyForFinalMix() || !AlignedWav.valid(file,44100,frames)) {
                status("Full mix unavailable or stale.")
                return@worker
            }
            finalMix = file
            selectionVisible = true
            status("Full mix ready. Export WAV now or listen to any portion (optional).")
            refresh()
            play(file, null, preview)
        }
    }
}
