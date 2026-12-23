package com.musicstudiopro.replacement

import android.widget.*
import android.text.TextWatcher
import android.text.Editable
import com.musicstudiopro.soundpacks.InstrumentLabels
import com.musicstudiopro.soundpacks.FavoritePresetStore
import com.musicstudiopro.soundpacks.PresetBrowserCatalog
import com.musicstudiopro.soundpacks.PresetBrowserCatalog.Entry
import com.musicstudiopro.soundpacks.PresetBrowserCatalog.Sort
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
    private val bestHistoryChanged: (Map<String,BestInstrumentHistory>) -> Unit = {},
    private val playInline: (File, LinearLayout) -> Unit = { file,container -> play(file,null,container) },
    private val songBpm: () -> Double? = { null }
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
    fun groupSnapshot() = groupSelected.toSet()
    fun restoreGroup(ids:Set<String>){groupSelected.clear();groupSelected.addAll(ids.intersect(midi.keys));refresh()}
    fun selectionWasVisible() = selectionVisible
    internal fun inheritUnchanged(previous:ReplacementPanel,ids:Set<String>,newIncluded:Set<String>,visible:Boolean) {
        require(previous.disposed && !disposed)
        require(ids.all{it in originals && originals[it]==previous.originals[it] && midi[it]==previous.midi[it]})
        require(newIncluded.all{it in originals})
        val saved=previous.session.snapshot().filter{it.id in ids}
        session.inheritUnchanged(saved)
        for(track in saved)track.instrument?.let{instrument->previous.choices[instrument]?.let{choices[instrument]=it}}
        groupSelected.addAll(previous.groupSelected.intersect(ids).intersect(midi.keys))
        included.clear();included.addAll(newIncluded);selectionVisible=visible
        invalidatePreview();refresh()
    }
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
    private var browser: AlertDialog? = null
    private var finalMix: File? = null
    // Rendered, session-only audio. The immutable project's SF2 recipes and
    // original stem files are never rewritten to represent an SFZ instrument.
    private var sfzDrum:File?=null
    private var sfzDrumName:String?=null
    private var drumMidi:File?=null
    private var drumDialog:AlertDialog?=null
    private var candidateDrum:File?=null
    fun hasSfzDrumReplacement()=sfzDrum!=null
    private fun clearSfzDrum(){
        if(sfzDrum!=null||candidateDrum!=null)stopPlayback()
        sfzDrum?.delete();sfzDrum=null;sfzDrumName=null
        candidateDrum?.delete();candidateDrum=null
    }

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
            text = "Replace converted MIDI stems or transcribe the original drums for SFZ kits. Originals are retained. Render each replacement before confirming it."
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
        browser?.dismiss()
        drumDialog?.dismiss()
        clearSfzDrum()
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
        if("drums" in originals) {
            val summary=sfzDrumName
            button(rows,if(summary==null)"AI Drum Transcription / SFZ Drum Kit Replacement" else "Change SFZ Drum Kit — "+summary){chooseDrumKit()}
            if(summary!=null){
                rows.addView(TextView(activity).apply{text="SFZ replacement is active for final WAV export in this session. Saved and cloud projects retain their original drums."})
                button(rows,"Undo SFZ Drum Replacement"){
                    if(runCatching{invalidateApprovedExport()}.isFailure){status("Cannot invalidate previous export");return@button}
                    clearSfzDrum();invalidatePreview();refresh();status("Original drums restored.")
                }
            }
        }
        for (track in session.snapshot()) {
            val id = track.id
            val instrument = track.instrument
            val sfzApplied=id=="drums" && sfzDrum!=null
            rows.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(activity).apply {
                    text = InstrumentLabels.label(id) + ": " + (if(sfzApplied)"SFZ — "+sfzDrumName else instrument?.let { choices[it]?.preset?.let { preset -> InstrumentLabels.icon(preset.name,preset.bank,preset.program)+" "+preset.name } ?: "Replacement" } ?: "Original") +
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
            if (id !in midi || sfzApplied) continue
            button(rows, "Replace with Best Instrument — "+InstrumentLabels.label(id)) { best(id) }
            button(rows, "Choose SoundFont for "+InstrumentLabels.label(id)) { choose(id) }
            if (instrument != null) {
                button(rows, "Preview "+InstrumentLabels.label(id)) { previewTrack(id) }
                button(rows, "Confirm "+InstrumentLabels.label(id), track.previewed && !track.confirmed) {
                    session.confirm(id)
                    persistChoices()
                    invalidatePreview()
                    refresh()
                }
            }
            button(rows, "Keep original "+InstrumentLabels.label(id)) {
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
            if (sfzDrum!=null){
                if(runCatching{invalidateApprovedExport()}.isFailure){status("Cannot invalidate previous export");return@button}
                clearSfzDrum();invalidatePreview();refresh();status("SFZ drum replacement undone.")
            }
            else if (session.undo()) { persistChoices(); invalidatePreview(); refresh() }
        }
        button(rows, "Redo selection") {
            if (sfzDrum!=null){status("Undo SFZ drums first to redo SF2 selections.")}
            else if (session.redo()) { persistChoices(); invalidatePreview(); refresh() }
        }
        button(rows, if (selectionVisible) "7. Preview updated mix" else "7. Preview complete mix", session.readyForFinalMix() && included.isNotEmpty()) { previewMix() }
        if (selectionVisible) {
            rows.addView(TextView(activity).apply { text = "Select instruments for final export" })
            for (track in session.snapshot()) {
                rows.addView(CheckBox(activity).apply {
                    text = InstrumentLabels.label(track.id) + if(track.id=="drums"&&sfzDrum!=null) " — Replaced SFZ drums" else if (track.instrument != null) " — Replaced SoundFont" else " — Original audio"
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

    private fun <T> worker(message: String, task: (() -> Boolean) -> T, onError: ((String) -> Unit)? = null, done: (T) -> Unit) {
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
                if (!disposed) result.onSuccess(done).onFailure { val message=it.message ?: "Replacement operation failed"; status(message); onError?.invoke(message) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!disposed) { status("Replacement operation cancelled. Original audio and choices are retained."); onError?.invoke("Preview cancelled") }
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
            status("AI match $rank/"+result.history.ranked.size+": "+InstrumentLabels.label(candidate.choice.preset.name)+" — preview or confirm; press again for next best.")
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

    private fun choose(id:String) {
        worker("Reading installed SoundFonts...", { cancelled ->
            val synthesis=InstrumentSynthesis(activity.applicationContext)
            val fonts=synthesis.soundFonts(cancelled).mapNotNull { file ->
                if(cancelled()) throw java.util.concurrent.CancellationException()
                val presets=runCatching { synthesis.presets(file) }.getOrDefault(emptyList())
                if(presets.isEmpty()) null else file to presets
            }
            PresetBrowserCatalog.entries(fonts,com.musicstudiopro.soundpacks.SoundPackManager(activity.applicationContext)::displayName)
        }) { entries ->
            if(entries.isEmpty()) {status("No eligible SoundFonts. Import a standard SF2 in Instrument Library.");return@worker}
            showBrowser(id,entries)
        }
    }

    private fun showBrowser(id:String,entries:List<Entry>) {
        if(disposed)return
        browser?.dismiss()
        val root=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL;setPadding(16,8,16,8)}
        val search=EditText(activity).apply {hint="Search instrument presets in all SF2";setSingleLine(true)}
        root.addView(search)
        val sorts=Sort.values()
        val sort=Spinner(activity).apply {
            adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,sorts.map {it.label})
            contentDescription="Sort by name, date or size"
        }
        root.addView(sort)
        val nav=LinearLayout(activity).apply {orientation=LinearLayout.HORIZONTAL}
        val back=Button(activity).apply {text="SoundFonts"}
        val browse=Button(activity).apply {text="Browse by Instrument"}
        val favorites=Button(activity).apply {text="♥ Favorites"}
        val favoriteStore=FavoritePresetStore(activity.applicationContext)
        var favoriteKeys=favoriteStore.keys()
        nav.addView(back,LinearLayout.LayoutParams(0,-2,1f));nav.addView(browse,LinearLayout.LayoutParams(0,-2,1f))
        root.addView(nav)
        root.addView(favorites)
        val categories=PresetBrowserCatalog.categories(entries)
        val counts=entries.groupingBy {it.category}.eachCount()
        val categoryPicker=Spinner(activity,Spinner.MODE_DROPDOWN).apply {
            val options=listOf("All Instruments")+categories.map {
                InstrumentLabels.iconForCategory(it)+" "+it+" ("+(counts[it]?:0)+")"
            }
            adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_item,options).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            contentDescription="Instrument category"
            visibility=android.view.View.GONE
        }
        root.addView(categoryPicker)
        val remembered=Button(activity).apply {visibility=android.view.View.GONE}
        root.addView(remembered)
        val heading=TextView(activity);root.addView(heading)
        val message=TextView(activity);root.addView(message)
        val selectedLabel=TextView(activity);root.addView(selectedLabel)
        // ListView recycles the visible rows. The preview controls are kept separately
        // so scrolling off a playing row neither stops nor restarts playback.
        val list=ListView(activity).apply {
            setItemsCanFocus(true)
            descendantFocusability=android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        root.addView(list,LinearLayout.LayoutParams(-1,0,1f))
        val footer=TextView(activity).apply {gravity=android.view.Gravity.CENTER;setPadding(4,4,4,4)}
        root.addView(footer)
        val dialog=AlertDialog.Builder(activity).setTitle("Choose SoundFont for "+InstrumentLabels.label(id))
            .setView(root).setNegativeButton("Close",null).create()
        browser=dialog
        var mode="fonts"
        var category:String?=null
        var font:File?=null
        var audition:Entry?=null
        var auditionFile:File?=null
        var auditionControls:LinearLayout?=null
        var pending=false
        var updatingFilters=false
        var visibleEntries=emptyList<Entry>()
        var shown=0
        var fontMode=true
        var listRevision=0L
        var extensionPosted=false
        val allFonts=entries.distinctBy {it.file}
        fun selected()=session.snapshot().first {it.id==id}.instrument
        fun Entry.instrument()=ReplacementSession.Instrument(file.absolutePath,preset.bank,preset.program)
        fun Entry.favoriteKey()=FavoritePresetStore.key(file,preset.bank,preset.program,preset.name)
        fun updateSelectionLabel() {
            val current=selected()
            selectedLabel.text="Selected: "+(entries.firstOrNull {it.instrument()==current}?.let {it.label+" — "+it.displayPath} ?: "Original")
        }
        fun stopAudition() {
            stopPlayback()
            auditionControls?.let { view -> (view.parent as? android.view.ViewGroup)?.removeView(view) }
            auditionControls=null
            auditionFile?.delete()
            auditionFile=null;audition=null
        }
        lateinit var refreshRows:()->Unit
        lateinit var rebuild:(Boolean)->Unit
        lateinit var navigate:(String,File?)->Unit
        fun chooseEntry(e:Entry) {
            if(!usable() || pending || !e.file.isFile) {refreshRows();return}
            if(selected()==e.instrument()) {refreshRows();return}
            if(runCatching {invalidateApprovedExport()}.isFailure) {message.text="Cannot invalidate previous approved export.";refreshRows();return}
            val verified=audition==e && auditionFile?.let {AlignedWav.valid(it,44100,frames)}==true
            val instrument=e.instrument()
            choices[instrument]=InstrumentSynthesis.Choice(e.file,e.preset)
            session.select(id,instrument)
            if(verified) session.previewRendered(session.previewTicket(id))
            lastPreset=instrument;presetSelected(instrument)
            persistChoices();invalidatePreview();refresh()
            stopAudition()
            message.text="Preset selected. Confirm separately in the replacement panel."
            refreshRows()
        }
        fun auditionEntry(e:Entry) {
            if(!usable() || pending)return
            stopAudition()
            audition=e;pending=true
            refreshRows()
            message.text="Rendering "+e.label+"..."
            val expected=revision
            worker("Rendering preset preview for $id...", { cancelled ->
                ReplacementMixEngine(activity.applicationContext).render(mapOf(id to originals.getValue(id)),
                    mapOf(id to ReplacementMixEngine.Replacement(midi.getValue(id),InstrumentSynthesis.Choice(e.file,e.preset))),frames,cancelled)
            }, { error ->
                pending=false
                if(dialog.isShowing) {message.text=error;audition=null;refreshRows()}
            }) { wav ->
                pending=false
                if(!dialog.isShowing || disposed || expected!=revision || audition!=e || !AlignedWav.valid(wav,44100,frames)) {
                    wav.delete()
                    if(dialog.isShowing){audition=null;message.text="Preview unavailable or stale.";refreshRows()}
                    return@worker
                }
                auditionFile=wav
                val controls=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
                auditionControls=controls
                // Start the shared host player exactly once; row rebinds only move this view.
                playInline(wav,controls)
                message.text="Preview ready. Tick the checkbox to select this preset."
                refreshRows()
            }
        }

        class PresetRow {
            val item=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
            val row=LinearLayout(activity).apply {orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL}
            val check=CheckBox(activity)
            val icon=TextView(activity).apply {textSize=22f}
            val label=TextView(activity)
            val previewButton=Button(activity).apply {text="Replace & Preview"}
            val heart=Button(activity).apply {textSize=21f;minWidth=0;minimumWidth=0;setPadding(8,0,8,0)}
            val controls=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
            init {
                row.addView(check);row.addView(icon)
                row.addView(label,LinearLayout.LayoutParams(0,-2,1f))
                val actions=LinearLayout(activity).apply {orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.END}
                actions.addView(previewButton);actions.addView(heart)
                item.addView(row);item.addView(actions);item.addView(controls)
                item.tag=this
            }
            fun bind(e:Entry) {
                check.setOnCheckedChangeListener(null)
                check.contentDescription="Select "+e.preset.name+" from "+e.displayPath
                check.isChecked=selected()==e.instrument()
                check.isEnabled=!pending
                check.setOnCheckedChangeListener {_,checked -> if(checked)chooseEntry(e) else refreshRows()}
                icon.text=e.icon
                label.text=e.preset.name+"\n"+e.displayPath+" • Bank "+e.preset.bank+" / Program "+e.preset.program
                previewButton.isEnabled=!pending
                previewButton.setOnClickListener {auditionEntry(e)}
                val favoriteKey=e.favoriteKey()
                val marked=favoriteKey in favoriteKeys
                heart.text=if(marked)"❤️" else "🤍"
                heart.contentDescription=(if(marked)"Remove favorite: " else "Add favorite: ")+e.preset.name
                heart.isEnabled=!pending
                heart.setOnClickListener {
                    if(!pending) {
                        runCatching {favoriteStore.toggle(favoriteKey)}.onSuccess {
                            favoriteKeys=it
                            if(mode=="favorites") { if(audition==e && favoriteKey !in it)stopAudition();rebuild(false) }
                            else refreshRows()
                        }.onFailure {message.text=it.message ?: "Cannot save favorite preset"}
                    }
                }
                controls.removeAllViews()
                if(audition==e) {
                    if(pending)controls.addView(TextView(activity).apply {text="Rendering preview..."})
                    else auditionControls?.let { view ->
                        (view.parent as? android.view.ViewGroup)?.removeView(view)
                        controls.addView(view)
                    }
                }
            }
        }
        val rowAdapter=object:BaseAdapter() {
            override fun getCount()=shown
            override fun getItem(position:Int)=visibleEntries[position]
            override fun getItemId(position:Int)=position.toLong()
            override fun getViewTypeCount()=2
            override fun getItemViewType(position:Int)=if(fontMode)0 else 1
            override fun areAllItemsEnabled()=false
            override fun isEnabled(position:Int)=false
            override fun getView(position:Int,convertView:android.view.View?,parent:android.view.ViewGroup):android.view.View {
                val e=getItem(position)
                if(fontMode) {
                    return ((convertView as? Button) ?: Button(activity)).apply {
                        text=e.displayPath+" — "+android.text.format.Formatter.formatFileSize(activity,e.bytes)+" — "+java.text.DateFormat.getDateInstance().format(java.util.Date(e.modified))
                        isEnabled=!pending
                        setOnClickListener {navigate("presets",e.file)}
                    }
                }
                val holder=(convertView?.tag as? PresetRow) ?: PresetRow()
                holder.bind(e)
                return holder.item
            }
        }
        fun updateFooter() {
            footer.text=when {
                visibleEntries.isEmpty()->if(mode=="favorites")"No matching favorite presets. Tap a heart beside a preset to add it." else "No matching presets in eligible SoundFonts."
                shown<visibleEntries.size->"Scroll down for more • $shown / "+visibleEntries.size
                else->"All "+visibleEntries.size+" results available"
            }
        }
        refreshRows = {
            back.isEnabled=!pending;browse.isEnabled=!pending;search.isEnabled=!pending;sort.isEnabled=!pending
            categoryPicker.isEnabled=!pending;favorites.isEnabled=!pending
            favorites.text="♥ Favorites ("+entries.count{it.favoriteKey() in favoriteKeys}+")"
            val prior=entries.firstOrNull {it.instrument()==lastPreset}
            remembered.visibility=if(prior!=null && fontMode)android.view.View.VISIBLE else android.view.View.GONE
            remembered.isEnabled=!pending
            remembered.text=prior?.let {"Last preset: "+it.label+" — "+it.displayPath}.orEmpty()
            remembered.setOnClickListener {prior?.let {navigate("presets",it.file)}}
            updateSelectionLabel()
            rowAdapter.notifyDataSetChanged()
            updateFooter()
        }
        rebuild = { reset ->
            val order=sorts[sort.selectedItemPosition.coerceIn(0,sorts.lastIndex)]
            val query=search.text.toString()
            fontMode=mode=="fonts" && query.isBlank()
            // In the browser dropdown, search is scoped to the chosen instrument
            // across every eligible SF2. All Instruments restores global search.
            val scopedCategory=if(mode=="browse")category else null
            val scopedFont=if(query.isBlank() && mode=="presets")font else null
            visibleEntries=if(fontMode) {
                val name=compareBy<Entry>({it.file.name.lowercase(java.util.Locale.ROOT)},{it.file.absolutePath})
                allFonts.sortedWith(when(order) {
                    Sort.NAME_ASC->name;Sort.NAME_DESC->name.reversed()
                    Sort.DATE_ASC->compareBy<Entry>{it.modified}.then(name);Sort.DATE_DESC->compareByDescending<Entry>{it.modified}.then(name)
                    Sort.SIZE_ASC->compareBy<Entry>{it.bytes}.then(name);Sort.SIZE_DESC->compareByDescending<Entry>{it.bytes}.then(name)
                })
            } else PresetBrowserCatalog.filter(if(mode=="favorites") entries.filter{it.favoriteKey() in favoriteKeys} else entries,query,scopedCategory,scopedFont,order)
            listRevision++
            extensionPosted=false
            shown=PresetBrowserCatalog.nextVisibleCount(visibleEntries.size,0,-1)
            heading.text=(if(fontMode)"SoundFont files" else if(mode=="browse") category ?: "All Instruments"
                else if(mode=="favorites")"Favorite presets" else if(query.isNotBlank())"All SF2 search results" else font?.name.orEmpty())+" — "+visibleEntries.size
            refreshRows()
            if(reset)list.setSelection(0)
        }
        navigate = { newMode,newFont ->
            if(!pending) {
                stopAudition();mode=newMode;font=newFont;category=null
                updatingFilters=true
                categoryPicker.visibility=if(mode=="browse")android.view.View.VISIBLE else android.view.View.GONE
                categoryPicker.setSelection(0)
                search.setText("")
                updatingFilters=false
                rebuild(true)
            }
        }
        list.adapter=rowAdapter
        list.setOnScrollListener(object:AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view:AbsListView?,scrollState:Int){}
            override fun onScroll(view:AbsListView?,firstVisibleItem:Int,visibleItemCount:Int,totalItemCount:Int) {
                if(visibleItemCount<=0 || extensionPosted)return
                val expanded=PresetBrowserCatalog.nextVisibleCount(visibleEntries.size,shown,firstVisibleItem+visibleItemCount-1)
                if(expanded<=shown)return
                extensionPosted=true
                val expected=listRevision
                list.post {
                    if(expected==listRevision) {
                        extensionPosted=false
                        if(dialog.isShowing && !disposed) {
                            shown=expanded
                            rowAdapter.notifyDataSetChanged()
                            updateFooter()
                        }
                    }
                }
            }
        })
        search.addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){if(!pending&&!updatingFilters){stopAudition();rebuild(true)}}
            override fun afterTextChanged(s:Editable?){}
        })
        var sortPosition=sort.selectedItemPosition.coerceAtLeast(0)
        sort.onItemSelectedListener=object:AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent:AdapterView<*>?){}
            override fun onItemSelected(parent:AdapterView<*>?,view:android.view.View?,position:Int,id:Long){
                if(position!=sortPosition && !pending&&!updatingFilters){sortPosition=position;stopAudition();rebuild(true)}
            }
        }
        categoryPicker.onItemSelectedListener=object:AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent:AdapterView<*>?){}
            override fun onItemSelected(parent:AdapterView<*>?,view:android.view.View?,position:Int,id:Long){
                val chosen=categories.getOrNull(position-1)
                if(mode=="browse" && chosen!=category && !pending&&!updatingFilters){category=chosen;stopAudition();rebuild(true)}
            }
        }
        back.setOnClickListener {navigate("fonts",null)}
        browse.setOnClickListener {navigate("browse",null)}
        favorites.setOnClickListener {favoriteKeys=favoriteStore.keys();navigate("favorites",null)}
        dialog.setOnDismissListener {
            if(pending)job?.cancel()
            stopAudition()
            if(browser===dialog)browser=null
        }
        stopPlayback()
        dialog.show()
        dialog.window?.setLayout(-1,(activity.resources.displayMetrics.heightPixels*0.85).toInt())
        rebuild(true)
    }

    private data class DrumCandidate(val wav:File,val report:com.musicstudiopro.sfz.DrumRhythmAlignment.Report,val mappingVerified:Boolean)

    private fun chooseDrumKit(){
        val original=originals["drums"]?:return
        val store=com.musicstudiopro.sfz.SfzPackStore(activity.applicationContext)
        val reference=com.musicstudiopro.sfz.DrumRhythmAlignment.validBpm(songBpm())
        worker("Original drum rhythm analysis / AI Drum Transcription — Magenta E-GMD",{cancelled->
            if(cancelled())throw java.util.concurrent.CancellationException()
            check(com.musicstudiopro.sfz.SfizzEngine.available){"Native sfizz is unavailable in this build"}
            val kits=store.installed()
            require(kits.isNotEmpty()){"Install an SFZ drum kit with its samples in Instrument Library first."}
            val profile=com.musicstudiopro.sfz.DrumRhythmAlignment.analyze(original,cancelled)
            require(profile.onsets.isNotEmpty()){"No original drum transients found. Keep original drums."}
            val midiFile=com.musicstudiopro.sfz.EgmdDrumTranscriber.transcribe(activity.applicationContext,original,profile,reference,cancelled)
            Triple(kits,midiFile,profile)
        }){(kits,midiFile,profile)->
            drumMidi=midiFile;showDrumKits(store,kits,original,profile,reference)
        }
    }

    private fun showDrumKits(store:com.musicstudiopro.sfz.SfzPackStore,kits:List<com.musicstudiopro.sfz.SfzPackStore.Preset>,
                             original:File,sourceProfile:com.musicstudiopro.sfz.DrumRhythmAlignment.Profile,reference:Double?){
        if(disposed)return
        drumDialog?.dismiss()
        val root=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;setPadding(16,8,16,8)}
        val message=TextView(activity).apply{text="Original drum timeline • Quantization OFF. Each preview is checked against the original before applying. Use A/B to verify the sound and groove."
            }
        root.addView(message)
        val list=Spinner(activity).apply{adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,kits.map{it.name})}
        root.addView(list)
        val mappingStatus=TextView(activity)
        root.addView(mappingStatus)
        val mappingButton=Button(activity).apply{text="MIDI Note Mapping"}
        root.addView(mappingButton)
        val auditionMapping=Button(activity).apply{text="Audition mapped drum sounds"}
        root.addView(auditionMapping)
        val timingReport=TextView(activity).apply{
            text="Original drum BPM: "+(sourceProfile.bpm?.let{String.format(java.util.Locale.US,"%.1f",it)}?:"uncertain")+
                (reference?.let{" • Song BPM (Inspect): "+String.format(java.util.Locale.US,"%.1f",it)}?:"")
        }
        root.addView(timingReport)
        val baseline=timingReport.text.toString()
        val playButton=Button(activity).apply{text="Preview selected kit"}
        val apply=Button(activity).apply{text="Apply selected drum kit";isEnabled=false}
        root.addView(playButton);root.addView(apply)
        val controls=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL};root.addView(controls)
        val dialog=AlertDialog.Builder(activity).setTitle("SFZ Drum Kit Library").setView(android.widget.ScrollView(activity).apply{addView(root)})
            .setNegativeButton("Close",null).create()
        drumDialog=dialog
        var renderedIndex=-1
        var rendering=false
        var approved=false
        var mappingWav:File?=null
        val context=activity.applicationContext
        fun mappingSummary(){
            val preset=kits.getOrNull(list.selectedItemPosition)?:return
            mappingStatus.text=runCatching{
                val map=com.musicstudiopro.sfz.DrumKitMappings.resolve(context,preset.file)
                val missing=com.musicstudiopro.sfz.DrumKitMappings.voices.filter{map.keys[it.note]==null}.map{it.name}
                map.title+(if(missing.isEmpty())"" else " — unmapped: "+missing.joinToString())+
                    if(map.title.startsWith("General MIDI")) "\nUnverified layout: audition notes, check the kit mapping, then Save to confirm." else ""
            }.getOrElse{it.message?:"Invalid kit mapping"}
        }
        fun discard(){
            stopPlayback();controls.removeAllViews()
            candidateDrum?.delete();candidateDrum=null;mappingWav?.delete();mappingWav=null
            renderedIndex=-1;approved=false;apply.isEnabled=false;timingReport.text=baseline
        }
        fun setRendering(value:Boolean){
            rendering=value;list.isEnabled=!value;playButton.isEnabled=!value
            mappingButton.isEnabled=!value;auditionMapping.isEnabled=!value
        }
        auditionMapping.setOnClickListener{
            if(rendering||!usable())return@setOnClickListener
            discard()
            val preset=kits.getOrNull(list.selectedItemPosition)?:return@setOnClickListener
            setRendering(true)
            worker("Audition MIDI note mapping",{cancelled->
                val mapping=com.musicstudiopro.sfz.DrumKitMappings.resolve(context,preset.file)
                val mapped=com.musicstudiopro.sfz.DrumKitMappings.voices.mapNotNull{v->mapping.keys[v.note]?.let{v.name to it}}
                require(mapped.isNotEmpty()){"No mapped drum sounds"}
                val events=mapped.flatMapIndexed{i,v->
                    val at=44100L*i+11025L
                    listOf(com.musicstudiopro.sfz.DrumMidi.Event(at,v.second,100,true),
                        com.musicstudiopro.sfz.DrumMidi.Event(at+11025,v.second,0,false))
                }
                val length=44100L*(mapped.size+1)
                val wav=File(activity.cacheDir,"drum-mapping-"+java.util.UUID.randomUUID()+".wav")
                store.withValidated(preset,cancelled){file->
                    com.musicstudiopro.sfz.SfizzEngine.render(file,events,length,wav,cancelled)
                }
                wav to mapped.mapIndexed{i,v->"${i+1}. ${v.first} — MIDI ${v.second}"}.joinToString("\n")
            },{error->setRendering(false);if(dialog.isShowing)message.text=error}){(wav,labels)->
                setRendering(false)
                if(disposed||!dialog.isShowing){wav.delete();return@worker}
                mappingWav=wav
                message.text="One drum per second, in this order. Listen and verify the assigned instruments:\n"+labels
                playInline(wav,controls)
            }
        }
        mappingButton.setOnClickListener{
            if(rendering||!usable())return@setOnClickListener
            val preset=kits.getOrNull(list.selectedItemPosition)?:return@setOnClickListener
            val mapping=runCatching{com.musicstudiopro.sfz.DrumKitMappings.resolve(context,preset.file)}
                .getOrElse{message.text=it.message?:"Invalid kit mapping";return@setOnClickListener}
            val form=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;setPadding(24,12,24,12)}
            form.addView(TextView(activity).apply{text="Use the kit’s documented mapping and audition its sounds. Enter the correct key (0–127) for each drum type. Blank means unavailable. Save confirms this mapping; timing and velocity are unchanged."})
            val fields=com.musicstudiopro.sfz.DrumKitMappings.voices.associate{voice->
                form.addView(TextView(activity).apply{text=voice.name+" (GM "+voice.note+")"})
                val field=EditText(activity).apply{
                    inputType=android.text.InputType.TYPE_CLASS_NUMBER
                    setSingleLine(true)
                    hint="Unavailable"
                    setText(mapping.keys[voice.note]?.toString().orEmpty())
                }
                form.addView(field);voice.note to field
            }
            val editor=AlertDialog.Builder(activity).setTitle("MIDI Note Mapping")
                .setView(android.widget.ScrollView(activity).apply{addView(form)})
                .setNegativeButton("Cancel",null).setNeutralButton("Reset",null).setPositiveButton("Save",null).create()
            editor.setOnShowListener{
                editor.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener{
                    val result=runCatching{
                        val keys=fields.mapValues{(_,field)->field.text.toString().trim().let{s->if(s.isEmpty())null else s.toInt().also{require(it in 0..127)}}}
                        com.musicstudiopro.sfz.DrumKitMappings.save(context,preset.file,keys)
                    }
                    if(result.isSuccess){discard();mappingSummary();message.text="Mapping saved. Preview again before applying.";editor.dismiss()}
                    else form.getChildAt(0).let{(it as TextView).text="Enter only numbers from 0 to 127, or leave the field blank."}
                }
                editor.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener{
                    runCatching{com.musicstudiopro.sfz.DrumKitMappings.reset(context,preset.file)}.onSuccess{
                        discard();mappingSummary();message.text="Default mapping restored. Preview again.";editor.dismiss()
                    }.onFailure{message.text=it.message?:"Could not reset mapping"}
                }
            }
            editor.show()
        }
        playButton.setOnClickListener{
            if(rendering || !usable())return@setOnClickListener
            discard();val index=list.selectedItemPosition
            if(index !in kits.indices)return@setOnClickListener
            val preset=kits[index];setRendering(true)
            message.text="Rendering "+preset.name+" • compensating sample attack delay..."
            val expected=revision
            worker("SFZ drum preview",{cancelled->
                val mapping=com.musicstudiopro.sfz.DrumKitMappings.resolve(context,preset.file)
                val events=mapping.render(com.musicstudiopro.sfz.DrumMidi.read(requireNotNull(drumMidi),frames))
                val dest=File(activity.cacheDir,"drum-replacement-"+java.util.UUID.randomUUID()+".wav")
                try{
                    store.withValidated(preset,cancelled){file->
                        com.musicstudiopro.sfz.SfizzEngine.renderAligned(file,events,frames,dest,reference?:sourceProfile.bpm,cancelled)
                    }
                    val replaced=com.musicstudiopro.sfz.DrumRhythmAlignment.analyze(dest,cancelled)
                    val report=com.musicstudiopro.sfz.DrumRhythmAlignment.compare(sourceProfile,replaced,reference)
                    DrumCandidate(dest,report,!mapping.title.startsWith("General MIDI"))
                }catch(e:Throwable){dest.delete();throw e}
            },{error->
                setRendering(false)
                if(dialog.isShowing)message.text=error
            }){result->
                setRendering(false)
                val wav=result.wav
                if(!dialog.isShowing || disposed || expected!=revision || index!=list.selectedItemPosition){wav.delete();return@worker}
                candidateDrum=wav;renderedIndex=index
                approved=result.report.passed&&result.mappingVerified
                apply.isEnabled=approved
                timingReport.text=result.report.describe()
                message.text=when{
                    !result.report.passed -> "Rhythm check did not pass. Compare original/replaced with A/B; original drums kept. Try another kit or correct the mapping."
                    !result.mappingVerified -> "Timing check passed. Audition and confirm this kit’s MIDI Note Mapping, then preview again."
                    else -> "Timing check passed. Use A/B at the same position to compare; apply only if satisfied."
                }
                play(wav,original,controls)
            }
        }
        list.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
            override fun onNothingSelected(parent:AdapterView<*>?){}
            override fun onItemSelected(parent:AdapterView<*>?,view:android.view.View?,position:Int,id:Long){
                if((renderedIndex!=-1 && renderedIndex!=position)||mappingWav!=null)discard()
                mappingSummary()
            }
        }
        apply.setOnClickListener{
            val wav=candidateDrum?:return@setOnClickListener
            if(rendering || !usable() || !approved || renderedIndex!=list.selectedItemPosition || !AlignedWav.valid(wav,44100,frames))return@setOnClickListener
            if(runCatching{invalidateApprovedExport()}.isFailure){message.text="Cannot invalidate previous approved export";return@setOnClickListener}
            stopPlayback();sfzDrum?.delete();sfzDrum=wav;candidateDrum=null;sfzDrumName=kits[renderedIndex].name
            session.keepOriginal("drums")
            persistChoices();invalidatePreview();refresh();dialog.dismiss()
            status("SFZ drums applied to final WAV mix. Original drums retained. Saved projects still contain original drums.")
        }
        dialog.setOnDismissListener{
            if(rendering)job?.cancel()
            discard();if(drumDialog===dialog)drumDialog=null
        }
        dialog.show()
        mappingSummary()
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
        val active = originals.filterKeys { it in ids }.mapValues{(id,file)->if(id=="drums")sfzDrum?:file else file}
        val selection = runCatching {
            session.groupSelection(ids).filterKeys{it!="drums"||sfzDrum==null}.mapNotNull { (id, instrument) ->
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
        val active = com.musicstudiopro.ProjectTrackState.includedTracks(originals,included).mapValues{(id,file)->if(id=="drums")sfzDrum?:file else file}
        if (active.isEmpty()) return
        val selection = session.finalSelection().filterKeys { it in active && (it!="drums"||sfzDrum==null) }.mapNotNull { (id, instrument) ->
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
