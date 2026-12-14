package com.musicstudiopro.replacement

import android.widget.*
import android.text.TextWatcher
import android.text.Editable
import com.musicstudiopro.soundpacks.InstrumentLabels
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
    private val playInline: (File, LinearLayout) -> Unit = { file,container -> play(file,null,container) }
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
    private var browser: AlertDialog? = null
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
        browser?.dismiss()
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
                    text = InstrumentLabels.label(id) + ": " + (instrument?.let { choices[it]?.preset?.let { preset -> InstrumentLabels.icon(preset.name,preset.bank,preset.program)+" "+preset.name } ?: "Replacement" } ?: "Original") +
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
                    text = InstrumentLabels.label(track.id) + if (track.instrument != null) " — Replaced SoundFont" else " — Original audio"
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
        nav.addView(back,LinearLayout.LayoutParams(0,-2,1f));nav.addView(browse,LinearLayout.LayoutParams(0,-2,1f))
        root.addView(nav)
        val remembered=Button(activity).apply { visibility=android.view.View.GONE }
        root.addView(remembered)
        val heading=TextView(activity);root.addView(heading)
        val message=TextView(activity);root.addView(message)
        val selectedLabel=TextView(activity);root.addView(selectedLabel)
        val list=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
        val scroller=ScrollView(activity).apply {addView(list)}
        root.addView(scroller,LinearLayout.LayoutParams(-1,0,1f))
        val paging=LinearLayout(activity).apply {orientation=LinearLayout.HORIZONTAL}
        val prev=Button(activity).apply {text="Previous"}
        val next=Button(activity).apply {text="Next"}
        paging.addView(prev,LinearLayout.LayoutParams(0,-2,1f));paging.addView(next,LinearLayout.LayoutParams(0,-2,1f));root.addView(paging)
        val dialog=AlertDialog.Builder(activity).setTitle("Choose SoundFont for "+InstrumentLabels.label(id))
            .setView(root).setNegativeButton("Close",null).create()
        browser=dialog
        var mode="fonts"
        var category:String?=null
        var font:File?=null
        var page=0
        val pageSize=30
        var audition:Entry?=null
        var auditionFile:File?=null
        var pending=false
        val checks=mutableMapOf<Triple<String,Int,Int>,CheckBox>()
        var updating=false
        fun selected()=session.snapshot().first {it.id==id}.instrument
        fun Entry.instrument()=ReplacementSession.Instrument(file.absolutePath,preset.bank,preset.program)
        fun updateSelection() {
            val current=selected()
            updating=true
            checks.forEach { (key,check)->check.isChecked=current?.let {Triple(it.soundFontId,it.bank,it.program)}==key }
            updating=false
            selectedLabel.text="Selected: "+(entries.firstOrNull {it.instrument()==current}?.let {it.label+" — "+it.displayPath} ?: "Original")
        }
        fun stopAudition() {
            stopPlayback()
            auditionFile?.delete()
            auditionFile=null;audition=null
        }
        lateinit var render:()->Unit
        fun chooseEntry(e:Entry) {
            if(!usable() || pending || !e.file.isFile) {updateSelection();return}
            if(selected()==e.instrument()) {updateSelection();return}
            if(runCatching {invalidateApprovedExport()}.isFailure) {message.text="Cannot invalidate previous approved export.";updateSelection();return}
            val verified=audition==e && auditionFile?.let {AlignedWav.valid(it,44100,frames)}==true
            val instrument=e.instrument()
            choices[instrument]=InstrumentSynthesis.Choice(e.file,e.preset)
            session.select(id,instrument)
            if(verified) session.previewRendered(session.previewTicket(id))
            lastPreset=instrument;presetSelected(instrument)
            persistChoices();invalidatePreview();refresh()
            stopAudition()
            message.text="Preset selected. Confirm separately in the replacement panel."
            render()
        }
        fun auditionEntry(e:Entry) {
            if(!usable() || pending)return
            stopAudition()
            audition=e;pending=true
            render()
            message.text="Rendering "+e.label+"..."
            val expected=revision
            worker("Rendering preset preview for $id...", { cancelled ->
                ReplacementMixEngine(activity.applicationContext).render(mapOf(id to originals.getValue(id)),
                    mapOf(id to ReplacementMixEngine.Replacement(midi.getValue(id),InstrumentSynthesis.Choice(e.file,e.preset))),frames,cancelled)
            }, { error ->
                pending=false
                if(dialog.isShowing) {message.text=error;audition=null;render()}
            }) { wav ->
                pending=false
                if(!dialog.isShowing || disposed || expected!=revision || audition!=e || !AlignedWav.valid(wav,44100,frames)) {
                    wav.delete()
                    if(dialog.isShowing){audition=null;message.text="Preview unavailable or stale.";render()}
                    return@worker
                }
                auditionFile=wav
                message.text="Preview ready. Tick the checkbox to select this preset."
                render()
            }
        }
        fun navigate(newMode:String,newCategory:String?=null,newFont:File?=null) {
            if(pending)return
            stopAudition();mode=newMode;category=newCategory;font=newFont;page=0
            search.setText("");render()
        }
        render = {
            list.removeAllViews();checks.clear()
            val order=sorts[sort.selectedItemPosition.coerceIn(0,sorts.lastIndex)]
            val query=search.text.toString()
            val global=query.isNotBlank()
            val ordered=PresetBrowserCatalog.filter(entries,query,if(global)null else category,if(global)null else font,order)
            val categoryMode=mode=="categories" && !global
            val fontMode=mode=="fonts" && !global
            val categories=PresetBrowserCatalog.categories(entries)
            val counts=entries.groupingBy {it.category}.eachCount()
            val fonts=entries.distinctBy {it.file}.let { fs ->
                val name=compareBy<Entry>({it.file.name.lowercase(java.util.Locale.ROOT)},{it.file.absolutePath})
                fs.sortedWith(when(order) {
                    Sort.NAME_ASC->name;Sort.NAME_DESC->name.reversed()
                    Sort.DATE_ASC->compareBy<Entry>{it.modified}.then(name);Sort.DATE_DESC->compareByDescending<Entry>{it.modified}.then(name)
                    Sort.SIZE_ASC->compareBy<Entry>{it.bytes}.then(name);Sort.SIZE_DESC->compareByDescending<Entry>{it.bytes}.then(name)
                })
            }
            val total=if(categoryMode) categories.size else if(fontMode) fonts.size else ordered.size
            val capacity=if(categoryMode)32 else pageSize
            val pages=((total+capacity-1)/capacity).coerceAtLeast(1)
            page=page.coerceIn(0,pages-1)
            heading.text=(if(global)"All SF2 search results" else if(categoryMode)"Browse by Instrument" else if(fontMode)"SoundFont files" else category ?: font?.name.orEmpty())+" — $total • page "+(page+1)+"/"+pages
            prev.isEnabled=page>0&&!pending;next.isEnabled=page+1<pages&&!pending
            back.isEnabled=!pending;browse.isEnabled=!pending;search.isEnabled=!pending;sort.isEnabled=!pending
            val prior=entries.firstOrNull {it.instrument()==lastPreset}
            remembered.visibility=if(prior!=null && fontMode)android.view.View.VISIBLE else android.view.View.GONE
            remembered.isEnabled=!pending
            remembered.text=prior?.let {"Last preset: "+it.label+" — "+it.displayPath}.orEmpty()
            remembered.setOnClickListener {prior?.let {navigate("presets",newFont=it.file)}}
            if(categoryMode) {
                val columns=if(activity.resources.displayMetrics.widthPixels/activity.resources.displayMetrics.density>=380f)4 else 3
                for(chunk in categories.drop(page*capacity).take(capacity).chunked(columns)) {
                    val gridRow=LinearLayout(activity).apply {orientation=LinearLayout.HORIZONTAL}
                    for(c in chunk) {
                        val cell=LinearLayout(activity).apply {
                            orientation=LinearLayout.VERTICAL;gravity=android.view.Gravity.CENTER;setPadding(4,12,4,12)
                            isClickable=!pending;isFocusable=true
                            contentDescription=c+" — "+(counts[c]?:0)+" presets"
                            addView(TextView(activity).apply {text=InstrumentLabels.icon(c);textSize=26f;gravity=android.view.Gravity.CENTER})
                            addView(TextView(activity).apply {text=c+" ("+(counts[c]?:0)+")";textSize=12f;gravity=android.view.Gravity.CENTER})
                            setOnClickListener {if(!pending)navigate("presets",c)}
                        }
                        gridRow.addView(cell,LinearLayout.LayoutParams(0,-2,1f))
                    }
                    repeat(columns-chunk.size){gridRow.addView(Space(activity),LinearLayout.LayoutParams(0,1,1f))}
                    list.addView(gridRow)
                }
            } else if(fontMode) {
                for(e in fonts.drop(page*pageSize).take(pageSize)) list.addView(Button(activity).apply {
                    text=e.displayPath+" — "+android.text.format.Formatter.formatFileSize(activity,e.bytes)+" — "+java.text.DateFormat.getDateInstance().format(java.util.Date(e.modified))
                    isEnabled=!pending
                    setOnClickListener {navigate("presets",newFont=e.file)}
                })
            } else {
                if(ordered.isEmpty())list.addView(TextView(activity).apply {text="No matching presets in eligible SoundFonts."})
                for(e in ordered.drop(page*pageSize).take(pageSize)) {
                    val item=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
                    val row=LinearLayout(activity).apply {orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL}
                    val check=CheckBox(activity).apply {
                        contentDescription="Select "+e.preset.name+" from "+e.displayPath
                        isEnabled=!pending
                        setOnCheckedChangeListener {_,checked -> if(!updating) {if(checked)chooseEntry(e) else updateSelection()} }
                    }
                    checks[e.identity]=check
                    row.addView(check)
                    row.addView(TextView(activity).apply {text=InstrumentLabels.icon(e.preset.name,e.preset.bank,e.preset.program);textSize=22f})
                    val label=TextView(activity).apply {text=e.preset.name+"\n"+e.displayPath+" • Bank "+e.preset.bank+" / Program "+e.preset.program}
                    row.addView(label,LinearLayout.LayoutParams(0,-2,1f))
                    val controls=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
                    row.addView(Button(activity).apply {
                        text="Replace & Preview"
                        isEnabled=!pending
                        setOnClickListener {auditionEntry(e)}
                    })
                    item.addView(row);item.addView(controls);list.addView(item)
                    if(audition==e) {
                        if(pending) controls.addView(TextView(activity).apply {text="Rendering preview..."})
                        else auditionFile?.let { wav -> playInline(wav,controls) }
                    }
                }
            }
            updateSelection()
        }
        search.addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){if(!pending){stopAudition();page=0;render()}}
            override fun afterTextChanged(s:Editable?){}
        })
        sort.onItemSelectedListener=object:AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent:AdapterView<*>?){}
            override fun onItemSelected(parent:AdapterView<*>?,view:android.view.View?,position:Int,id:Long){if(!pending){stopAudition();page=0;render()}}
        }
        back.setOnClickListener {navigate("fonts")}
        browse.setOnClickListener {navigate("categories")}
        prev.setOnClickListener {if(!pending){stopAudition();page--;render();scroller.scrollTo(0,0)}}
        next.setOnClickListener {if(!pending){stopAudition();page++;render();scroller.scrollTo(0,0)}}
        dialog.setOnDismissListener {
            if(pending)job?.cancel()
            stopAudition()
            if(browser===dialog)browser=null
        }
        stopPlayback()
        dialog.show()
        dialog.window?.setLayout(-1,(activity.resources.displayMetrics.heightPixels*0.85).toInt())
        render()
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
