package com.musicstudiopro.replacement

import android.widget.*
import com.musicstudiopro.portable.VolumeFader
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
import com.musicstudiopro.sfz.DrumStemRouting
import com.musicstudiopro.sfz.DrumStemPolicy
import com.musicstudiopro.sfz.DrumResidualReplacement
import com.musicstudiopro.sfz.DrumMidi
import com.musicstudiopro.sfz.DrumRhythmAlignment
import com.musicstudiopro.sfz.DrumHitTiming
import com.musicstudiopro.sfz.DrumHitTimelineView

/** One non-destructive replacement session for an immutable set of aligned stems and MIDI files.
 * All file inspection and rendering runs on IO; the host owns playback and document export.
 */
internal class ReplacementPanel(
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
    private val songBpm: () -> Double? = { null },
    preservedWholeDrums: File? = null,
    private val volumesChanged:(Map<String,Int>)->Unit = {},
    private val liveVolumesChanged:(Map<String,Int>)->Unit = {},
    private val playTrack:(String,File,File?,LinearLayout)->Unit = { _,file,original,container->play(file,original,container) },
    private val playLive:(LiveMixSource,LiveMixSource?,LinearLayout)->Unit
) {
    private val originals = originals.toSortedMap()
    private val drumRoute=DrumStemRouting(this.originals,preservedWholeDrums?.takeIf{AlignedWav.valid(it,44100,frames)})
    private var wholeMode=!drumRoute.split
    private val midi = midi.toMutableMap()
    private val included = this.originals.keys.toMutableSet()
    private val groupSelected = mutableSetOf<String>()
    private val volumes=mutableMapOf<String,Int>()
    private var exportButton:Button?=null
    private fun allowedVolumeIds()=com.musicstudiopro.portable.MixVolumeState.allowed(originals.keys,drumRoute.canChooseWhole)
    fun volumeSnapshot():Map<String,Int> = volumes.toMap()
    fun matchingVolumes(next:Map<String,File>,nextWhole:File?):Map<String,Int> =
        volumes.filterKeys{id->
            val old=if(id=="drums")drumRoute.source(id)else originals[id]
            val target=next[id]?:nextWhole.takeIf{id=="drums"}
            old!=null&&old==target
        }
    fun restoreVolumes(saved:Map<String,Int>){
        require(saved.keys.all{it in allowedVolumeIds()}&&saved.values.all(VolumeFader::valid))
        volumes.clear();volumes.putAll(saved.filterValues{it!=VolumeFader.UNITY})
        invalidatePreview();refresh()
    }
    private fun renderVolumes(ids:Set<String>)=ids.associateWith{volumes[it]?:VolumeFader.UNITY}
    private fun sfzLevelReferences(ids:Set<String>)=currentPreviews().filterKeys{it in ids}.mapValues{originals.getValue(it.key)}+
        sfzDrums.filterKeys{it in ids}.mapValues{it.value.source}
    private val savedPreviews=mutableMapOf<String,LocalMixSnapshot.Preview>()
    private fun currentPreviews():Map<String,LocalMixSnapshot.Preview> = session.snapshot().mapNotNull{t->
        savedPreviews[t.id]?.takeIf{t.previewed&&t.instrument==it.instrument&&AlignedWav.valid(it.wav,44100,frames)}
            ?.let{t.id to it}
    }.toMap()

    internal fun localSnapshot()=LocalMixSnapshot.State(frames,wholeMode,groupSelected.toSet(),included.toSet(),
        selectionVisible,session.snapshot(),sfzDrums.mapValues{(id,d)->LocalMixSnapshot.Drum(d.source,d.wav,d.name,d.manualReview,appliedHitPlans[id])},
        currentPreviews(),finalMix,groupApproval?.let{LocalMixSnapshot.Approval(it.ids,it.dry,it.wet)})

    internal fun restoreLocalSnapshot(s:LocalMixSnapshot.State,resolved:Map<ReplacementSession.Instrument,InstrumentSynthesis.Choice>){
        require(s.frames==frames)
        invalidatePreview()
        wholeMode=s.whole
        groupSelected.clear();groupSelected.addAll(s.group)
        included.clear();included.addAll(s.included)
        selectionVisible=s.visible
        session.inheritUnchanged(s.tracks)
        choices.putAll(resolved)
        savedPreviews.putAll(s.previews)
        for((id,d) in s.drums){
            sfzDrums[id]=AppliedDrum(d.source,d.wav,d.name,d.manual)
            d.plan?.let{appliedHitPlans[id]=it}
        }
        groupApproval=s.approval?.let{GroupApproval(it.ids,it.dry,it.wet)}
        finalMix=s.finalMix
        refresh()
        s.finalMix?.let{button(preview,"Play saved final mix"){previewMix()}}
    }

    private val groupPreview = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private var selectionVisible = false
    private var lastPreset = initialLastPreset
    private val bestHistory=initialBestHistory.filterKeys { it in midi }.toMutableMap()
    fun bestHistorySnapshot()=bestHistory.toMap()
    fun tracksSnapshot() = session.snapshot()
    fun includedSnapshot() = drumRoute.persistedIncluded(wholeMode,included)
    fun groupSnapshot() = groupSelected.intersect(midi.keys)
    fun restoreGroup(ids:Set<String>){groupSelected.clear();groupSelected.addAll(ids.intersect(allowedVolumeIds()));refresh()}
    fun selectionWasVisible() = selectionVisible
    internal fun inheritUnchanged(previous:ReplacementPanel,ids:Set<String>,newIncluded:Set<String>,visible:Boolean) {
        require(previous.disposed && !disposed)
        require(ids.all{it in originals && originals[it]==previous.originals[it] && midi[it]==previous.midi[it]})
        require(newIncluded.all{it in originals})
        val saved=previous.session.snapshot().filter{it.id in ids}
        session.inheritUnchanged(saved)
        savedPreviews.putAll(previous.currentPreviews().filterKeys{it in ids})
        for(track in saved)track.instrument?.let{instrument->previous.choices[instrument]?.let{choices[instrument]=it}}
        groupSelected.addAll(previous.groupSelected.intersect(ids))
        volumes.putAll(previous.matchingVolumes(originals,drumRoute.whole))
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
    internal data class AppliedDrum(val source:File,val wav:File,val name:String,val manualReview:Boolean=false)
    internal data class DrumTransfer(val applied:Map<String,AppliedDrum>,val preferWhole:Boolean,val drumGroup:Set<String>,val hitPlans:Map<String,DrumHitTiming.Plan> = emptyMap()){
        fun discard(){applied.values.forEach{it.wav.delete()}}
    }
    private val sfzDrums=linkedMapOf<String,AppliedDrum>()
    private val appliedHitPlans=mutableMapOf<String,DrumHitTiming.Plan>()
    private var drumDialog:AlertDialog?=null
    private var candidateDrum:File?=null
    fun hasSfzDrumReplacement()=sfzDrums.isNotEmpty()||(wholeMode&&drumRoute.split)
    // Transfer ownership only during a successful refinement/reset of the
    // same project. Normal import/load/dispose deletes session-only renders.
    internal fun detachDrumState():DrumTransfer {
        require(!disposed&&job?.isActive!=true)
        stopPlayback()
        val transfer=DrumTransfer(sfzDrums.toMap(),wholeMode&&(drumRoute.split||"drums" in sfzDrums),
            groupSelected.filter{drumRoute.source(it)!=null}.toSet(),appliedHitPlans.toMap())
        sfzDrums.clear();appliedHitPlans.clear()
        return transfer
    }
    internal fun restoreDrumState(transfer:DrumTransfer){
        if(disposed){transfer.discard();return}
        wholeMode=drumRoute.canChooseWhole&&(!drumRoute.split||transfer.preferWhole)
        for((id,applied) in transfer.applied){
            val source=drumRoute.source(id)
            if(source!=null&&source.canonicalFile==applied.source.canonicalFile&&AlignedWav.valid(applied.wav,44100,frames)){
                sfzDrums[id]=applied
                transfer.hitPlans[id]?.let{appliedHitPlans[id]=it}
                if(id in originals)session.keepOriginal(id)
            }else applied.wav.delete()
        }
        groupSelected.addAll(transfer.drumGroup.filter{drumRoute.source(it)!=null})
        invalidatePreview();refresh()
    }
    private fun clearSfzDrum(id:String){
        stopPlayback()
        sfzDrums.remove(id)?.wav?.delete();appliedHitPlans.remove(id)
    }
    private fun clearAllSfzDrums(){
        if(sfzDrums.isNotEmpty()||candidateDrum!=null)stopPlayback()
        sfzDrums.values.forEach{it.wav.delete()};sfzDrums.clear();appliedHitPlans.clear()
        candidateDrum?.delete();candidateDrum=null
    }
    private fun visibleIds()=drumRoute.visible(wholeMode).keys
    private fun logicalIncluded()=drumRoute.logicalIncluded(wholeMode,included)
    private fun readyForMix()=session.snapshot().filter{it.id in visibleIds()}.all{it.confirmed}
    private fun routed(ids:Set<String>)=drumRoute.route(wholeMode,ids,currentPreviews().mapValues{it.value.wav}+sfzDrums.mapValues{it.value.wav})
    private fun synthesisChoices(ids:Set<String>):Map<String,ReplacementMixEngine.Replacement>{
        val actual=ids.intersect(originals.keys)
        if(actual.isEmpty())return emptyMap()
        val cached=currentPreviews()
        return session.groupSelection(actual).filterKeys{it !in sfzDrums && it !in cached}.mapNotNull{(id,instrument)->
            instrument?.let{
                val choice=choices[it]?:error("Choose an available SoundFont for "+id)
                id to ReplacementMixEngine.Replacement(midi.getValue(id),choice)
            }
        }.toMap()
    }
    private fun setDrumMode(useWhole:Boolean){
        if(wholeMode==useWhole||useWhole&&!drumRoute.canChooseWhole||!useWhole&&!drumRoute.split)return
        if(runCatching{invalidateApprovedExport()}.isFailure){status("Cannot invalidate previous export");return}
        wholeMode=useWhole
        invalidatePreview();refresh()
        status(if(useWhole)"BS-RoFormer whole drums active. DrumSep choices retained but not mixed." else
            "DrumSep individual stems active. Whole drum choice retained but not mixed.")
    }

    private data class GroupApproval(val ids:Set<String>,val dry:File,val wet:File)
    private var groupApproval:GroupApproval?=null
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

    // This registry must be initialized before init calls refresh(), because
    // refresh() creates fader rows immediately for every loaded track.
    private val faderViews=mutableListOf<Triple<String,java.lang.ref.WeakReference<SeekBar>,java.lang.ref.WeakReference<TextView>>>()

    init {
        require(this.midi.keys.all { it in this.originals })
        parent.addView(TextView(activity).apply { text = "6. Replace instruments (experimental)" })
        parent.addView(TextView(activity).apply {
            text = "Replace converted MIDI stems or use SFZ drum replacement. Originals are retained. Render each replacement before confirming it."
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
        stopPlayback()
        browser?.dismiss()
        drumDialog?.dismiss()
        clearAllSfzDrums()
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
                val verified = if(id in confirmed)runCatching {
                    val rendered = ReplacementMixEngine(activity.applicationContext).render(mapOf(id to originals.getValue(id)),
                        mapOf(id to ReplacementMixEngine.Replacement(midi.getValue(id),choice)),frames,cancelled)
                    rendered.takeIf{AlignedWav.valid(it,44100,frames)}
                }.getOrNull() else null
                Triple(id,instrument,choice to verified)
            }
        }) { restored ->
            for ((id,instrument) in saved) if (id in midi) session.select(id,instrument)
            for ((id,instrument,result) in restored) {
                choices[instrument] = result.first
                if (result.second!=null && session.previewRendered(session.previewTicket(id))) {
                    savedPreviews[id]=LocalMixSnapshot.Preview(instrument,result.second!!,result.first.preset.name)
                    session.confirm(id)
                }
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
        groupApproval=null
        revision++
        finalMix = null
        volumeDirty=false
        exportButton?.isEnabled=false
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

    private var volumeDirty=false
    private fun syncFaders(){
        faderViews.removeAll{it.second.get()==null||it.third.get()==null}
        for((id,slider,label) in faderViews){
            val gain=volumes[id]?:VolumeFader.UNITY
            slider.get()?.progress=VolumeFader.progress(gain)
            label.get()?.text="Volume "+VolumeFader.label(gain)
        }
    }
    private fun persistVolumes(){
        val stored=runCatching{volumesChanged(volumeSnapshot())}.isSuccess
        if(!stored)status("Save project to preserve the current volume settings.")
    }
    private fun volumeEdited(){
        // Do not invalidate the live source or its playback position. A cached
        // final WAV is stale, but neutral drum timing approval is unchanged.
        volumeDirty=true;finalMix=null
        exportButton?.isEnabled=readyForMix()&&selectionVisible&&logicalIncluded().isNotEmpty()
        liveVolumesChanged(volumeSnapshot())
        syncFaders()
    }
    private fun changeVolume(id:String,value:Int,persist:Boolean):Boolean{
        if(!usable()||id !in allowedVolumeIds()||!VolumeFader.valid(value))return false
        if(value==(volumes[id]?:VolumeFader.UNITY)){if(persist)persistVolumes();return true}
        if(!volumeDirty&&runCatching{invalidateApprovedExport()}.isFailure){status("Cannot invalidate previous approved export.");return false}
        if(value==VolumeFader.UNITY)volumes.remove(id)else volumes[id]=value
        volumeEdited()
        if(persist)persistVolumes()
        status(InstrumentLabels.label(id)+" volume "+VolumeFader.label(value))
        return true
    }
    private fun faderRow(id:String,group:Boolean):LinearLayout=LinearLayout(activity).apply{
        orientation=LinearLayout.VERTICAL
        val line=LinearLayout(activity).apply{orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL}
        if(group)line.addView(CheckBox(activity).apply{
            text="Group";contentDescription="$id group playback";isChecked=id in groupSelected
            setOnCheckedChangeListener{check,checked->
                if(!usable()){if(checked!=(id in groupSelected))check.isChecked=id in groupSelected;return@setOnCheckedChangeListener}
                if(checked==(id in groupSelected))return@setOnCheckedChangeListener
                if(checked)groupSelected.add(id)else groupSelected.remove(id)
                if(groupPreview.childCount>0){stopPlayback();groupPreview.removeAllViews()}
                status("Group selection changed. Play Group again.")
            }
        })
        fun current()=volumes[id]?:VolumeFader.UNITY
        val label=TextView(activity).apply{text="Volume "+VolumeFader.label(current())}
        val slider=SeekBar(activity).apply{
            max=VolumeFader.MAX_PROGRESS;progress=VolumeFader.progress(current())
            contentDescription=InstrumentLabels.label(id)+" volume in decibels (Mute, minus 60 to plus 12 dB)"
        }
        // Recycled/detached controls are weakly held; prune them before registering
        // the newly created row so refreshes never retain stale views.
        faderViews.removeAll { it.second.get()==null || it.third.get()==null }
        faderViews.add(Triple(id,java.lang.ref.WeakReference(slider),java.lang.ref.WeakReference(label)))
        line.addView(slider,LinearLayout.LayoutParams(0,-2,1f));line.addView(label)
        var dragging=false
        fun commit(position:Int,persist:Boolean){
            val value=VolumeFader.at(position)
            if(!changeVolume(id,value,persist))syncFaders()
        }
        slider.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
            override fun onStartTrackingTouch(bar:SeekBar?){dragging=true}
            override fun onStopTrackingTouch(bar:SeekBar?){dragging=false;commit(slider.progress,true)}
            override fun onProgressChanged(bar:SeekBar?,value:Int,fromUser:Boolean){if(fromUser)commit(value,!dragging)}
        })
        label.setOnClickListener{if(usable())commit(VolumeFader.UNITY_PROGRESS,true)}
        label.contentDescription="Volume in dB; tap to reset to 0 dB"
        addView(line)
    }

    private fun refresh() {
        if (disposed) return
        rows.removeAllViews()
        val drumIds=drumRoute.drumIds(wholeMode)
        if(drumIds.isNotEmpty()){
            rows.addView(TextView(activity).apply{text="Drum Replacement Mode"})
            if(drumRoute.split){
                button(rows,"Mode 1 — BS-RoFormer whole drums"+(if(wholeMode)" (active)" else ""),drumRoute.canChooseWhole&&!wholeMode){setDrumMode(true)}
                button(rows,"Mode 2 — DrumSep individual stems"+(if(!wholeMode)" (active)" else ""),wholeMode){setDrumMode(false)}
                if(!drumRoute.canChooseWhole)rows.addView(TextView(activity).apply{text="Preserved parent unavailable in this MIDI-only session. Load the saved separated project to use whole drums."})
            }else rows.addView(TextView(activity).apply{text="BS-RoFormer whole drums"})
            for(id in drumIds){
                val replacement=sfzDrums[id]
                val label=DrumStemPolicy.label(id)
                rows.addView(TextView(activity).apply{text=label+": "+(replacement?.name?:"Original")+(if(replacement?.manualReview==true)" — manually confirmed; rhythm warning remains" else "")})
                button(rows,if(replacement==null)"AI Drum Transcription / SFZ — "+label else "Change SFZ Drum Kit — "+label){chooseDrumKit(id)}
                if(replacement!=null){
                    button(rows,"A/B current "+label){
                        invalidatePreview();playTrack(id,replacement.wav,requireNotNull(drumRoute.source(id)),preview)
                    }
                    button(rows,"Keep original / Undo SFZ — "+label){
                        if(runCatching{invalidateApprovedExport()}.isFailure){status("Cannot invalidate previous export");return@button}
                        clearSfzDrum(id);invalidatePreview();refresh();status("Original "+label+" restored.")
                    }
                }
                if(id !in originals){
                    rows.addView(faderRow(id,true))
                    button(rows,"Play / preview "+label){
                        stopPlayback();preview.removeAllViews()
                        val dry=requireNotNull(drumRoute.source(id));val wet=replacement?.wav?:dry
                        playTrack(id,wet,dry.takeIf{wet!=dry},preview)
                    }
                }
            }
            button(rows,"Preview all active drums together (Original / Replaced A/B)"){previewDrumFamily()}
            val includedDrums=logicalIncluded().intersect(drumIds)
            if(includedDrums.size>1&&includedDrums!=drumIds)
                button(rows,"Preview only drums included in final mix (A/B)"){previewDrumFamily(includedDrums)}
            button(rows,"Include selected drum kits in final mix",drumIds.any{it in sfzDrums}){
                if(runCatching{invalidateApprovedExport()}.isFailure){status("Cannot invalidate previous export");return@button}
                drumIds.forEach{drumRoute.setIncluded(wholeMode,included,it,true)}
                invalidatePreview();refresh();status("Confirmed SFZ choices and remaining original drums included in the current mode. Preview final mix.")
            }
            if(hasSfzDrumReplacement())rows.addView(TextView(activity).apply{
                text="SFZ choices, original timing and drum mode are retained when you Save Project locally."
            })
        }
        for (track in session.snapshot().filter{it.id in visibleIds()}) {
            val id = track.id
            val instrument = track.instrument
            val sfzApplied=id in sfzDrums
            rows.addView(TextView(activity).apply {
                text = InstrumentLabels.label(id) + ": " + (if(sfzApplied)"SFZ — "+sfzDrums.getValue(id).name else instrument?.let { choices[it]?.preset?.let { preset -> InstrumentLabels.icon(preset.name,preset.bank,preset.program)+" "+preset.name } ?: savedPreviews[id]?.takeIf{p->p.instrument==it}?.name ?: "Replacement" } ?: "Original") +
                    if (track.confirmed) " — confirmed" else " — not confirmed"
            })
            rows.addView(faderRow(id,true))
            button(rows,(if(instrument!=null&&!sfzApplied)"Preview " else "Play ")+InstrumentLabels.label(id)){
                if(instrument!=null&&!sfzApplied)previewTrack(id)
                else {stopPlayback();preview.removeAllViews();groupPreview.removeAllViews()
                    val dry=originals.getValue(id);val wet=sfzDrums[id]?.wav?:dry
                    playTrack(id,wet,dry.takeIf{wet!=dry},preview)}
            }
            if (id !in midi || sfzApplied) continue
            button(rows, "Replace with Best Instrument — "+InstrumentLabels.label(id)) { best(id) }
            button(rows, "Choose SoundFont for "+InstrumentLabels.label(id)) { choose(id) }
            if (instrument != null) {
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
        button(rows,"Reset all volumes to 0 dB"){
            if(runCatching{invalidateApprovedExport()}.isFailure){status("Cannot invalidate previous approved export.");return@button}
            volumes.clear();volumeEdited();persistVolumes()
            status("All volumes reset to 0 dB.")
        }
        if (midi.isNotEmpty()||drumIds.isNotEmpty()) {
            rows.addView(TextView(activity).apply { text = "Group audition: select converted MIDI or active drum tracks. Only the current drum mode plays." })
            button(rows, "Play Group") { previewGroup() }
        }
        button(rows, "Undo selection") {
            val last=sfzDrums.keys.lastOrNull{it in drumIds}
            if(last!=null){
                if(runCatching{invalidateApprovedExport()}.isFailure){status("Cannot invalidate previous export");return@button}
                clearSfzDrum(last);invalidatePreview();refresh();status("SFZ replacement undone for "+DrumStemPolicy.label(last))
            }else if(session.undo()){persistChoices();invalidatePreview();refresh()}
        }
        button(rows, "Redo selection") {
            if(sfzDrums.keys.any{it in drumIds})status("Undo active SFZ replacements first to redo SF2 selections.")
            else if(session.redo()){persistChoices();invalidatePreview();refresh()}
        }
        button(rows,if(selectionVisible)"7. Preview updated mix" else "7. Preview complete mix",readyForMix()&&logicalIncluded().isNotEmpty()){previewMix()}
        if (selectionVisible) {
            rows.addView(TextView(activity).apply { text = "Select instruments for final export" })
            for(id in visibleIds()){
                val track=session.snapshot().firstOrNull{it.id==id}
                rows.addView(CheckBox(activity).apply {
                    text = (if(id=="drums")DrumStemPolicy.label(id) else InstrumentLabels.label(id))+
                        if(id in sfzDrums)" — Replaced SFZ drums" else if(track?.instrument!=null)" — Replaced SoundFont" else " — Original audio"
                    isChecked = id in logicalIncluded()
                    setOnCheckedChangeListener { check, checked ->
                        val wasIncluded=id in logicalIncluded()
                        if(!usable()){if(checked!=wasIncluded)check.isChecked=wasIncluded;return@setOnCheckedChangeListener}
                        if(checked==wasIncluded)return@setOnCheckedChangeListener
                        if(runCatching{invalidateApprovedExport()}.isFailure){
                            status("Cannot invalidate previous approved export.");check.isChecked=wasIncluded;return@setOnCheckedChangeListener
                        }
                        drumRoute.setIncluded(wholeMode,included,id,checked)
                        invalidatePreview();refresh();status("Selection changed. Preview updated mix before export.")
                    }
                })
            }
            button(rows,"Select all export tracks") { if (runCatching { invalidateApprovedExport() }.isSuccess) { included.addAll(originals.keys); invalidatePreview(); refresh() } else status("Cannot invalidate previous approved export.") }
            button(rows,"Clear all export tracks") { if (runCatching { invalidateApprovedExport() }.isSuccess) { included.clear(); invalidatePreview(); refresh() } else status("Cannot invalidate previous approved export.") }
        }
        exportButton=Button(activity).apply{
            text="8. Export final WAV";isEnabled=readyForMix()&&logicalIncluded().isNotEmpty()&&(finalMix?.isFile==true||selectionVisible)
            setOnClickListener{if(usable()){
                finalMix?.takeIf { readyForMix() && AlignedWav.valid(it,44100,frames) }?.let(export)
                    ?: previewMix(exportNow=true)
            }}
        }
        rows.addView(requireNotNull(exportButton))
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
            savedPreviews[id]=LocalMixSnapshot.Preview(candidate.instrument,file,candidate.choice.preset.name)
            bestHistory[id]=result.history
            bestHistoryChanged(bestHistorySnapshot())
            lastPreset=candidate.instrument;presetSelected(candidate.instrument)
            persistChoices();invalidatePreview();refresh()
            val rank=result.history.ranked.indexOf(candidate.instrument)+1
            status("AI match $rank/"+result.history.ranked.size+": "+InstrumentLabels.label(candidate.choice.preset.name)+" — preview or confirm; press again for next best.")
            playTrack(id,file,source,preview)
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
        root.addView(faderRow(id,false))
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
            auditionFile?.takeUnless{f->savedPreviews.values.any{it.wav==f}}?.delete()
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
            if(verified && session.previewRendered(session.previewTicket(id))){
                savedPreviews[id]=LocalMixSnapshot.Preview(instrument,requireNotNull(auditionFile),e.preset.name)
                auditionFile=null // the selected render is now owned by the session
            }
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
                    if(savedPreviews.values.none{it.wav==wav})wav.delete()
                    if(dialog.isShowing){audition=null;message.text="Preview unavailable or stale.";refreshRows()}
                    return@worker
                }
                auditionFile=wav
                val controls=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
                auditionControls=controls
                // Start the shared host player exactly once; row rebinds only move this view.
                playTrack(id,wav,originals[id],controls)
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

    private data class DrumCandidate(val wav:File,val report:DrumRhythmAlignment.Report,val mappingVerified:Boolean,
        val actual:LongArray,val lockVerified:Boolean,val lockDetail:String,val manualEligible:Boolean,
        val differences:DrumHitTiming.Differences,val secondaryCount:Int,val primaryMatched:Int,val primaryReliable:Boolean)

    private data class DrumInput(val kits:List<com.musicstudiopro.sfz.SfzPackStore.Preset>,
        val profile:DrumRhythmAlignment.Profile,val timeline:DrumHitTiming.Plan,val residual:DrumResidualReplacement.Plan?,val measuredHiHat:Boolean)

    private fun chooseDrumKit(id:String){
        if(id !in drumRoute.drumIds(wholeMode))return
        val original=drumRoute.source(id)?:return
        val store=com.musicstudiopro.sfz.SfzPackStore(activity.applicationContext)
        val reference=DrumRhythmAlignment.validBpm(songBpm())
        val siblings=if(id=="drums_residual" || id in drumRoute.partIds)
            (drumRoute.partIds-id).filter{it!="drums_residual"}.map{it to requireNotNull(drumRoute.source(it))} else emptyList()
        val cachedPlan=appliedHitPlans[id]
        worker("AI Drum Transcription — "+DrumStemPolicy.label(id),{cancelled->
            if(cancelled())throw java.util.concurrent.CancellationException()
            check(com.musicstudiopro.sfz.SfizzEngine.available){"Native sfizz is unavailable in this build"}
            val kits=store.installed()
            require(kits.isNotEmpty()){"Install an SFZ drum kit with its samples in Instrument Library first."}
            val raw=if(id=="drums_residual")DrumRhythmAlignment.analyze(original,cancelled)
                else DrumRhythmAlignment.analyze(original,id,cancelled)
            require(raw.onsets.isNotEmpty()){"No original drum transients found. Keep original stem."}
            var measuredHiHat=false
            val events=try{
                val midiFile=com.musicstudiopro.sfz.EgmdDrumTranscriber.transcribe(activity.applicationContext,original,raw,reference,cancelled,id)
                DrumMidi.read(midiFile,frames)
            }catch(e:com.musicstudiopro.sfz.EgmdDrumTranscriber.NoUsableDrumHits){
                if(id!="hh")throw e
                measuredHiHat=true
                emptyList<DrumMidi.Event>()
            }
            require(events.all{it.note in DrumStemPolicy.notes(id)}){"MIDI contains a different drum class"}
            val siblingProfiles=siblings.map{(name,file)->
                if(id=="drums_residual")DrumRhythmAlignment.analyze(file,cancelled) else DrumRhythmAlignment.analyze(file,name,cancelled)
            }
            val residual=if(id=="drums_residual")
                DrumResidualReplacement.plan(original,raw,events,siblingProfiles,cancelled) else null
            val profile=if(residual!=null)raw else DrumHitTiming.filterLeakage(raw,events,siblingProfiles)
            val initial=DrumHitTiming.prepare(profile,residual?.events()?:events,id,raw.onsets.size-profile.onsets.size,residual).lock()
            val timeline=cachedPlan?.takeIf{it.frames==initial.frames&&it.anchors.contentEquals(initial.anchors)&&it.residual==initial.residual}?:initial
            DrumInput(kits,profile,timeline,residual,measuredHiHat)
        },{message->if(id=="hh"&&!disposed)AlertDialog.Builder(activity).setTitle("Hi-Hat transcription")
            .setMessage(message).setPositiveButton("OK",null).show()}){input->
            showDrumKits(id,store,input,original,reference)
        }
    }

    private fun showDrumKits(id:String,store:com.musicstudiopro.sfz.SfzPackStore,input:DrumInput,
                             original:File,reference:Double?){
        val kits=input.kits
        val sourceProfile=input.profile
        var plan=input.timeline
        fun requiredNotes()=plan.hits.map{it.note}.toSet()
        if(disposed)return
        drumDialog?.dismiss()
        val root=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;setPadding(16,8,16,8)}
        fun step(number:Int,title:String)=TextView(activity).apply{
            text="STEP $number — $title";textSize=14f;setPadding(0,10,0,4)
            setTypeface(typeface,android.graphics.Typeface.BOLD)
        }
        val message=TextView(activity).apply{text="Original "+DrumStemPolicy.label(id)+" timeline • Quantization OFF. A/B compares the same stem."+
                (if(input.measuredHiHat)" AI found no confident Hi-Hat hits; using measured isolated Hi-Hat attacks (estimated velocity)." else "")+
                (input.residual?.let{" Isolated residual hits eligible for replacement: "+it.windows.size+". Other regions remain original."}?:"")
            }
        root.addView(step(1,"SELECT AND CHECK SFZ KIT"))
        root.addView(message)
        root.addView(faderRow(id,false))
        val list=Spinner(activity).apply{adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,kits.map{it.name})}
        root.addView(list)
        val mappingStatus=TextView(activity)
        root.addView(mappingStatus)
        root.addView(step(2,"FIX MISSING / INVALID SFZ FILES"))
        val importKit=Button(activity).apply{text="OPEN SFZ LIBRARY — IMPORT COMPLETE KIT"}
        root.addView(importKit)
        root.addView(TextView(activity).apply{
            text="If an Include is Missing, a sample path is Not Found, or the SFZ reports No opcodes, import the complete matching kit ZIP or extracted folder (including its relative subfolders and samples). Then close and reopen this kit dialog to validate the newly installed copy. No unverified download is performed."
            textSize=13f
        })
        root.addView(step(3,"CHECK MIDI MAPPING AND AUDIBILITY"))
        val mappingButton=Button(activity).apply{text="MIDI Note Mapping — AUTO / MANUAL"}
        root.addView(mappingButton)
        val auditionMapping=Button(activity).apply{text="AUDITION MAPPED DRUM SOUNDS"}
        root.addView(auditionMapping)
        val timingReport=TextView(activity).apply{
            text="Original drum BPM: "+(sourceProfile.bpm?.let{String.format(java.util.Locale.US,"%.1f",it)}?:"uncertain")+
                (reference?.let{" • Song BPM (Inspect): "+String.format(java.util.Locale.US,"%.1f",it)}?:"")
        }
        root.addView(timingReport)
        val baseline=timingReport.text.toString()
        val lock=CheckBox(activity).apply{text="All beats same as original drum hits";isChecked=plan.lockedCount==plan.hits.size&&plan.extra==0}
        root.addView(lock)
        val editInfo=TextView(activity).apply{text=plan.describe()}
        root.addView(editInfo)
        var selectedHit:Int?=null
        var selectedAnchor:Long?=null
        val selectionInfo=TextView(activity).apply{text="Tap either timeline; drag a blue SFZ trigger or a matched gold audio hit. Dragging unlocks exact timing."}
        var onEdit:(Int,Long,Long?)->Unit={_,_,_->}
        val timeline=DrumHitTimelineView(activity,plan,{i,f,a->onEdit(i,f,a)}){a,i->
            selectedAnchor=a;selectedHit=i
            val hit=plan.hits.firstOrNull{it.id==i}
            val previous=hit?.let{h->plan.hits.lastOrNull{it.frame<h.frame}}
            fun sec(f:Long)=String.format(java.util.Locale.US,"%.4f s",f/44100.0)
            val sourceInterval=a?.let{anchor->DrumHitTiming.nearest(plan.anchors,anchor)?.takeIf{it>0}?.let{anchor-plan.anchors[it-1]}}
            val intervalText=sourceInterval?.let{" • original interval "+sec(it)}?:""
            selectionInfo.text=if(hit!=null)"MIDI "+hit.note+" • SFZ "+sec(hit.frame)+
                (hit.original?.let{" • original "+sec(it)}?:" • no assigned original")+
                (previous?.let{" • SFZ interval "+sec(hit.frame-it.frame)}?:"")+intervalText
                else if(a!=null)"Original attack "+sec(a)+intervalText else "Select a hit"
        }
        val height=(176*activity.resources.displayMetrics.density).toInt()
        root.addView(timeline,LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,height))
        root.addView(selectionInfo)
        val zoom=Spinner(activity).apply{adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,listOf("1 second","2 seconds","5 seconds","10 seconds","30 seconds"));setSelection(1)}
        root.addView(zoom)
        val position=SeekBar(activity).apply{max=10000;progress=0;contentDescription="Timeline position"}
        root.addView(position)
        val nav=LinearLayout(activity).apply{orientation=LinearLayout.HORIZONTAL}
        val previousWindow=Button(activity).apply{text="Previous window"}
        val nextWindow=Button(activity).apply{text="Next window"}
        nav.addView(previousWindow,LinearLayout.LayoutParams(0,-2,1f));nav.addView(nextWindow,LinearLayout.LayoutParams(0,-2,1f));root.addView(nav)
        var windowSize=minOf(frames,88200L)
        fun windowStart()=((frames-windowSize).coerceAtLeast(0)*position.progress/10000L)
        fun updateWindow(){timeline.setWindow(windowStart(),windowSize)}
        fun jumpTo(frame:Long){
            val maxStart=(frames-windowSize).coerceAtLeast(0)
            position.progress=if(maxStart==0L)0 else ((frame.coerceIn(0L,maxStart)*10000L)/maxStart).toInt()
            updateWindow()
        }
        zoom.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
            override fun onNothingSelected(parent:AdapterView<*>?){}
            override fun onItemSelected(parent:AdapterView<*>?,view:android.view.View?,index:Int,id:Long){
                val start=windowStart();windowSize=minOf(frames,listOf(1,2,5,10,30)[index]*44100L);jumpTo(start)
            }
        }
        position.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
            override fun onStartTrackingTouch(bar:SeekBar?){}
            override fun onStopTrackingTouch(bar:SeekBar?){}
            override fun onProgressChanged(bar:SeekBar?,value:Int,fromUser:Boolean){updateWindow()}
        })
        previousWindow.setOnClickListener{jumpTo(windowStart()-windowSize)}
        nextWindow.setOnClickListener{jumpTo(windowStart()+windowSize)}
        val addHit=Button(activity).apply{text="Add hit at selected original attack";visibility=if(plan.residual)android.view.View.GONE else android.view.View.VISIBLE}
        val removeHit=Button(activity).apply{text="Remove selected SFZ trigger";visibility=if(plan.residual)android.view.View.GONE else android.view.View.VISIBLE}
        root.addView(addHit);root.addView(removeHit)
        val resetHits=Button(activity).apply{text="Reset hit timing to original"}
        root.addView(resetHits)
        val autoFix=Button(activity).apply{text="Auto fix missing & extra triggers";visibility=if(plan.residual)android.view.View.GONE else android.view.View.VISIBLE}
        val velocityFix=Button(activity).apply{text="Auto velocity correction — unverified hits";isEnabled=false;visibility=if(plan.residual)android.view.View.GONE else android.view.View.VISIBLE}
        val nextMismatch=Button(activity).apply{text="Next mismatched hit"}
        root.addView(autoFix);root.addView(velocityFix);root.addView(nextMismatch)
        root.addView(step(4,"PREVIEW AND VERIFY RHYTHM"))
        val playButton=Button(activity).apply{text="Preview selected kit"}
        val apply=Button(activity).apply{text="Apply selected drum kit";isEnabled=false}
        root.addView(playButton)
        root.addView(step(5,"MANUAL CONFIRMATION AND APPLY"))
        val review=CheckBox(activity).apply{
            text="I compared Original / Replaced (A/B). Accept any rhythm or mapping warning and keep original available for Undo."
            isEnabled=false
        }
        root.addView(review);root.addView(apply)
        val controls=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL};root.addView(controls)
        val dialog=AlertDialog.Builder(activity).setTitle("SFZ Drum Kit Library — "+DrumStemPolicy.label(id)).setView(android.widget.ScrollView(activity).apply{addView(root)})
            .setNegativeButton("Close",null).create()
        drumDialog=dialog
        var renderedIndex=-1
        var rendering=false
        var approved=false
        var manualEligible=false
        var measuredDiff:DrumHitTiming.Differences?=null
        var mismatchCursor=-1L
        var mappingWav:File?=null
        val context=activity.applicationContext
        fun mappingSummary(){
            val preset=kits.getOrNull(list.selectedItemPosition)?:return
            mappingStatus.text=runCatching{
                val map=com.musicstudiopro.sfz.DrumKitMappings.resolve(context,preset.file)
                val needed=requiredNotes()
                val missing=com.musicstudiopro.sfz.DrumKitMappings.voices.filter{it.note in needed&&map.keys[it.note]==null}.map{it.name}
                map.title+(if(missing.isEmpty())"" else " — unmapped: "+missing.joinToString())+
                    if(map.title.startsWith("General MIDI")) "\nUnverified layout: audition notes, check the kit mapping, then Save to confirm." else ""
            }.getOrElse{it.message?:"Invalid kit mapping"}
        }
        fun discard(){
            stopPlayback();controls.removeAllViews()
            candidateDrum?.delete();candidateDrum=null;mappingWav?.delete();mappingWav=null
            renderedIndex=-1;approved=false;manualEligible=false;measuredDiff=null;mismatchCursor=-1
            review.isChecked=false;review.isEnabled=false
            apply.isEnabled=false;apply.text="Apply selected drum kit";velocityFix.isEnabled=false;timingReport.text=baseline
            timeline.setTimeline(plan);editInfo.text=plan.describe()
            if(selectedHit!=null&&plan.hits.none{it.id==selectedHit}){
                selectedHit=null;selectedAnchor=null;timeline.focus(null,null);selectionInfo.text="Select a hit"
            }
        }
        fun setRendering(value:Boolean){
            rendering=value;list.isEnabled=!value;playButton.isEnabled=!value
            mappingButton.isEnabled=!value;auditionMapping.isEnabled=!value
            timeline.isEnabled=!value;lock.isEnabled=!value;addHit.isEnabled=!value;removeHit.isEnabled=!value;resetHits.isEnabled=!value
            autoFix.isEnabled=!value;nextMismatch.isEnabled=!value
            velocityFix.isEnabled=!value&&measuredDiff?.missing?.isNotEmpty()==true
            review.isEnabled=!value&&manualEligible
            apply.isEnabled=!value&&(approved||(manualEligible&&review.isChecked))
        }
        review.setOnCheckedChangeListener{_,checked->
            apply.isEnabled=!rendering&&(approved||(manualEligible&&checked))
            apply.text=if(manualEligible&&checked)"Apply selected drum kit — manually confirmed" else "Apply selected drum kit"
        }
        var suppressLock=false
        fun changed(note:String){
            discard();mappingSummary();message.text=note+" Preview the kit again to verify the actual SFZ audio."
        }
        fun unlock(){
            suppressLock=true;lock.isChecked=false;suppressLock=false
        }
        lock.setOnCheckedChangeListener{_,checked->
            if(!suppressLock&&!rendering){
                if(checked)plan=plan.lock()
                changed(if(checked)"Matched triggers snapped to exact original sample timestamps. Unassigned attacks or unmatched triggers require review." else "Manual timing unlocked.")
            }
        }
        onEdit={i,f,a->
            if(!rendering&&usable()){
                plan=plan.move(i,f,a);unlock()
                timeline.selectHit(i)
                val hit=plan.hits.firstOrNull{it.id==i}
                if(hit!=null)selectionInfo.text="Edited MIDI "+hit.note+" • "+String.format(java.util.Locale.US,"%.4f s",hit.frame/44100.0)
                changed("SFZ trigger edited. Original audio and hit timestamps are unchanged.")
            }
        }
        resetHits.setOnClickListener{
            if(!rendering&&usable()){
                plan=input.timeline.lock();suppressLock=true;lock.isChecked=true;suppressLock=false
                selectedHit=null;selectedAnchor=null;timeline.selectHit(null);changed("Original timing lock restored.")
            }
        }
        addHit.setOnClickListener{
            val at=selectedAnchor
            if(rendering||!usable()||plan.residual)return@setOnClickListener
            if(at==null){message.text="Tap a green original attack first.";return@setOnClickListener}
            val notes=com.musicstudiopro.sfz.DrumKitMappings.voices.filter{it.note in DrumStemPolicy.notes(id)&&plan.hits.none{h->h.original==at&&h.note==it.note}}
            if(notes.isEmpty()){message.text="This original attack already has a trigger for each allowed drum class.";return@setOnClickListener}
            AlertDialog.Builder(activity).setTitle("Choose the actual drum sound").setItems(notes.map{it.name}.toTypedArray()){_,index->
                if(!rendering&&dialog.isShowing&&usable()){
                    val v=plan.hits.map{it.velocity}.sorted().let{if(it.isEmpty())90 else it[it.size/2]}
                    plan=plan.add(at,notes[index].note,v);changed("Added a manually classified hit at the original timestamp; velocity estimated.")
                }
            }.setNegativeButton("Cancel",null).show()
        }
        removeHit.setOnClickListener{
            val i=selectedHit
            if(rendering||!usable()||plan.residual)return@setOnClickListener
            if(i==null){message.text="Tap a blue SFZ trigger first.";return@setOnClickListener}
            if(plan.hits.size<=1){message.text="Keep at least one trigger, or close and keep the original.";return@setOnClickListener}
            plan=plan.remove(i);selectedHit=null;selectedAnchor=null;timeline.focus(null,null);selectionInfo.text="Select a hit";changed("Selected replacement trigger removed.")
        }
        autoFix.setOnClickListener{
            if(rendering||!usable()||plan.residual)return@setOnClickListener
            val old=plan
            val repaired=DrumHitTiming.repairSchedule(old,sourceProfile,id)
            if(repaired.hits==old.hits){
                message.text=if(old.missing>0)"Unassigned original hits need the correct drum class; select a green hit and Add Hit. Multi-voice class is never guessed." else
                    "No missing/extra triggers to repair. If some audio attacks are unverified after Preview, try Auto Velocity Correction."
                return@setOnClickListener
            }
            plan=repaired
            suppressLock=true;lock.isChecked=true;suppressLock=false
            changed("Schedule corrected: "+(old.extra-plan.extra)+" unassigned triggers removed; "+(old.missing-plan.missing)+" missing original attacks assigned. "+plan.missing+" still need review. Original timestamps unchanged.")
            playButton.performClick()
        }
        velocityFix.setOnClickListener{
            if(rendering||!usable()||plan.residual)return@setOnClickListener
            val diff=measuredDiff?:return@setOnClickListener
            val corrected=DrumHitTiming.correctVelocity(plan,diff.missing)
            val count=plan.hits.zip(corrected.hits).count{(a,b)->a.velocity!=b.velocity}
            if(count==0){message.text="No eligible velocity changes. Try another kit or compare A/B for manual confirmation.";return@setOnClickListener}
            plan=corrected
            changed("Adjusted velocity of "+count+" unverified hits (one bounded retry). Timing and other velocities unchanged.")
            playButton.performClick()
        }
        nextMismatch.setOnClickListener{
            if(rendering||!usable())return@setOnClickListener
            val assigned=plan.assigned
            val pending=plan.anchors.filter{it !in assigned}.map{it to "No assigned trigger"}+
                plan.hits.filter{it.original==null}.map{it.frame to "Extra trigger"}+
                plan.hits.filter{it.original!=null&&it.original!=it.frame}.map{it.original!! to "Shifted trigger"}+
                (measuredDiff?.let{d->d.missing.map{it to "No verified audio hit within 20 ms"}+
                    d.extra.map{it to "Extra measured audio hit"}+d.shifted.map{it to "Audio timing difference over 8 ms"}}?:emptyList())
            val ordered=pending.sortedBy{it.first}.distinctBy{it.first}
            if(ordered.isEmpty()){message.text=if(measuredDiff==null)"No schedule mismatch. Preview the kit to verify rendered audio." else "No mismatch in this timeline.";return@setOnClickListener}
            val target=ordered.firstOrNull{it.first>mismatchCursor}?:ordered.first()
            mismatchCursor=target.first
            val hit=plan.hits.firstOrNull{it.original==target.first}?:plan.hits.firstOrNull{it.frame==target.first}
            selectedAnchor=target.first.takeIf{plan.anchors.binarySearch(it)>=0};selectedHit=hit?.id
            jumpTo((target.first-windowSize/2).coerceAtLeast(0))
            timeline.focus(selectedAnchor,selectedHit)
            selectionInfo.text=target.second+" at "+String.format(java.util.Locale.US,"%.4f s",target.first/44100.0)+" • "+(ordered.indexOf(target)+1)+"/"+ordered.size
        }
        auditionMapping.setOnClickListener{
            if(rendering||!usable())return@setOnClickListener
            discard()
            val preset=kits.getOrNull(list.selectedItemPosition)?:return@setOnClickListener
            setRendering(true)
            worker("Audition MIDI note mapping",{cancelled->
                val mapping=com.musicstudiopro.sfz.DrumKitMappings.resolve(context,preset.file)
                val needed=requiredNotes()
                val mapped=com.musicstudiopro.sfz.DrumKitMappings.voices.filter{it.note in needed}.mapNotNull{v->mapping.keys[v.note]?.let{v.name to it}}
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
                playTrack(id,wav,null,controls)
            }
        }
        importKit.setOnClickListener{
            if(rendering||!usable())return@setOnClickListener
            runCatching {
                activity.startActivity(android.content.Intent(activity,com.musicstudiopro.soundpacks.SoundStoreActivity::class.java))
            }.onFailure { message.text=it.message?:"Could not open the SFZ Instrument Library." }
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
            val preset=kits[index];val renderedPlan=plan;val exactMode=lock.isChecked;setRendering(true)
            message.text="Rendering "+preset.name+" • compensating sample attack delay..."
            val expected=revision
            worker("SFZ drum preview",{cancelled->
                val mapping=com.musicstudiopro.sfz.DrumKitMappings.resolve(context,preset.file)
                val events=mapping.render(renderedPlan.events())
                val dest=File(activity.cacheDir,"drum-replacement-"+java.util.UUID.randomUUID()+".wav")
                val sampled=if(input.residual!=null)File(activity.cacheDir,"drum-residual-samples-"+java.util.UUID.randomUUID()+".wav") else dest
                try{
                    store.withValidated(preset,cancelled){file->
                        com.musicstudiopro.sfz.SfizzEngine.renderAligned(file,events,frames,sampled,reference?:sourceProfile.bpm,cancelled)
                    }
                    input.residual?.let{DrumResidualReplacement.compose(original,sampled,dest,it,cancelled)}
                    val independentlyMeasured=if(input.residual!=null)DrumRhythmAlignment.analyze(dest,cancelled)
                        else DrumRhythmAlignment.analyze(dest,id,cancelled)
                    // One-to-one secondary evidence for weak transients only.
                    // Keep the existing residual verification strictly unchanged.
                    val verification=if(input.residual==null)DrumHitTiming.verifyAudio(renderedPlan.anchors,independentlyMeasured)
                        else DrumHitTiming.VerifiedAudio(independentlyMeasured,0)
                    val replaced=verification.profile
                    val report=DrumRhythmAlignment.compare(sourceProfile,replaced,reference)
                    val primaryReport=DrumRhythmAlignment.compare(sourceProfile,independentlyMeasured,reference)
                    val primaryReliable=primaryReport.originalCoverage>=0.75&&primaryReport.replacementCoverage>=0.75
                    // A long unchanged residual cannot mask a failed edit:
                    // check each eligible hit against the separately rendered
                    // samples, in addition to the full composite comparison.
                    val wet=if(input.residual!=null)DrumRhythmAlignment.analyze(sampled,cancelled) else replaced
                    val residualVerified=input.residual?.let{safe->
                        fun near(onsets:LongArray,frame:Long):Boolean{
                            val index=onsets.binarySearch(frame)
                            if(index>=0)return true
                            val at=-index-1
                            return listOfNotNull(onsets.getOrNull(at-1),onsets.getOrNull(at)).any{
                                kotlin.math.abs(it-frame)<=882L
                            }
                        }
                        safe.windows.indices.all{index->
                            val anchor=renderedPlan.anchors[index]
                            near(wet.onsets,anchor)&&near(replaced.onsets,anchor)
                        }
                    }?:true
                    val audible=if(input.residual!=null)wet.onsets else replaced.onsets
                    val allAudible=DrumHitTiming.allAnchorsAudible(renderedPlan.anchors,audible)
                    val allScheduled=renderedPlan.missing==0&&renderedPlan.extra==0&&renderedPlan.lockedCount==renderedPlan.hits.size
                    val lockVerified=residualVerified&&(!exactMode||(allScheduled&&allAudible))
                    val lockDetail=(if(!residualVerified)"An isolated residual hit failed its safety check. Original retained. " else "")+
                        (if(!exactMode)"Manual timing mode; independent rhythm check still required."
                    else "Exact mode: "+(if(allScheduled)"all detected original attacks assigned at exact timestamps" else "unassigned attacks or unmatched triggers remain")+
                        "; "+(if(allAudible)"every anchor has a measured audio hit within 20 ms" else "one or more original anchors lack an audible match within 20 ms")+".")
                    val mapVerified=!mapping.title.startsWith("General MIDI")
                    val diff=DrumHitTiming.differences(renderedPlan.anchors,audible)
                    // Explicit listening approval is offered for every kit and drum
                    // type after native rendering succeeds, including residual.
                    // Never approve silence, missing files, invalid duration or a
                    // failed sampler render. Automatic checks stay strict.
                    val manual=DrumHitTiming.manualRenderAvailable(frames,AlignedWav.valid(dest,44100,frames),AlignedWav.hasSignal(sampled,frames,cancelled))
                    DrumCandidate(dest,report,mapVerified,audible,lockVerified,lockDetail,manual,diff,verification.secondary,primaryReport.matched,primaryReliable)
                }catch(e:Throwable){dest.delete();throw e}
                finally{if(sampled!=dest)sampled.delete()}
            },{error->
                setRendering(false)
                if(dialog.isShowing)message.text=error
            }){result->
                setRendering(false)
                val wav=result.wav
                if(!dialog.isShowing || disposed || expected!=revision || index!=list.selectedItemPosition){wav.delete();return@worker}
                candidateDrum=wav;renderedIndex=index
                approved=result.manualEligible&&result.report.passed&&result.mappingVerified&&result.lockVerified&&result.primaryReliable
                manualEligible=result.manualEligible
                measuredDiff=result.differences
                review.isEnabled=manualEligible
                review.isChecked=false
                apply.isEnabled=approved
                velocityFix.isEnabled=!plan.residual&&result.differences.missing.isNotEmpty()
                timingReport.text=result.report.describe()+"\n"+result.lockDetail+
                    "\nPrimary matched attacks: "+result.primaryMatched+" • secondary measured weak attacks: "+result.secondaryCount+
                    " • unresolved audio hits (>20 ms): "+result.differences.missing.size+
                    " • extra measured hits: "+result.differences.extra.size+
                    "\nRed crosses = unverified audio attacks. Use Next Mismatched Hit to review."
                timeline.setTimeline(plan,result.actual)
                message.text=when{
                    manualEligible&&!approved -> "Rhythm or mapping warning remains. Listen to Original / Replaced (A/B). If satisfied, tick manual confirmation below Preview to enable Apply. This is NOT a passed automatic check."
                    !result.report.passed || !result.lockVerified || !result.primaryReliable -> "Rhythm check did not pass. Auto-fix schedule, correct velocity, review mismatches, or choose a compatible kit. Original drums kept."
                    !result.mappingVerified -> "Timing check passed. Audition and confirm this kit’s MIDI Note Mapping, then preview again."
                    else -> "Timing check passed. Use A/B at the same position to compare; apply only if satisfied."
                }
                playTrack(id,wav,original,controls)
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
            val manual=manualEligible&&review.isChecked
            if(rendering || !usable() || (!approved&&!manual) || id !in drumRoute.drumIds(wholeMode) || renderedIndex!=list.selectedItemPosition || !AlignedWav.valid(wav,44100,frames))return@setOnClickListener
            if(runCatching{invalidateApprovedExport()}.isFailure){message.text="Cannot invalidate previous approved export";return@setOnClickListener}
            stopPlayback();sfzDrums.remove(id)?.wav?.delete()
            sfzDrums[id]=AppliedDrum(original,wav,kits[renderedIndex].name,manual);appliedHitPlans[id]=plan;candidateDrum=null
            if(id in originals)session.keepOriginal(id)
            persistChoices();invalidatePreview();refresh();dialog.dismiss()
            status("SFZ "+DrumStemPolicy.label(id)+" applied "+(if(manual)"by manual A/B confirmation; rhythm warning remains." else "after automatic rhythm check.")+" Original audio retained.")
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
        val source = originals.getValue(id)
        currentPreviews()[id]?.let{p->
            stopPlayback();preview.removeAllViews();playTrack(id,p.wav,source,preview);return
        }
        val choice = choices[instrument] ?: run{status("Install or choose the required SoundFont.");return}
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
            savedPreviews[id]=LocalMixSnapshot.Preview(instrument,file,choice.preset.name)
            status("Replacement ready. Confirm $id or listen to any portion (optional).")
            refresh()
            playTrack(id,file,source,preview)
        }
    }

    private fun previewGroup() {
        val ids=groupSelected.intersect(visibleIds())
        if(ids.isEmpty()){status("Tick one or more Group checkboxes in the current mode first.");return}
        val active=routed(ids)
        val selection=runCatching{synthesisChoices(ids)}.getOrElse{status(it.message?:"Group selection unavailable");return}
        stopPlayback();preview.removeAllViews();groupPreview.removeAllViews()
        val expected=revision
        val sfzReferences=sfzLevelReferences(active.keys)
        worker("Preparing synchronized group...",{cancelled->
            ReplacementMixEngine(activity.applicationContext).prepareLive(active,selection,frames,sfzReferences,cancelled)
        }){source->
            if(disposed||expected!=revision||ids!=groupSelected.intersect(visibleIds())){
                source.close();status("Group preview unavailable or stale.");return@worker
            }
            status("Group ready — individual dB faders are live.")
            playLive(source,null,groupPreview)
            button(groupPreview,"Stop Group"){stopPlayback()}
        }
    }

    private data class DrumFamilyPreview(val dry:File,val wet:File,val report:DrumRhythmAlignment.Report,val manualAvailable:Boolean)

    private fun renderDrumFamily(original:Map<String,File>,active:Map<String,File>,
                                 selection:Map<String,ReplacementMixEngine.Replacement>,reference:Double?,
                                 cancelled:()->Boolean):DrumFamilyPreview{
        val engine=ReplacementMixEngine(activity.applicationContext)
        val dry=engine.render(original,emptyMap(),frames,cancelled)
        val wet=engine.render(active,selection,frames,cancelled)
        val source=DrumRhythmAlignment.analyze(dry,"drums",cancelled)
        val measured=if(wet==dry)source else DrumRhythmAlignment.analyze(wet,"drums",cancelled)
        val replaced=if(wet==dry)source else DrumHitTiming.verifyAudio(source.onsets,measured).profile
        // These mixes are managed, content-addressed FullTrackRenderer cache
        // files, possibly referenced by an existing export; do not delete.
        return DrumFamilyPreview(dry,wet,DrumRhythmAlignment.compare(source,replaced,reference),
            DrumHitTiming.manualRenderAvailable(frames,AlignedWav.valid(wet,44100,frames),AlignedWav.hasSignal(wet,frames,cancelled)))
    }

    private fun previewDrumFamily(ids:Set<String> = drumRoute.drumIds(wholeMode)){
        if(ids.isEmpty()||!drumRoute.drumIds(wholeMode).containsAll(ids))return
        val original=drumRoute.route(wholeMode,ids,emptyMap())
        val active=routed(ids)
        val selection=runCatching{synthesisChoices(ids)}.getOrElse{status(it.message?:"Drum group unavailable");return}
        val reference=DrumRhythmAlignment.validBpm(songBpm())
        val levelReferences=sfzLevelReferences(active.keys)
        invalidatePreview()
        val expected=revision
        worker("Preparing original / replaced drum group A/B",{cancelled->
            val result=renderDrumFamily(original,active,selection,reference,cancelled)
            val engine=ReplacementMixEngine(activity.applicationContext)
            val wet=engine.prepareLive(active,selection,frames,levelReferences,cancelled)
            try{
                val dry=engine.prepareLive(original,emptyMap(),frames,emptyMap(),cancelled)
                Triple(result,wet,dry)
            }catch(e:Throwable){wet.close();throw e}
        }){(result,wet,dry)->
            if(disposed||expected!=revision||!AlignedWav.valid(result.dry,44100,frames)||!AlignedWav.valid(result.wet,44100,frames)){
                wet.close();dry.close();return@worker
            }
            groupPreview.addView(TextView(activity).apply{text="Drum group timing "+(if(result.report.passed)"check passed" else "check did not pass")+"\n"+result.report.describe()})
            status(if(result.report.passed)"Drum group A/B ready. No parent/child overlap." else
                "Drum group A/B ready; rhythm warning remains. Compare both mixes, correct individual replacements or explicitly confirm an eligible combined preview.")
            playLive(wet,dry,groupPreview)
            if(!result.report.passed&&result.manualAvailable){
                groupPreview.addView(CheckBox(activity).apply{
                    text="I compared the combined original/replaced drums (A/B). Accept this rhythm warning for the same included tracks."
                    setOnCheckedChangeListener{check,checked->
                        if(disposed||revision!=expected||!usable()){if(checked)check.isChecked=false;return@setOnCheckedChangeListener}
                        groupApproval=if(checked)GroupApproval(ids.toSet(),result.dry,result.wet) else null
                        status(if(checked)"Combined drums manually confirmed. Preview the final mix; the rhythm warning remains." else "Combined manual confirmation cleared.")
                    }
                })
            }
        }
    }

    private fun previewMix(exportNow:Boolean=false) {
        if(!readyForMix())return
        val ids=logicalIncluded()
        if(ids.isEmpty())return
        val active=routed(ids)
        val selection=runCatching{synthesisChoices(ids)}.getOrElse{status(it.message?:"Mix unavailable");return}
        val selectedDrums=ids.intersect(drumRoute.drumIds(wholeMode))
        val checkFamily=selectedDrums.size>1&&selectedDrums.any{it in sfzDrums}
        val reference=DrumRhythmAlignment.validBpm(songBpm())
        val dryDrums=if(checkFamily)drumRoute.route(wholeMode,selectedDrums,emptyMap())else emptyMap()
        val wetDrums=active.filterKeys{it in selectedDrums}
        val drumChoices=selection.filterKeys{it in selectedDrums}
        // Only an explicit A/B confirmation for exactly these immutable group
        // renders is accepted, and every later edit invalidates it.
        val gain=renderVolumes(active.keys)
        val sfzReferences=sfzLevelReferences(active.keys)
        val matchingApproval=groupApproval?.takeIf{it.ids==selectedDrums}
        val anyManual=selectedDrums.any{sfzDrums[it]?.manualReview==true}
        if(!exportNow)invalidatePreview()
        val expected = revision
        worker(if(exportNow)"Rendering current volumes for export..." else "Preparing aligned live mix...", { cancelled ->
            if(checkFamily){
                val group=renderDrumFamily(dryDrums,wetDrums,drumChoices,reference,cancelled)
                val confirmed=group.manualAvailable&&matchingApproval!=null&&(matchingApproval.dry==group.dry||FullTrackRenderer.sha256(matchingApproval.dry,cancelled)==FullTrackRenderer.sha256(group.dry,cancelled))&&
                    (matchingApproval.wet==group.wet||FullTrackRenderer.sha256(matchingApproval.wet,cancelled)==FullTrackRenderer.sha256(group.wet,cancelled))
                require(group.report.passed||confirmed){"Combined drum rhythm check failed. Preview the same included drums (A/B) and confirm an eligible warning, or correct/undo individual choices. Original stems retained.\n"+group.report.describe()}
            }
            val engine=ReplacementMixEngine(activity.applicationContext)
            val file=engine.renderWithFaderGains(active, selection, frames, gain, sfzReferences, cancelled){ com.musicstudiopro.ProcessingProgress.report("Full mix rendering",(it*100000).toLong(),100000) }
            val live=if(exportNow)null else engine.prepareLive(active,selection,frames,sfzReferences,cancelled)
            file to live
        }) { (file,live) ->
            if (expected != revision || disposed || !readyForMix() || !AlignedWav.valid(file,44100,frames)) {
                live?.close();status("Full mix unavailable or stale.");return@worker
            }
            finalMix = file;volumeDirty=false
            groupApproval=matchingApproval
            selectionVisible = true
            status(if(anyManual||matchingApproval!=null)"Full mix ready with manually confirmed rhythm warning. Original audio retained." else
                "Full mix ready — individual dB faders are live.")
            refresh()
            if(exportNow)job?.invokeOnCompletion{cause->if(cause==null)activity.window.decorView.post{
                if(!disposed&&finalMix==file&&usable())export(file)
            }}
            else if(live!=null)playLive(live,null,preview)
        }
    }
}
