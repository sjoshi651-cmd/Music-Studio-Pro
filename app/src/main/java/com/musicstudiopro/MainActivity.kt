package com.musicstudiopro

import java.io.File
import com.musicstudiopro.replacement.LiveMixPlayer
import com.musicstudiopro.replacement.LiveMixSource
import com.musicstudiopro.replacement.FaderMixPlan
import com.musicstudiopro.replacement.AlignedWav
import com.musicstudiopro.replacement.ReplacementMixEngine
import com.musicstudiopro.soundpacks.InstrumentLabels
import android.media.MediaPlayer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private var player: MediaPlayer? = null
    private var livePlayer:LiveMixPlayer?=null
    private var livePreparation:kotlinx.coroutines.Job?=null
    private var liveEpoch=0L
    private var liveOriginalGroup=false
    private fun currentFaders()=replacementPanel?.volumeSnapshot().orEmpty()
    private fun updateLiveFaders(gains:Map<String,Int>){livePlayer?.setGains(gains)}

    private var playingStem = false
    private var activeStem: File? = null
    private var playbackReady = false
    private var autoStart = true
    private var draggingStem = false
    private var stemControls: StemControls? = null
    private var loopBoundsMs: IntRange? = null
    private val playbackHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private data class StemControls(val toggle: Button, val seek: SeekBar, val time: TextView,
        val back: Button, val forward: Button)
    private val playbackTick = object : Runnable {
        override fun run() {
            val p = player
            val bounds = loopBoundsMs
            if (bounds != null && playbackReady && p != null) runCatching {
                if (p.isPlaying && p.currentPosition >= bounds.last) p.seekTo(bounds.first.toLong(),MediaPlayer.SEEK_CLOSEST)
            }
            refreshStemControls()
            playbackHandler.postDelayed(this, 100)
        }
    }
    private fun clock(ms: Int): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return java.lang.String.format(java.util.Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
    }
    private fun refreshStemControls() {
        val controls = stemControls ?: return
        if (!playingStem || !playbackReady) return
        val live=livePlayer
        val p=player
        if(live==null&&p==null)return
        runCatching {
            val duration = (live?.duration ?: requireNotNull(p).duration).coerceAtLeast(0)
            val position = (live?.currentPosition ?: requireNotNull(p).currentPosition).coerceIn(0, duration)
            controls.seek.max = duration
            if (!draggingStem) {
                controls.seek.progress = position
                controls.time.text = clock(position) + " / " + clock(duration)
            }
            controls.toggle.text = if (live?.isPlaying ?: requireNotNull(p).isPlaying) "Pause" else "Play"
        }
    }
    private fun releasePlayback() {
        liveEpoch++
        livePreparation?.cancel();livePreparation=null
        livePlayer?.close();livePlayer=null;liveOriginalGroup=false
        cancelInstrumentPreparation()
        auditionButton?.apply { text = "Play"; isEnabled = true }
        auditionButton = null
        val previous = player
        player = null
        runCatching { previous?.release() }
        auditionScratch?.deleteRecursively()
        auditionScratch = null
        stemControls?.let {
            it.toggle.text = "Play"
            it.toggle.isEnabled = true
            it.seek.isEnabled = false
            it.seek.progress = 0
            it.time.text = "00:00 / 00:00"
            it.back.isEnabled = false
            it.forward.isEnabled = false
        }
        stemControls = null
        loopBoundsMs = null
        activeStem = null
        playingStem = false
        playbackReady = false
        draggingStem = false
        autoStart = true
        if (::play.isInitialized) play.isEnabled = selected != null
    }
    private fun seekStem(position: Int) {
        livePlayer?.let{it.seekTo(position);return}
        val p = player ?: return
        if (!playingStem || !playbackReady) return
        runCatching { p.seekTo(position.coerceIn(0, p.duration).toLong(), MediaPlayer.SEEK_CLOSEST) }
            .onFailure { status.text = it.message ?: "Seek failed" }
    }
    private var groupJob: kotlinx.coroutines.Job? = null
    private var groupEpoch = 0
    private var groupPanel: LinearLayout? = null
    private var groupButton: Button? = null
    private fun invalidateGroup() {
        groupEpoch++
        groupJob?.cancel()
        if (groupJob?.isCompleted != false) groupJob = null
        groupButton?.isEnabled = true
        if (liveOriginalGroup || activeStem?.parentFile?.name == "stem-group-mixes") releasePlayback()
        groupPanel?.removeAllViews()
    }
    private fun targetFor(label: String, names: Set<String>): String? {
        val key = label.lowercase(java.util.Locale.ROOT).trim().replace(Regex("[ _]+"), "-")
        val aliases = mapOf("drum" to "drums", "drum-kit" to "drums", "bass-guitar" to "bass",
            "snare-drum" to "snare", "bass-drum" to "kick", "cymbal" to "cymbals", "hi-hat" to "hh", "hihat" to "hh", "ride-cymbal" to "ride", "crash-cymbal" to "crash", "synthesizer" to "synth")
        val target=aliases[key] ?: key
        return names.firstOrNull { it.replace('_','-') == target }
            ?: "cymbals".takeIf { target in setOf("ride","crash") && it in names }
    }
    private fun renderGroup(inputs: List<File>, cancelled: () -> Boolean): File {
        val dir = File(cacheDir, "group-pcm-" + java.util.UUID.randomUUID())
        check(dir.mkdirs())
        try {
            val frames = com.musicstudiopro.replacement.AlignedWav.frames(inputs.first())
            require(frames > 0)
            val tracks = inputs.mapIndexed { index, source ->
                require(com.musicstudiopro.replacement.AlignedWav.valid(source,44100,frames))
                val pcm = File(dir, "$index.pcm")
                java.io.RandomAccessFile(source, "r").use { input ->
                    val header = ByteArray(44)
                    input.readFully(header)
                    val h = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    require(String(header,0,4,Charsets.US_ASCII) == "RIFF" &&
                        String(header,8,8,Charsets.US_ASCII) == "WAVEfmt " &&
                        h.getInt(16) == 16 && h.getShort(20).toInt() == 1 &&
                        h.getShort(22).toInt() == 2 && h.getInt(24) == 44100 &&
                        h.getShort(34).toInt() == 16 && String(header,36,4,Charsets.US_ASCII) == "data")
                    pcm.outputStream().buffered().use { out ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            if (cancelled()) throw java.util.concurrent.CancellationException()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer,0,n)
                        }
                    }
                }
                com.musicstudiopro.replacement.PcmMixRenderer.Track(pcm)
            }
            return com.musicstudiopro.replacement.FullTrackRenderer(File(cacheDir,"stem-group-mixes"))
                .render(tracks,44100,frames,cancelled){ ProcessingProgress.report("Mix rendering",(it*100000).toLong(),100000) }
        } finally { dir.deleteRecursively() }
    }
    private fun addGroupPreview(files: Map<String, File>) {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val button = Button(this).apply { text = "Play selected stems together" }
        groupPanel = panel
        groupButton = button
        stems.addView(button)
        stems.addView(panel)
        button.setOnClickListener {
            if (operationBusy()) return@setOnClickListener
            val inputs = files.filterKeys { it in selectedPlaybackStems }
            if (inputs.isEmpty()) { status.text = "Tick one or more Group playback checkboxes on the right first."; return@setOnClickListener }
            invalidateGroup()
            releasePlayback()
            val epoch = groupEpoch
            button.isEnabled = false
            status.text = "Preparing synchronized live preview..."
            groupJob = launchTracked("Preparing selected-stem mix") {
                val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val result = withContext(Dispatchers.IO) { runCatching {
                    ReplacementMixEngine(this@MainActivity).prepareLive(inputs,emptyMap(),AlignedWav.frames(inputs.values.first())){job?.isActive==false}
                } }
                if (epoch == groupEpoch) {
                    button.isEnabled = true
                    result.onSuccess { addLiveControls(panel,listOf(it),null,true,true); status.text = "Selected stems synchronized — individual dB faders are live." }
                        .onFailure { status.text = it.message ?: "Group preview failed" }
                }else result.getOrNull()?.close()
            }
        }
    }

    /** Live controls use the same transport and playhead for every selected stem. */
    private fun addLiveControls(parent:LinearLayout,prepared:List<LiveMixSource>?=null,
        prepare:((()->Boolean)->List<LiveMixSource>)?=null,startNow:Boolean=true,originalGroup:Boolean=false,extended:Boolean=true){
        val time=TextView(this).apply{text="00:00 / 00:00"}
        val seek=SeekBar(this).apply{isEnabled=false;max=0}
        val toggle=Button(this).apply{text="Play"}
        val back=Button(this).apply{text="-10 sec";isEnabled=false}
        val forward=Button(this).apply{text="+10 sec";isEnabled=false}
        val controls=StemControls(toggle,seek,time,back,forward)
        parent.addView(time);parent.addView(seek)
        parent.addView(LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL
            for(b in listOf(back,toggle,forward))addView(b,LinearLayout.LayoutParams(0,-2,1f))
        })
        var pending=prepared
        var hasComparison=(prepared?.size?:0)>1
        var variant=0
        var looping=false
        var segment:IntRange?=null
        val ab=Button(this).apply{text="A/B: replacement";visibility=android.view.View.GONE}
        fun begin(sources:List<LiveMixSource>){
            if(isDestroyed){sources.forEach{it.close()};return}
            if(sources.isEmpty())return
            try{
                val epoch=liveEpoch
                val player=LiveMixPlayer(sources,currentFaders()){error->runOnUiThread{
                    if(epoch==liveEpoch&&stemControls===controls){releasePlayback();status.text=error}
                }}
                livePlayer=player;playingStem=true;playbackReady=true;stemControls=controls
                liveOriginalGroup=originalGroup
                hasComparison=sources.size>1;variant=0
                ab.visibility=if(hasComparison)android.view.View.VISIBLE else android.view.View.GONE
                ab.text="A/B: replacement"
                toggle.isEnabled=true;seek.isEnabled=true;back.isEnabled=true;forward.isEnabled=true
                player.setLoop(if(looping)segment?:0..player.duration else null)
                if(!autoStart)player.pause()
                refreshStemControls()
            }catch(e:Exception){sources.forEach{it.close()};releasePlayback();status.text=e.message?:"Live playback unavailable"}
        }
        toggle.setOnClickListener{
            if(stemControls===controls&&livePlayer!=null){
                val p=requireNotNull(livePlayer)
                if(p.isPlaying)p.pause()else p.start()
                refreshStemControls()
            }else{
                if(pending==null&&prepare==null){status.text="Open the group or mix preview again.";return@setOnClickListener}
                if(parent===stems)invalidateGroup()
                releasePlayback()
                stemControls=controls;playingStem=true;liveOriginalGroup=originalGroup
                toggle.text="Loading...";toggle.isEnabled=false
                val ready=pending;pending=null
                if(ready!=null)begin(ready)
                else {
                    val epoch=liveEpoch
                    livePreparation=lifecycleScope.launch{
                        val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                        val result=withContext(Dispatchers.IO){runCatching{requireNotNull(prepare).invoke{job?.isActive==false}}}
                        if(epoch==liveEpoch&&stemControls===controls)result.onSuccess{begin(it)}.onFailure{
                            releasePlayback();status.text=it.message?:"Cannot prepare live preview"
                        }else result.getOrNull()?.forEach{it.close()}
                    }
                }
            }
        }
        back.setOnClickListener{if(stemControls===controls)livePlayer?.let{it.seekTo(it.currentPosition-10000)}}
        forward.setOnClickListener{if(stemControls===controls)livePlayer?.let{it.seekTo(it.currentPosition+10000)}}
        seek.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
            override fun onStartTrackingTouch(bar:SeekBar){if(stemControls===controls)draggingStem=true}
            override fun onProgressChanged(bar:SeekBar,progress:Int,fromUser:Boolean){
                if(fromUser&&stemControls===controls){time.text=clock(progress)+" / "+clock(bar.max);if(!draggingStem)seekStem(progress)}
            }
            override fun onStopTrackingTouch(bar:SeekBar){if(stemControls===controls){draggingStem=false;seekStem(bar.progress)}}
        })
        ab.setOnClickListener{if(stemControls===controls&&hasComparison){
            variant=1-variant;livePlayer?.selectVariant(variant);ab.text=if(variant==0)"A/B: replacement" else "A/B: original"
        }}
        parent.addView(ab)
        val loop=Button(this).apply{text="Loop: off"}
        loop.setOnClickListener{
            looping=!looping
            if(stemControls===controls)livePlayer?.let{it.setLoop(if(looping)segment?:0..it.duration else null)}
            loop.text=if(looping)"Loop: on" else "Loop: off"
        };if(extended)parent.addView(loop)
        if(extended)parent.addView(Button(this).apply{
            text="Set loop region"
            setOnClickListener{
                val p=livePlayer?.takeIf{stemControls===controls}?:return@setOnClickListener
                val start=EditText(this@MainActivity).apply{hint="Start (seconds)";inputType=8194;setText("0")}
                val end=EditText(this@MainActivity).apply{hint="End (seconds)";inputType=8194;setText((p.duration/1000.0).toString())}
                val fields=LinearLayout(this@MainActivity).apply{orientation=LinearLayout.VERTICAL;addView(start);addView(end)}
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity).setTitle("Loop region").setView(fields)
                    .setNegativeButton("Cancel",null).setNeutralButton("Whole track"){_,_->segment=null;p.setLoop(if(looping)0..p.duration else null)}
                    .setPositiveButton("Apply"){_,_->
                        val a=start.text.toString().toDoubleOrNull();val b=end.text.toString().toDoubleOrNull()
                        if(a==null||b==null||!a.isFinite()||!b.isFinite()||a<0||b*1000>p.duration||b-a<.5)
                            status.text="Choose a valid loop of at least 0.5 seconds."
                        else if(stemControls===controls&&livePlayer===p){
                            val range=(a*1000).toInt()..(b*1000).toInt();segment=range;looping=true
                            p.setLoop(range);p.seekTo(range.first);loop.text="Loop: on (region)"
                        }
                    }.show()
            }
        })
        if(extended)parent.addView(Button(this).apply{text="Restart full replacement / mix preview";setOnClickListener{
            if(stemControls===controls)livePlayer?.let{it.seekTo(0);it.start()}
            else toggle.performClick()
        }})
        if(startNow)toggle.performClick()
    }

    private fun addLiveTrack(id:String,file:File,original:File?,parent:LinearLayout,startNow:Boolean=true){
        addLiveControls(parent,prepare={cancelled->
            val frames=AlignedWav.frames(file)
            val trim=if(original==null||id=="drums_residual")1f else
                com.musicstudiopro.replacement.ReplacementLevelMatch.trimWav(original,file,frames,cancelled)
            val wet=FaderMixPlan.prepare(listOf(FaderMixPlan.Input(id,file,44,trim)),frames,cancelled)
            val dry=original?.let{FaderMixPlan.prepare(listOf(FaderMixPlan.Input(id,it)),frames,cancelled)}
            if(dry==null)listOf(LiveMixSource(wet))
            else listOf(LiveMixSource(wet.commonScale(dry)),LiveMixSource(dry.commonScale(wet)))
        },startNow=startNow,extended=startNow)
    }

    private fun addStemPreview(file: File, parent: LinearLayout = stems, startNow: Boolean = false,
        previewControls: Boolean = false, comparison: File? = null) {
        var currentFile = file
        var startPosition = 0
        var looping = false
        var segment: IntRange? = null
        val toggle = Button(this).apply { text = "Play" }
        val seek = SeekBar(this).apply { isEnabled = false; max = 0 }
        val time = TextView(this).apply { text = "00:00 / 00:00" }
        val back = Button(this).apply { text = "-10 sec"; isEnabled = false }
        val forward = Button(this).apply { text = "+10 sec"; isEnabled = false }
        val controls = StemControls(toggle, seek, time, back, forward)
        parent.addView(time)
        parent.addView(seek)
        parent.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for (button in listOf(back, toggle, forward))
                addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        })
        toggle.setOnClickListener {
            if (activeStem == currentFile && stemControls === controls && player != null) {
                if (playbackReady) runCatching {
                    val p = player ?: return@runCatching
                    if (p.isPlaying) p.pause() else {
                        if (p.currentPosition >= p.duration) p.seekTo(0)
                        p.start()
                    }
                    refreshStemControls()
                }.onFailure { releasePlayback(); status.text = it.message ?: "Playback failed" }
            } else {
                if (parent === stems) invalidateGroup()
                releasePlayback()
                playingStem = true
                activeStem = currentFile
                stemControls = controls
                toggle.text = "Loading..."
                toggle.isEnabled = false
                runCatching {
                    val next = MediaPlayer()
                    player = next
                    next.setDataSource(currentFile.absolutePath)
                    next.setOnPreparedListener {
                        if (player === it) {
                            playbackReady = true
                            toggle.isEnabled = true
                            seek.isEnabled = true
                            back.isEnabled = true
                            forward.isEnabled = true
                            it.isLooping = looping && segment == null
                            loopBoundsMs = if (looping) segment else null
                            val position = startPosition.coerceIn(0,(it.duration-1).coerceAtLeast(0))
                            startPosition = 0
                            if (position > 0) {
                                it.setOnSeekCompleteListener { p -> if (player === p && autoStart) p.start() }
                                it.seekTo(position)
                            } else if (autoStart) it.start()
                            refreshStemControls()
                        }
                    }
                    next.setOnCompletionListener { if (player === it) {
                        val bounds = segment
                        if (looping && bounds != null && autoStart) {
                            it.setOnSeekCompleteListener { p -> if (player === p && autoStart && looping) p.start() }
                            it.seekTo(bounds.first.toLong(),MediaPlayer.SEEK_CLOSEST)
                        } else refreshStemControls()
                    } }
                    next.setOnErrorListener { p, _, _ ->
                        if (player === p) { releasePlayback(); status.text = "Stem preview failed" }
                        true
                    }
                    next.prepareAsync()
                }.onFailure { releasePlayback(); status.text = it.message ?: "Stem preview failed" }
            }
        }
        back.setOnClickListener { if (activeStem == currentFile && stemControls === controls && playbackReady) player?.let { seekStem(it.currentPosition - 10000) } }
        forward.setOnClickListener { if (activeStem == currentFile && stemControls === controls && playbackReady) player?.let { seekStem(it.currentPosition + 10000) } }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { if (activeStem == currentFile && stemControls === controls) draggingStem = true }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && activeStem == currentFile && stemControls === controls) {
                    time.text = clock(progress) + " / " + clock(bar.max)
                    if (!draggingStem) seekStem(progress)
                }
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (activeStem == currentFile && stemControls === controls) { draggingStem = false; seekStem(bar.progress) }
            }
        })
        if (comparison != null || previewControls) {
            val ab = if (comparison != null) Button(this).apply {
                text = "A/B: original"
                setOnClickListener {
                    startPosition = if (stemControls === controls && playbackReady) player?.currentPosition ?: 0 else 0
                    currentFile = if (currentFile == file) requireNotNull(comparison) else file
                    text = if (currentFile == file) "A/B: original" else "A/B: replacement"
                    releasePlayback()
                    toggle.performClick()
                }
            } else null
            ab?.let { parent.addView(it) }
            val loop = Button(this).apply {
                text = "Loop: off"
                setOnClickListener {
                    looping = !looping
                    if (stemControls === controls && playbackReady) {
                        player?.isLooping = looping && segment == null
                        loopBoundsMs = if (looping) segment else null
                    }
                    text = if (looping) (if(segment == null) "Loop: on (whole track)" else "Loop: on (region)") else "Loop: off"
                }
            }
            parent.addView(loop)
            parent.addView(Button(this).apply {
                text = "Set loop region"
                setOnClickListener {
                    if (stemControls !== controls || !playbackReady) {
                        status.text = "Play the preview before setting a loop region."
                        return@setOnClickListener
                    }
                    val duration = player?.duration ?: return@setOnClickListener
                    val start = EditText(this@MainActivity).apply { hint = "Start (seconds)"; inputType = 8194; setText("0") }
                    val end = EditText(this@MainActivity).apply { hint = "End (seconds)"; inputType = 8194; setText((duration/1000.0).toString()) }
                    val fields = LinearLayout(this@MainActivity).apply { orientation=LinearLayout.VERTICAL; addView(start);addView(end) }
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity).setTitle("Loop region").setView(fields)
                        .setNegativeButton("Cancel",null).setNeutralButton("Whole track") { _,_ ->
                            segment=null
                            if (stemControls === controls && playbackReady) { loopBoundsMs=null;player?.isLooping=looping }
                            loop.text=if(looping) "Loop: on (whole track)" else "Loop: off"
                        }.setPositiveButton("Apply") { _,_ ->
                            val a=start.text.toString().toDoubleOrNull()
                            val b=end.text.toString().toDoubleOrNull()
                            if (a==null || b==null || !a.isFinite() || !b.isFinite() || a<0 || b*1000>duration || b-a<0.5) {
                                status.text="Choose a valid loop at least 0.5 seconds long."
                            } else if(stemControls === controls && playbackReady) {
                                val first=(a*1000).toInt()
                                val last=(b*1000).toInt()
                                segment=first..last
                                looping=true
                                player?.isLooping=false
                                loopBoundsMs=segment
                                seekStem(first)
                                loop.text="Loop: on (region)"
                            }
                        }.show()
                }
            })
            parent.addView(Button(this).apply {
                text = "Restart full replacement / mix preview"
                setOnClickListener {
                    currentFile = file
                    startPosition = 0
                    looping = false
                    segment = null
                    ab?.text = "A/B: original"
                    loop.text = "Loop: off"
                    releasePlayback()
                    toggle.performClick()
                }
            })
        }
        if (startNow) toggle.performClick()
    }
    private var selected: Uri? = null
    private lateinit var status: TextView
    private lateinit var processTime: TextView
    private fun launchTracked(label:String, extra:((String)->Unit)?=null, block:suspend kotlinx.coroutines.CoroutineScope.()->Unit):kotlinx.coroutines.Job =
        ProcessingProgress.launch(this,lifecycleScope,label,{ text ->
            if(::processTime.isInitialized) processTime.text=text
            extra?.invoke(text)
        },block)
    private lateinit var play: Button
    private lateinit var inspect: Button
    private lateinit var identify: Button
    private lateinit var separate: Button
    private lateinit var continueOther: Button
    private lateinit var continueDrums: Button
    private lateinit var resetOther: Button
    private lateinit var resetDrums: Button
    private lateinit var stems: LinearLayout
    private var separating = false
    private var identificationJob: kotlinx.coroutines.Job? = null
    private var auditionJob: kotlinx.coroutines.Job? = null
    private var auditionCancel: java.util.concurrent.atomic.AtomicBoolean? = null
    private var auditionLoading: Button? = null
    private var auditionButton: Button? = null
    private var auditionScratch: File? = null
    private fun cancelInstrumentPreparation() {
        auditionCancel?.set(true)
        auditionLoading?.apply { text = "Play"; isEnabled = true }
        auditionLoading = null
    }
    private var detectionEpoch = 0L
    private var separationCancelled: java.util.concurrent.atomic.AtomicBoolean? = null
    private val selectedStems = linkedSetOf<String>()
    private val completedMidi = linkedMapOf<String,File>()
    private val midiChecks = mutableMapOf<String,CheckBox>()
    private var sessionId: String? = null
    private var projectId: String? = null
    private var projectName = ""
    private var lastProjectPreset: com.musicstudiopro.replacement.ReplacementSession.Instrument? = null
    private var projectBestHistory: Map<String,com.musicstudiopro.replacement.BestInstrumentHistory> = emptyMap()
    private var savedPending: String? = null
    private var originalDocumentUri: String? = null
    private var detectedHits = emptyList<InstrumentDetector.Hit>()
    private var inspectionReport = ""
    private val selectedPlaybackStems = linkedSetOf<String>()
    private lateinit var instruments: LinearLayout
    private val selectedInstruments = linkedSetOf<String>()
    private var advancedBusy=false
    private var inspectionJob: kotlinx.coroutines.Job? = null
    private fun inferenceBusy() = identificationJob?.isCompleted == false || inspectionJob?.isCompleted == false
    private var startupCleanupRunning = false
    private fun operationBusy() = startupCleanupRunning || separating || advancedBusy || pendingExport != null || inferenceBusy() || groupJob?.isCompleted == false || auditionJob?.isCompleted == false
    private var projectGoogle:com.musicstudiopro.portable.ProjectGoogleSession?=null
    private var requestedProjectAccount:String?=null
    private val projectAccountPrefs by lazy {getSharedPreferences("project-google-account",MODE_PRIVATE)}
    private val projectAccountPicker=registerForActivityResult(ActivityResultContracts.StartActivityForResult()){r->
        val email=r.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
        val type=r.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_TYPE)
        val intended=requestedProjectAccount
        if(r.resultCode!=android.app.Activity.RESULT_OK || email.isNullOrBlank() || type!="com.google" || intended==null || !email.equals(intended,true)){
            advancedBusy=false;requestedProjectAccount=null;status.text="Project account selection cancelled or does not match the intended email.";return@registerForActivityResult
        }
        try{
            val request=com.google.android.gms.auth.api.identity.AuthorizationRequest.builder()
                .setAccount(android.accounts.Account(email,"com.google"))
                .setRequestedScopes(com.musicstudiopro.portable.ProjectGoogleSession.scopes.map{com.google.android.gms.common.api.Scope(it)}).build()
            com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).authorize(request)
                .addOnSuccessListener(this){result->
                    try{
                        if(result.hasResolution()){
                            val pending=result.pendingIntent?:error("Missing authorization resolution")
                            projectGoogleAuthorization.launch(androidx.activity.result.IntentSenderRequest.Builder(pending.intentSender).build())
                        }else acceptProjectGoogle(result)
                    }catch(e:Exception){advancedBusy=false;requestedProjectAccount=null;status.text="Project authorization could not start."}
                }.addOnFailureListener(this){advancedBusy=false;requestedProjectAccount=null;status.text="Google project authorization failed. Check OAuth configuration."}
        }catch(e:Exception){advancedBusy=false;requestedProjectAccount=null;status.text="Google Play services authorization unavailable."}
    }
    private val projectGoogleAuthorization=registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()){r->
        if(r.resultCode!=android.app.Activity.RESULT_OK){advancedBusy=false;requestedProjectAccount=null;status.text="Project Google authorization cancelled.";return@registerForActivityResult}
        try{
            acceptProjectGoogle(com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(r.data))
        }catch(e:Exception){advancedBusy=false;requestedProjectAccount=null;status.text="Project Google authorization failed."}
    }
    private fun acceptProjectGoogle(result:com.google.android.gms.auth.api.identity.AuthorizationResult){
        val expected=requestedProjectAccount
        val token=result.accessToken
        requestedProjectAccount=null
        if(expected==null || token.isNullOrBlank()){advancedBusy=false;status.text="No project authorization granted.";return}
        advancedBusy=true
        launchTracked("Verify project Google account"){
            try{
                val session=withContext(Dispatchers.IO){com.musicstudiopro.portable.ProjectGoogleSession.authorize(token,result.grantedScopes,expected)}
                projectGoogle=session
                projectAccountPrefs.edit().putString("preferred_email",session.email).apply()
                status.text="Project Google account connected: "+session.email+". Project sync is not enabled yet."
            }catch(e:Exception){projectGoogle=null;status.text="Project account verification failed; check selected email and permissions."}
            finally{advancedBusy=false}
        }
    }
    private fun cloudBackupProject(){
        if(operationBusy())return
        val session=projectGoogle?.takeIf{it.active()}?:run{status.text="Connect the project Google account first.";return}
        val entries=ProjectStore(this).list()
        if(entries.isEmpty()){status.text="Save a project before backing it up.";return}
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Choose saved project to back up")
            .setItems(entries.map{it.label()}.toTypedArray()){_,index->
                val entry=entries[index]
                androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Back up to private Drive?")
                    .setMessage(entry.name+"\nAccount: "+session.email+"\nThe last saved project, audio, stems, MIDI and referenced SoundFont assets will be uploaded. This project becomes bound to this Google account. No existing cloud revision is overwritten. Android-specific rendered replacement and full-session data stays in the local saved project.")
                    .setNegativeButton("Cancel",null).setPositiveButton("Back up"){_,_->runCloudBackup(entry.id,session)}.show()
            }.setNegativeButton("Cancel",null).show()
    }
    private fun runCloudBackup(id:String,session:com.musicstudiopro.portable.ProjectGoogleSession){
        if(operationBusy() || projectGoogle!==session || !session.active())return
        advancedBusy=true
        launchTracked("Back up project to private Drive"){
            var dir:File?=null
            try{
                val work=java.nio.file.Files.createTempDirectory(cacheDir.toPath(),"cloud-backup-").toFile();dir=work
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val revision=withContext(Dispatchers.IO){
                    val store=ProjectStore(this@MainActivity)
                    val drive=com.musicstudiopro.portable.ProjectDriveStorage(session,cancelled={job?.isActive==false})
                    drive.quota()
                    store.bindCloudOwner(id,session.subject)
                    val snapshot=File(work,"snapshot")
                    val savedToken=store.savedStateToken(id)
                    val manifest=store.stagePortable(id,snapshot){job?.isActive==false}
                    val revision=drive.publish(snapshot)
                    val indexed=runCatching{store.recordCloudBackup(id,session.subject,manifest,savedToken)}.getOrDefault(false)
                    revision to indexed
                }
                status.text="Cloud backup complete. Revision "+revision.first.revisionId.take(8)+"."+
                    if(revision.second) " Exact revision is available locally." else " This revision can be restored as a separate local copy."
            }catch(e:Exception){status.text=if(e is java.util.concurrent.CancellationException)"Backup cancelled. Local project preserved." else (e.message?:"Cloud backup failed")+"; local project preserved."}
            finally{dir?.deleteRecursively();advancedBusy=false}
        }
    }
    private fun cloudRestoreRequirements(row:com.musicstudiopro.portable.ProjectDriveStorage.CatalogEntry):String=buildString{
        appendLine("Restore requirements:")
        appendLine("• Same connected project Google account, with access to this private revision.")
        appendLine("• Each cloud revision is opened separately. An exact verified local revision is reused; other revisions are restored without overwriting.")
        appendLine("• Complete revision and all audio/MIDI assets with exact size and SHA-256.")
        val size=row.downloadBytes?.let{android.text.format.Formatter.formatFileSize(this@MainActivity,it)}
        appendLine("• Free device storage: "+(if(size!=null)"$size download, plus space for the restored local files." else "Enough space for downloaded and restored files."))
        appendLine("• Original audio must be decodable; saved stems, MIDI and model targets must be compatible with Android.")
        if(row.requiredPresets.isEmpty())append("• No SoundFont presets required by this revision.")
        else{
            appendLine("• Exact SoundFont files and presets must be installed (${row.requiredPresets.size} required):")
            row.requiredPresets.take(20).forEach{p->
                appendLine("  – ${p.name} · bank ${p.bank} / program ${p.program} · SHA ${p.sha256.take(12)}…")
            }
            if(row.requiredPresets.size>20)append("  …and ${row.requiredPresets.size-20} more presets, also checked during import.")
        }
    }
    private data class RestoreFontPick(val row:com.musicstudiopro.portable.ProjectDriveStorage.CatalogEntry,
        val session:com.musicstudiopro.portable.ProjectGoogleSession,val font:CloudRestoreRequirements.Font)
    private var restoreFontPick:RestoreFontPick?=null
    private val restoreFontPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        val pick=restoreFontPick
        restoreFontPick=null
        if(pick!=null && projectGoogle===pick.session && pick.session.active()){
            if(uri==null)showCloudRequirementScreen(pick.row,pick.session)
            else installPickedRestoreFont(pick,uri)
        }
    }
    private fun showCloudRequirementScreen(row:com.musicstudiopro.portable.ProjectDriveStorage.CatalogEntry,
        session:com.musicstudiopro.portable.ProjectGoogleSession,notice:String?=null){
        if(operationBusy())return
        if(projectGoogle!==session || !session.active()){status.text="Reconnect the project Google account first.";showProjectGoogle();return}
        advancedBusy=true
        launchTracked("Check restore requirements"){
            val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            try{
                val report=withContext(Dispatchers.IO){CloudRestoreRequirements.inspect(this@MainActivity,row,session.subject){job?.isActive==false}}
                if(projectGoogle===session && session.active())renderCloudRequirements(row,session,report,notice)
            }catch(e:Exception){status.text=e.message?:"Unable to check restore requirements"}
            finally{advancedBusy=false}
        }
    }
    private fun renderCloudRequirements(row:com.musicstudiopro.portable.ProjectDriveStorage.CatalogEntry,
        session:com.musicstudiopro.portable.ProjectGoogleSession,report:CloudRestoreRequirements.Report,notice:String?){
        val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;val pad=(16*resources.displayMetrics.density).toInt();setPadding(pad,pad,pad,pad)}
        val scroll=ScrollView(this).apply{addView(body)}
        fun line(value:String){body.addView(TextView(this).apply{text=value;setPadding(0,7,0,7)})}
        fun format(bytes:Long)=android.text.format.Formatter.formatFileSize(this,bytes)
        fun button(label:String,action:()->Unit):Button=Button(this).apply{text=label;setOnClickListener{action()};body.addView(this)}
        // A checked status describes a VERIFIED fact; a tickable item only selects a download.
        fun verified(value:String){body.addView(CheckBox(this).apply{text=value;isChecked=true;isEnabled=false})}
        line("Account: "+session.email+"\nRevision: "+row.revisionId+"\n"+
            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(row.modifiedMs))+
            "\nOpening a revision closes unsaved changes in the current project.")
        if(!notice.isNullOrBlank())line(notice)
        verified("Google account and private revision manifest verified")
        if(report.exactLocalId!=null)verified("Exact revision is already local. No download needed.")
        else verified("Restore will create a separate local revision. Existing projects and other revisions are preserved.")
        val storage="Device storage: "+format(report.freeBytes)+" free; "+(report.downloadBytes?.let{format(it)+" download required"}?:"unsupported revision size")
        if(report.exactLocalId!=null)line("No project download required to open this exact local revision.")
        else if(report.spaceReady)verified(storage)else {
            line("✗ "+storage+" — free space and refresh.")
            button("Open device storage settings"){runCatching{startActivity(android.content.Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS))}.onFailure{status.text="Open device Settings → Storage and free space."}}
        }
        if(report.exactLocalId==null)line("– Audio, stems and MIDI: downloaded and checked during Restore. Additional local-copy space and Android layout compatibility are checked during import.")
        line("SoundFont requirements — "+report.fonts.count{it.ready}+"/"+report.fonts.size+" verified")
        if(report.fonts.isEmpty())verified("No SF2 required")
        val chosen=linkedSetOf<String>()
        lateinit var dialog:androidx.appcompat.app.AlertDialog
        val download=Button(this).apply{text="Download selected SoundFonts (0)";isEnabled=false}
        for(font in report.fonts){
            val detail=font.name+"\n"+font.presets.joinToString{"Bank ${it.first} / Program ${it.second}"}+"\nSHA-256 "+font.sha
            when{
                font.ready->verified(detail+"\n"+font.detail)
                font.downloadable-> {
                    body.addView(CheckBox(this).apply{
                        text="Select download — "+detail+"\n"+format(font.cloudBytes!!)+" · "+font.detail
                        setOnCheckedChangeListener{_,checked->
                            if(checked)chosen.add(font.sha)else chosen.remove(font.sha)
                            download.text="Download selected SoundFonts ("+chosen.size+")"
                            download.isEnabled=chosen.isNotEmpty()
                        }
                    })
                    button("Choose exact SF2 instead"){dialog.dismiss();chooseRestoreFont(row,session,font)}
                }
                else-> {
                    line("✗ "+detail+"\n"+font.detail)
                    if(!font.blocked)button("Choose exact SF2 from device / Drive"){dialog.dismiss();chooseRestoreFont(row,session,font)}
                }
            }
        }
        if(report.fonts.any{it.downloadable}){
            body.addView(download)
            download.setOnClickListener{
                if(chosen.isNotEmpty()){dialog.dismiss();downloadRestoreFonts(row,session,report.fonts.filter{it.downloadable && it.sha in chosen})}
            }
        }
        line("Only verified requirements allow a new Restore. A checkbox selection does not mark an SF2 as installed.")
        dialog=androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Restore Requirements — "+row.name)
            .setView(scroll).setNegativeButton("Close",null)
            .setNeutralButton("Refresh"){_,_->showCloudRequirementScreen(row,session)}
            .setPositiveButton(if(report.exactLocalId!=null)"Open revision" else "Restore & open"){_,_->
                if(report.exactLocalId!=null)openSavedProject(report.exactLocalId,row,session)
                else runCloudRestore(row,session)
            }.create()
        dialog.show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled=report.exactLocalId!=null || report.canRestore
    }
    private fun chooseRestoreFont(row:com.musicstudiopro.portable.ProjectDriveStorage.CatalogEntry,
        session:com.musicstudiopro.portable.ProjectGoogleSession,font:CloudRestoreRequirements.Font){
        if(operationBusy() || projectGoogle!==session || !session.active())return
        restoreFontPick=RestoreFontPick(row,session,font)
        try{restoreFontPicker.launch(arrayOf("*/*"))}
        catch(e:Exception){restoreFontPick=null;showCloudRequirementScreen(row,session,"File picker unavailable. "+(e.message?:"Try again."))}
    }
    private fun installPickedRestoreFont(pick:RestoreFontPick,uri:Uri){
        if(operationBusy() || projectGoogle!==pick.session || !pick.session.active())return
        advancedBusy=true
        launchTracked("Verify and install exact SoundFont"){
            val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            var notice:String?=null
            try{
                withContext(Dispatchers.IO){
                    val displayName=contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use{c->if(c.moveToFirst())c.getString(0) else null}
                    require(displayName==null || !com.musicstudiopro.soundpacks.SoundFontPresets.isReservedName(displayName)){"Selected SF2 is excluded from standard replacement"}
                    val input=contentResolver.openInputStream(uri)?:error("Cannot open selected SF2")
                    input.use{com.musicstudiopro.soundpacks.SoundPackManager(this@MainActivity).installRestoreSoundFont(it,pick.font.sha,pick.font.cloudBytes,pick.font.presets){job?.isActive==false}}
                }
                notice="Selected SoundFont installed with exact SHA-256 and required presets verified."
            }catch(e:Exception){notice="SoundFont not installed: "+(e.message?:"Unable to verify exact SF2")}
            finally{advancedBusy=false}
            if(job?.isActive!=false)showCloudRequirementScreen(pick.row,pick.session,notice)
        }
    }
    private fun downloadRestoreFonts(row:com.musicstudiopro.portable.ProjectDriveStorage.CatalogEntry,
        session:com.musicstudiopro.portable.ProjectGoogleSession,fonts:List<CloudRestoreRequirements.Font>){
        if(operationBusy() || projectGoogle!==session || !session.active() || fonts.isEmpty())return
        advancedBusy=true
        launchTracked("Download selected restore SoundFonts"){
            val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            var installed=0
            var notice:String?=null
            try{
                withContext(Dispatchers.IO){
                    val work=java.nio.file.Files.createTempDirectory(cacheDir.canonicalFile.toPath(),"restore-fonts-").toFile()
                    try{
                        val drive=com.musicstudiopro.portable.ProjectDriveStorage(session,cancelled={job?.isActive==false})
                        val manager=com.musicstudiopro.soundpacks.SoundPackManager(this@MainActivity)
                        for(font in fonts){
                            require(font.downloadable)
                            ProcessingProgress.report("Download SoundFont "+(installed+1)+"/"+fonts.size)
                            val file=drive.fetchRequiredSoundFont(row.projectId,row.revisionId,font.sha,File(work,font.sha+".sf2"))
                            try{file.inputStream().use{manager.installRestoreSoundFont(it,font.sha,font.cloudBytes,font.presets){job?.isActive==false}};installed++}
                            finally{file.delete()}
                        }
                    }finally{work.deleteRecursively()}
                }
                notice="Installed and verified $installed selected SoundFont(s)."
            }catch(e:Exception){notice="$installed installed; download stopped: "+(e.message?:"Unknown download error")+". Select exact SF2 from device / Drive or retry."}
            finally{advancedBusy=false}
            if(job?.isActive!=false && projectGoogle===session)showCloudRequirementScreen(row,session,notice)
        }
    }

    private fun showCloudRestore(){
        if(operationBusy())return
        val session=projectGoogle?.takeIf{it.active()}?:run{status.text="Connect the project Google account first.";showProjectGoogle();return}
        advancedBusy=true
        launchTracked("List private Drive backups"){
            try{
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val (rows,existing)=withContext(Dispatchers.IO){
                    val rows=com.musicstudiopro.portable.ProjectDriveStorage(session,cancelled={job?.isActive==false}).catalog()
                    rows to ProjectStore(this@MainActivity).exactLocalRevisions(session.subject,rows)
                }
                if(projectGoogle!==session || !session.active())return@launchTracked
                if(rows.isEmpty()){status.text="No project backups in this Google account.";return@launchTracked}
                val labels=rows.map{row->
                    row.name+" · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(row.modifiedMs))+" · "+row.revisionId+(if((row.projectId to row.revisionId) in existing)" (exact revision local)" else " (cloud revision)")
                }.toTypedArray()
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity).setTitle("Restore a cloud revision").setItems(labels){_,index->
                    val row=rows[index]
                    showCloudRequirementScreen(row,session)
                }.setNegativeButton("Close",null).show()
            }catch(e:Exception){status.text=e.message?:"Unable to list cloud backups"}
            finally{advancedBusy=false}
        }
    }
    private fun runCloudRestore(row:com.musicstudiopro.portable.ProjectDriveStorage.CatalogEntry,session:com.musicstudiopro.portable.ProjectGoogleSession){
        if(operationBusy() || projectGoogle!==session || !session.active() || !canSwitchSavedProject())return
        advancedBusy=true
        launchTracked("Restore project from private Drive"){
            var dir:File?=null
            var stage="prepare restore"
            var restoredId:String?=null
            var localSlotVerified=false
            var downloadVerified=false
            try{
                val work=java.nio.file.Files.createTempDirectory(cacheDir.canonicalFile.toPath(),"cloud-restore-").toFile();dir=work
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val loaded=withContext(Dispatchers.IO){
                    val store=ProjectStore(this@MainActivity)
                    store.exactLocalRevision(session.subject,row)?.let{return@withContext store.load(it)}
                    localSlotVerified=true
                    val snapshot=File(work,"snapshot")
                    stage="download and verify"
                    com.musicstudiopro.portable.ProjectDriveStorage(session,cancelled={job?.isActive==false}).fetch(row.projectId,row.revisionId,snapshot)
                    downloadVerified=true
                    stage="import local project"
                    store.importCloudRevision(snapshot,row,session.subject){job?.isActive==false}
                }
                restoredId=loaded.id
                status.text="Revision "+row.revisionId.take(8)+" is ready locally: "+loaded.state.getString("name")
            }catch(e:Exception){
                if(e is java.util.concurrent.CancellationException)status.text="Restore cancelled." else {
                    val detail=e.message?.takeIf{it.isNotBlank() && it!="Failed requirement."} ?: "Project validation failed"
                    status.text="Restore failed ($stage): $detail. Existing projects preserved."
                    val report=buildString{
                        appendLine("Failed requirement: $detail")
                        appendLine("Failed stage: $stage")
                        appendLine()
                        appendLine("Checks in this attempt:")
                        appendLine("✓ Project account session connected.")
                        appendLine(if(localSlotVerified)"✓ Independent local revision destination selected." else "✗ Local project destination not verified.")
                        appendLine(if(downloadVerified)"✓ Private Drive revision, downloadable assets and checksums verified." else if(stage=="download and verify")"✗ Cloud download/verification failed." else "– Cloud download not yet checked.")
                        appendLine(if(stage=="import local project")"✗ Local import failed (audio, storage, compatible layout or exact preset)." else "– Local audio and required presets not yet checked.")
                        appendLine()
                        appendLine(cloudRestoreRequirements(row))
                        append("Existing projects and cloud backups were not overwritten.")
                    }
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity).setTitle("Cloud Restore — requirement failed")
                        .setMessage(report).setNegativeButton("Close",null).setPositiveButton("Requirements / Fix"){_,_->showCloudRequirementScreen(row,session,detail)}.show()
                }
            }
            finally{dir?.deleteRecursively();advancedBusy=false}
            if(projectGoogle===session && session.active())restoredId?.let{openSavedProject(it,row,session)}
        }
    }

    private fun showProjectDriveQuota(){
        if(operationBusy())return
        val session=projectGoogle?.takeIf{it.active()}?:run{status.text="Connect the project Google account first.";return}
        advancedBusy=true
        launchTracked("Check project Drive storage"){
            try{
                val quota=withContext(Dispatchers.IO){com.musicstudiopro.portable.ProjectDriveStorage(session).quota()}
                val formatter=java.text.DecimalFormat("0.00")
                val used=formatter.format(quota.usage/1073741824.0)
                val available=quota.limit?.let{formatter.format((it-quota.usage).coerceAtLeast(0)/1073741824.0)+" GiB available"}?:"Storage limit not reported"
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity).setTitle("Project Google Drive storage").setMessage(session.email+"\n"+used+" GiB used across Google services\n"+available).setPositiveButton("Close",null).show()
            }catch(e:Exception){status.text="Drive storage check failed; verify account authorization and network."}
            finally{advancedBusy=false}
        }
    }
    private fun showProjectGoogle(){
        if(operationBusy())return
        val input=EditText(this).apply{setSingleLine(true);inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS;setText(projectAccountPrefs.getString("preferred_email","").orEmpty());hint="Project Google email"}
        val session=projectGoogle?.takeIf{it.active()}
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Project Google Account")
            .setMessage((session?.let{"Connected: "+it.email} ?: "Not connected")+"\nChoose the same dedicated account on Android and Mac. This login is separate from model downloads. Projects are uploaded only when you choose Cloud Backup.")
            .setView(input).setNegativeButton("Cancel",null)
            .setNeutralButton("Sign out"){_,_->projectGoogle=null;requestedProjectAccount=null;status.text="Project Google account signed out locally."}
            .setPositiveButton("Choose account"){_,_->
                val expected=input.text.toString().trim()
                if(!android.util.Patterns.EMAIL_ADDRESS.matcher(expected).matches()){status.text="Enter the intended project Google email.";return@setPositiveButton}
                projectGoogle=null;requestedProjectAccount=expected;advancedBusy=true
                try{
                    val options=com.google.android.gms.common.AccountPicker.AccountChooserOptions.Builder()
                        .setAllowableAccountsTypes(listOf("com.google")).setAlwaysShowAccountPicker(true).build()
                    projectAccountPicker.launch(com.google.android.gms.common.AccountPicker.newChooseAccountIntent(options))
                }catch(e:Exception){advancedBusy=false;requestedProjectAccount=null;status.text="Google account picker unavailable."}
            }.show()
    }

    private var driveToken:String?=null
    private val driveAuthorization=registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()){ result ->
        advancedBusy=false
        if(result.resultCode!=android.app.Activity.RESULT_OK){status.text="Google Drive authorization cancelled";return@registerForActivityResult}
        try{
            val authorization=com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this)
                .getAuthorizationResultFromIntent(result.data)
            acceptDriveAuthorization(authorization)
        }catch(e:Exception){status.text="Google Drive authorization failed: "+(e.message ?: "Unknown error")}
    }
    private fun acceptDriveAuthorization(result:com.google.android.gms.auth.api.identity.AuthorizationResult){
        driveToken=result.accessToken
        status.text=if(driveToken.isNullOrBlank()) "Google Drive did not grant access" else "Google Drive authorized for this session. Audio remains offline."
    }
    private fun authorizeDrive(){
        if(operationBusy())return
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Connect private Google Drive")
            .setMessage("Optional access for downloading AI models only. Google may ask you to select your account and approve access to files used by this app. No audio is uploaded. You can use all installed models without signing in.")
            .setNegativeButton("Cancel",null).setPositiveButton("Authorize"){_,_->
                advancedBusy=true
                val request=com.google.android.gms.auth.api.identity.AuthorizationRequest.builder()
                    .setRequestedScopes(listOf(com.google.android.gms.common.api.Scope("https://www.googleapis.com/auth/drive.file")))
                    .build()
                com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).authorize(request)
                    .addOnSuccessListener(this){result->
                        try{
                            if(result.hasResolution()){
                                val pending=result.pendingIntent ?: error("Missing authorization resolution")
                                driveAuthorization.launch(androidx.activity.result.IntentSenderRequest.Builder(pending.intentSender).build())
                            }else{advancedBusy=false;acceptDriveAuthorization(result)}
                        }catch(e:Exception){advancedBusy=false;status.text=e.message ?: "Authorization failed"}
                    }.addOnFailureListener(this){e->advancedBusy=false;status.text="Google authorization failed: "+(e.message ?: "Unknown error")}
            }.show()
    }
    private fun driveQueue()=getSharedPreferences("drive-download-queue",MODE_PRIVATE)
    private fun savedDriveEntries():List<DriveRoformerDownloads.Entry>{
        val pending=driveQueue().getString("pending","").orEmpty().split(",").filter{it.isNotBlank()}
        val entries=assets.open("private-model-catalog.json").bufferedReader().use{DriveRoformerDownloads.parseCatalog(it.readText())}.associateBy{it.sha}
        return pending.mapNotNull{entries[it]}
    }
    private fun resumeDriveQueue(){
        if(operationBusy())return
        val entries=runCatching{savedDriveEntries()}.getOrElse{status.text="Private catalog unavailable";return}
        if(entries.isEmpty()){showDriveModels();return}
        val token=driveToken
        if(token.isNullOrBlank()){authorizeDrive();return}
        downloadDriveModels(entries,token)
    }
    private fun showDriveModels(){
        if(operationBusy())return
        val token=driveToken
        if(token.isNullOrBlank()){authorizeDrive();return}
        val entries=runCatching{
            assets.open("private-model-catalog.json").bufferedReader().use{DriveRoformerDownloads.parseCatalog(it.readText())}
        }.getOrElse{status.text="Private catalog unavailable: run catalog sync and rebuild APK";return}
        val installed=RoformerModelStore(this).installed().map{it.sha}.toSet()
        val pending=driveQueue().getString("pending","").orEmpty().split(",").toSet()
        val selected=BooleanArray(entries.size){entries[it].sha in pending && entries[it].sha !in installed}
        val labels=entries.map{InstrumentLabels.label(it.target)+" — "+if(it.sha in installed) "installed" else (it.bytes/1048576).toString()+" MiB"}.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Private Drive models (53)")
            .setMultiChoiceItems(labels,selected){_,i,checked->selected[i]=checked}
            .setPositiveButton("Download selected"){_,_->downloadDriveModels(entries.filterIndexed{i,_->selected[i]},token)}
            .setNeutralButton("Download all missing"){_,_->downloadDriveModels(entries.filter{it.sha !in installed},token)}
            .setNegativeButton("Close",null).show()
    }
    private fun downloadDriveModels(entries:List<DriveRoformerDownloads.Entry>,token:String){
        if(operationBusy() || entries.isEmpty())return
        val queue=entries.distinctBy{it.sha}
        check(driveQueue().edit().putString("pending",queue.joinToString(","){it.sha}).commit())
        advancedBusy=true
        val pause=java.util.concurrent.atomic.AtomicBoolean(false)
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(32,24,32,24)}
        val message=TextView(this).apply{text="Preparing download..."}
        val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{max=100}
        layout.addView(message);layout.addView(bar)
        val dialog=androidx.appcompat.app.AlertDialog.Builder(this).setTitle("BS-RoFormer downloads")
            .setView(layout).setCancelable(false).setNegativeButton("Pause",null).create()
        dialog.show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener{
            pause.set(true);message.text="Pausing...";it.isEnabled=false
        }
        launchTracked("Download specialist models", { message.text=it }) {
            var completed=0
            try{
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val result=withContext(Dispatchers.IO){runCatching{
                    for((index,entry) in queue.withIndex()){
                        if(pause.get() || job?.isActive==false)throw ModelDownloadCatalog.Paused()
                        var last=-1
                        DriveRoformerDownloads.install(this@MainActivity,entry,token,{pause.get() || job?.isActive==false}){done,total->
                            ProcessingProgress.report("Download "+(index+1)+"/"+queue.size+" — "+entry.target,done,total)
                            val percent=(done*100/total).toInt()
                            if(percent!=last){last=percent;runOnUiThread{
                                if(dialog.isShowing && !pause.get()){
                                    bar.progress=percent
                                    message.text=(index+1).toString()+"/"+entries.size+" — "+InstrumentLabels.label(entry.target)+" — "+percent+"% ("+(done/1048576)+"/"+(total/1048576)+" MiB)"+if(percent==100) " — verifying / installing" else ""
                                }
                            }}
                        }
                        completed++
                        check(driveQueue().edit().putString("pending",queue.drop(completed).joinToString(","){it.sha}).commit())
                    }
                }}
                status.text=result.fold({"Installed / verified "+completed+" models."},{ "Completed "+completed+"/"+entries.size+": "+(it.message ?: "Download interrupted")})
                if(result.isFailure && !isFinishing){
                    dialog.dismiss()
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity).setTitle("Downloads incomplete")
                        .setMessage(status.text.toString()+"\nResume on the same storage volume. Reauthorize if access expired.")
                        .setPositiveButton("Resume"){_,_->resumeDriveQueue()}
                        .setNeutralButton("Authorize"){_,_->authorizeDrive()}
                        .setNegativeButton("Later",null).show()
                }
            }finally{advancedBusy=false;dialog.dismiss()}
        }
    }
    private fun showDriveConnection(){
        if(operationBusy())return
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Private Google Drive")
            .setMessage(if(driveToken.isNullOrBlank()) "Not authorized. Connect only when downloading optional models." else "Session authorization available. Access may expire; authorize again if needed.")
            .setPositiveButton("Browse / download models"){_,_->showDriveModels()}
            .setNeutralButton("Authorize / refresh"){_,_->authorizeDrive()}
            .setNegativeButton(if(driveQueue().getString("pending","").isNullOrBlank()) "Close" else "Resume saved queue"){_,_->if(!driveQueue().getString("pending","").isNullOrBlank())resumeDriveQueue()}.show()
    }
    private var pendingRoformer:Uri?=null
    private var pendingManifest:Uri?=null
    private var useDrum=false
    private val chosenRoformer=linkedSetOf<String>()
    private val roformerPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()){ uri ->
        pendingRoformer=uri
        if(uri!=null) manifestPicker.launch(arrayOf("*/*"))
    }
    private val manifestPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()){ uri ->
        pendingManifest=uri
        val model=pendingRoformer
        if(uri!=null && model!=null){
            val digest=EditText(this).apply{hint="Trusted catalog SHA-256";setSingleLine(true)}
            androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Verify production model")
                .setMessage("Enter the independently trusted SHA-256, not a digest copied from an untrusted manifest.")
                .setView(digest).setNegativeButton("Cancel",null)
                .setPositiveButton("Install"){_,_->
                    if (operationBusy()) return@setPositiveButton
                    val sha=digest.text.toString().trim().lowercase()
                    advancedBusy=true
                    status.text="Verifying production model..."
                    launchTracked("Verify specialist model") {
                        try{
                            val result=withContext(Dispatchers.IO){runCatching{RoformerModelStore(this@MainActivity).install(model,uri,sha)}}
                            status.text=result.fold({"Installed "+InstrumentLabels.label(it.target)+"; select it in Advanced Model Manager."},{it.message ?: "Installation failed"})
                        }finally{advancedBusy=false;pendingRoformer=null;pendingManifest=null}
                    }
                }.show()
        }
    }
    private val drumPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null && !operationBusy()) launchTracked("Verify DrumSep model") {
            advancedBusy=true
            status.text="Verifying DrumSep model..."
            try {
                val result=withContext(Dispatchers.IO) { runCatching { ModelManager(this@MainActivity).importDrum(uri) } }
                status.text=result.fold({"MDX23C DrumSep installed and verified; five offline drum stems."},{it.message ?: "DrumSep installation failed"})
            } finally { advancedBusy=false }
        }
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (operationBusy()) return@registerForActivityResult
            val recovery = getSharedPreferences("midi-recovery",MODE_PRIVATE)
            val pending = recovery.getString("pending",null)
            if (pending != null && pending != savedPending && !ProjectStore(this).hasSavedPending(pending)) { status.text = "Resume or save the paused MIDI batch before importing another song."; return@registerForActivityResult }
            if (pending != null && !recovery.edit().remove("pending").commit()) { status.text = "Cannot switch project."; return@registerForActivityResult }
            identificationJob?.cancel()
            detectionEpoch++
            invalidateGroup()
            clearReplacement()
            releasePlayback()
            importGeneration++
            estimatedBpm = null
            estimatedKey = null
            roformerCache = null
            runCatching { contentResolver.takePersistableUriPermission(uri,android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            selected = uri
            originalDocumentUri = uri.toString()
            projectId = null; projectName = ""; savedPending = null; completedMidi.clear(); sessionId = null
            lastProjectPreset = null; projectBestHistory=emptyMap()
            detectedHits = emptyList(); inspectionReport = ""
            midiChecks.clear()
            selectedStems.clear()
            selectedPlaybackStems.clear()
            stems.removeAllViews()
            refreshSeparationButtons()
            selectedInstruments.clear()
            instruments.removeAllViews()
            identify.isEnabled = true
            play.isEnabled = true
            inspect.isEnabled = true
            status.text = "Audio selected. Next: Step 2 (Inspect), then Step 3 (Identify)."
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let { state -> state.getString("export.path")?.let { path ->
            runCatching {
                pendingExport = com.musicstudiopro.replacement.ExportSafety.recover(cacheDir,path,
                    state.getLong("export.bytes"),state.getLong("export.modified"))
                exportGeneration = importGeneration
                pendingExportSource = state.getString("export.source")
            }
        } }
        startupCleanupRunning = true
        val protectedExport = pendingExport ?: runCatching { com.musicstudiopro.replacement.ExportRecovery(this).load()?.file }.getOrNull()
        launchTracked("Startup cleanup") {
            try {
                withContext(Dispatchers.IO) {
                    runCatching { com.musicstudiopro.replacement.TemporaryWorkspaces.cleanupAtProcessStartup(cacheDir,protectedExport) }
                    runCatching { LegacySeparatorCleanup.clean(this@MainActivity) }
                        .onSuccess { android.util.Log.i("LegacyCleanup","Removed ${it.removed} obsolete files (${it.bytes} bytes); failed=${it.failed}") }
                        .onFailure { android.util.Log.w("LegacyCleanup","Legacy cleanup will retry on next launch",it) }
                }
            } finally { startupCleanupRunning = false }
        }
        val prefs=getSharedPreferences("advanced-models",MODE_PRIVATE)
        useDrum=prefs.getBoolean("drums",false)
        val storedModels=prefs.getStringSet("models",emptySet()).orEmpty()
        val upgrades=runCatching {
            val catalog=org.json.JSONObject(assets.open("private-model-catalog.json").bufferedReader().use { it.readText() })
            val entries=catalog.getJSONArray("models")
            (0 until entries.length()).map { entries.getJSONObject(it) }.filter { it.has("legacy_onnx_sha256") }
                .associate { it.getString("legacy_onnx_sha256") to it.getString("onnx_sha256") }
        }.getOrDefault(emptyMap())
        chosenRoformer.addAll(storedModels.map { upgrades[it] ?: it })
        if(chosenRoformer!=storedModels) prefs.edit().putStringSet("models",chosenRoformer.toSet()).apply()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 64, 32, 32)
        }
        root.addView(TextView(this).apply { text = "Music Studio Pro"; textSize = 28f })
        root.addView(TextView(this).apply {
            text = "Start here\n1. Import audio — select a song.\n2. Inspect — check BPM and key.\n3. Identify — detect instruments.\n4. Separate — create individual tracks."
            textSize = 16f
            setPadding(0,16,0,16)
        })
        root.addView(Button(this).apply {
            text = "Step-by-step help"
            setOnClickListener { showUsageGuide() }
        })
        root.addView(Button(this).apply {
            text = "1. Import audio"
            setOnClickListener { if (!operationBusy()) picker.launch(arrayOf("audio/*")) }
        })
        status = TextView(this).apply { text = "Select an audio file to begin."; textSize = 16f }
        root.addView(status)
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(this@MainActivity).apply { text = "Save Project"; setOnClickListener { saveProject() } }, LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
            addView(Button(this@MainActivity).apply { text = "Load Project"; setOnClickListener { loadProject() } }, LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
            addView(Button(this@MainActivity).apply { text = "Export Project"; setOnClickListener { exportPortable() } }, LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
            addView(Button(this@MainActivity).apply { text = "Import Project"; setOnClickListener { if(!operationBusy())portableImportPicker.launch(arrayOf("application/octet-stream","*/*")) } }, LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
        })
        root.addView(Button(this).apply {text="Project Google Account";setOnClickListener{showProjectGoogle()}})
        root.addView(Button(this).apply {text="Check Project Drive Storage";setOnClickListener{showProjectDriveQuota()}})
        root.addView(Button(this).apply {text="Cloud Backup — Saved Project";setOnClickListener{cloudBackupProject()}})
        root.addView(Button(this).apply {text="Cloud Restore — Choose Revision";setOnClickListener{showCloudRestore()}})
        root.addView(Button(this).apply {
            text="BS-RoFormer acceleration settings"
            setOnClickListener {
                if(operationBusy()) return@setOnClickListener
                val enabled=SwRuntimePolicy.experimental(this@MainActivity)
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity).setTitle("SW / Other acceleration")
                    .setMessage("SW and the 6 GB Other specialist engine request exactly four CPU threads when memory, temperature and core count permit. Performance-based auto-tuning learns the fastest safe thread count within stable reduced limits from completed CPU jobs; four remains fixed in normal conditions. Thermal or low-memory safety takes priority. Other tuning is separate for each model. All other devices retain the original specialist CPU engine. Experimental NNAPI requires ARM64, enough free RAM, and a successful CPU-reference parity and speed probe. Driver crashes cannot be recovered in-process.")
                    .setSingleChoiceItems(arrayOf("CPU (recommended)","Experimental GPU / NPU via NNAPI"),if(enabled)1 else 0){dialog,index->
                        SwRuntimePolicy.setExperimental(this@MainActivity,index==1)
                        status.text=if(index==1) "Experimental NNAPI requested; CPU fallback remains available." else "CPU processing selected."
                        dialog.dismiss()
                    }.setNegativeButton("Close",null).show()
            }
        })
        processTime=TextView(this).apply { textSize=15f;setPadding(0,12,0,12);text=ProcessingProgress.current?.estimate?.snapshot(android.os.SystemClock.elapsedRealtime()).orEmpty() }
        root.addView(processTime)
        if(android.os.Build.VERSION.SDK_INT>=33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED && !getPreferences(MODE_PRIVATE).getBoolean("notification-asked",false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notification-asked",true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),405)
        }
        play = Button(this).apply {
            text = "Play / pause original"
            isEnabled = false
            setOnClickListener { preview() }
        }
        root.addView(play)
        inspect = Button(this).apply {
            text = "2. Inspect audio (BPM / key)"
            isEnabled = false
            setOnClickListener { inspectAudio() }
        }
        root.addView(inspect)
        identify = Button(this).apply {
            text = "3. Identify instruments offline"
            isEnabled = false
            setOnClickListener { identifyInstruments() }
        }
        root.addView(identify)
        root.addView(Button(this).apply {
            text = "Cancel instrument identification"
            setOnClickListener {
                val running = identificationJob
                if (running != null && !running.isCompleted) {
                    detectionEpoch++
                    running.cancel()
                    identify.isEnabled = false
                    status.text = "Cancelling instrument identification..."
                }
            }
        })
        instruments = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(instruments)
        separate = Button(this).apply {
            text = "4. Separate Stems Offline — BS-RoFormer SW"
            isEnabled = false
            setOnClickListener { separateAudio() }
        }
        root.addView(separate)
        continueOther = Button(this).apply {
            text = "Continue to Other Separation (Optional)"
            isEnabled = false
            setOnClickListener { separateAudio(2) }
        }
        root.addView(continueOther)
        resetOther=Button(this).apply {
            text="Undo / Reset Other Separation"
            visibility=android.view.View.GONE
            setOnClickListener { confirmSeparationReset("other") }
        }
        root.addView(resetOther)
        continueDrums = Button(this).apply {
            text = "Continue to Drums Separation (Optional)"
            isEnabled = false
            setOnClickListener { separateAudio(3) }
        }
        root.addView(continueDrums)
        resetDrums=Button(this).apply {
            text="Undo / Reset Drums Separation"
            visibility=android.view.View.GONE
            setOnClickListener { confirmSeparationReset("drums") }
        }
        root.addView(resetDrums)
        root.addView(Button(this).apply {
            text = "Cancel stem separation"
            setOnClickListener { separationCancelled?.let { it.set(true); status.text = "Cancelling separation… native inference will stop as soon as possible." } }
        })
        root.addView(Button(this).apply {
            text="AI Model Manager"
            setOnClickListener {
                if(operationBusy()) return@setOnClickListener
                val installed=ModelManager(this@MainActivity).drumInstalled.isFile
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Three-stage offline models")
                    .setMessage("BS-RoFormer SW (6) and MDX23C DrumSep (5): bundled in verified release.\nAudited specialists: 53 retained.\nMDX23C cache: "+if(installed) "installed" else "required")
                    .setPositiveButton("Import MDX23C ONNX") { _,_ -> drumPicker.launch(arrayOf("*/*")) }
                    .setNegativeButton("Close",null).show()
            }
        })
        root.addView(Button(this).apply {
            text="Download audited specialist models"
            setOnClickListener { showDriveConnection() }
        })
        root.addView(Button(this).apply {
            text="Select Other specialist models"
            setOnClickListener { showAdvancedModels() }
        })
        stems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(stems)
        root.addView(Button(this).apply {
            text = "Resume saved MIDI conversion"
            setOnClickListener { resumeMidiBatch() }
        })
        root.addView(Button(this).apply {
            text = "Reopen last completed MIDI / replacement session"
            setOnClickListener { reopenCompletedReplacement() }
        })
        root.addView(Button(this).apply {
            text = "Retry saved WAV export"
            setOnClickListener { retrySavedExport() }
        })
        root.addView(Button(this).apply {
            text = "MIDI checkpoint storage"
            setOnClickListener { showMidiCheckpointStorage() }
        })
        root.addView(Button(this).apply {
            text = "Instrument Library"
            setOnClickListener { if (!operationBusy()) startActivity(android.content.Intent(this@MainActivity, com.musicstudiopro.soundpacks.SoundStoreActivity::class.java)) }
        })
        root.addView(TextView(this).apply {
            text = "Development build: identification, separation, MIDI and replacement are experimental; runtime verification is pending."
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }
    private fun stringArray(values: Collection<String>) = org.json.JSONArray(values.toList())
    private fun strings(array: org.json.JSONArray): Set<String> =
        (0 until array.length()).map { array.getString(it) }.toSet()

    private var portableExportID:String?=null
    private val portableImportPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri==null || operationBusy())return@registerForActivityResult
        advancedBusy=true
        launchTracked("Import portable project"){
            val dir=java.nio.file.Files.createTempDirectory(cacheDir.toPath(),"portable-import-").toFile()
            try{
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val loaded=withContext(Dispatchers.IO){
                    val archive=File(dir,"project.msproject")
                    contentResolver.openInputStream(uri)?.use{input->java.io.FileOutputStream(archive).use{out->
                        val b=ByteArray(1024*1024);var total=0L
                        while(true){if(job?.isActive==false)throw java.util.concurrent.CancellationException();val n=input.read(b);if(n<0)break;total+=n;require(total<=64L*1024*1024*1024+4194316L);out.write(b,0,n)}
                    }}?:error("Cannot open project archive")
                    val snapshot=File(dir,"snapshot")
                    com.musicstudiopro.portable.PortableProjectArchive.read(archive,snapshot){job?.isActive==false}
                    ProjectStore(this@MainActivity).importPortable(snapshot){job?.isActive==false}
                }
                status.text="Imported: "+loaded.state.getString("name")+". Use Load Project to continue. Replacement recipes may require rendering again."
            }catch(e:Exception){status.text=e.message?:"Project import failed"}
            finally{dir.deleteRecursively();advancedBusy=false}
        }
    }
    private val portableExportPicker=registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->
        val id=portableExportID;portableExportID=null
        if(uri==null || id==null || operationBusy())return@registerForActivityResult
        advancedBusy=true
        launchTracked("Export portable project"){
            val dir=java.nio.file.Files.createTempDirectory(cacheDir.toPath(),"portable-export-").toFile()
            try{
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                withContext(Dispatchers.IO){
                    val snapshot=File(dir,"snapshot");val archive=File(dir,"project.msproject")
                    ProjectStore(this@MainActivity).stagePortable(id,snapshot){job?.isActive==false}
                    com.musicstudiopro.portable.PortableProjectArchive.write(snapshot,archive){job?.isActive==false}
                    contentResolver.openOutputStream(uri,"w")?.use{out->archive.inputStream().buffered().use{input->
                        val b=ByteArray(1024*1024)
                        while(true){if(job?.isActive==false)throw java.util.concurrent.CancellationException();val n=input.read(b);if(n<0)break;out.write(b,0,n)}
                    }}?:error("Cannot create export document")
                }
                status.text="Portable project exported."
            }catch(e:Exception){status.text="Export incomplete; discard the destination and retry. "+(e.message?:"")}
            finally{dir.deleteRecursively();advancedBusy=false}
        }
    }
    private fun exportPortable(){
        if(operationBusy())return
        val id=projectId?:run{status.text="Save Project first.";return}
        fun launchExport(){
            portableExportID=id
            portableExportPicker.launch("Music-Studio-"+id+".msproject")
        }
        if(runCatching{ProjectStore(this).load(id).state.has("localMixSnapshot")}.getOrDefault(false)){
            androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Export portable project")
                .setMessage("Portable v1 includes the existing cross-platform project data. Android-specific rendered replacements, hit edits and final mix remain in the local saved project.")
                .setNegativeButton("Cancel",null).setPositiveButton("Export"){_,_->launchExport()}.show()
        }else launchExport()
    }

    private fun saveProject() {
        val source = selected ?: run { status.text = "Import audio first."; return }
        if (operationBusy()) { status.text = "Finish or pause the current processing step before saving."; return }
        val name = EditText(this).apply { setSingleLine(true); setText(projectName.ifBlank { "Song project" }); selectAll() }
        val immutableRevision=projectId?.let{ProjectStore(this).isCloudRevision(it)}==true
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Save project").setView(name)
            .apply {
                val notes=buildList{
                    if(immutableRevision)add("Saving edits creates a separate local project version. The exact cloud revision stays unchanged.")
                    if(replacementPanel!=null)add("Save the complete Android session locally, including rendered replacements. Portable/cloud v1 does not include these extra Android session assets.")
                }
                if(notes.isNotEmpty())setMessage(notes.joinToString("\n\n"))
            }
            .setNegativeButton("Cancel",null).setPositiveButton("Save") { _,_ ->
                if (operationBusy() || selected != source) return@setPositiveButton
                val title = name.text.toString()
                val store = ProjectStore(this)
                val output = roformerCache?.output
                val pending = getSharedPreferences("midi-recovery",MODE_PRIVATE).getString("pending",null)
                if (pending != null && runCatching { org.json.JSONObject(pending).optString("source") }.getOrNull() != source.toString()) {
                    status.text = "The paused batch belongs to another source."; return@setPositiveButton
                }
                val snapshot = runCatching {
                    val state = org.json.JSONObject()
                        .put("source",originalDocumentUri ?: source.toString())
                        .put("bpm",estimatedBpm ?: org.json.JSONObject.NULL).put("key",estimatedKey.orEmpty())
                        .put("inspection",inspectionReport).put("pending",pending.orEmpty())
                        .put("hits",org.json.JSONArray().apply {
                            for (hit in detectedHits) put(org.json.JSONObject().put("model",hit.model).put("label",hit.label).put("score",hit.score.toDouble()))
                        })
                        .put("instruments",stringArray(selectedInstruments)).put("midiSelection",stringArray(selectedStems))
                        .put("playbackSelection",stringArray(selectedPlaybackStems))
                        .put("midiGroup",stringArray(replacementPanel?.groupSnapshot().orEmpty()))
                        .put("models",stringArray(chosenRoformer)).put("useDrum",useDrum)
                        .put("midi",store.encode(completedMidi)).put("session",sessionId.orEmpty())
                        .put("choices",org.json.JSONArray().apply {
                            for (track in replacementPanel?.tracksSnapshot().orEmpty()) track.instrument?.let { instrument ->
                                put(org.json.JSONObject().put("id",track.id).put("font",instrument.soundFontId)
                                    .put("bank",instrument.bank).put("program",instrument.program).put("confirmed",track.confirmed))
                            }
                        })
                        .put("lastPreset",com.musicstudiopro.replacement.PresetMemory.encode(lastProjectPreset) ?: org.json.JSONObject.NULL)
                        .put("bestHistory",com.musicstudiopro.replacement.BestInstrumentHistory.encode(projectBestHistory.filterKeys { it in completedMidi }))
                        .put("mixVisible",replacementPanel?.selectionWasVisible() == true)
                        .put("mixVolumes",com.musicstudiopro.portable.MixVolumeState.encode(replacementPanel?.volumeSnapshot().orEmpty()))
                        .put("included",stringArray(replacementPanel?.includedSnapshot() ?: output?.active?.keys.orEmpty()))
                    if (output != null) state.put("output",org.json.JSONObject().put("frames",output.frames)
                        .put("base",store.encode(output.base)).put("other",store.encode(output.other))
                        .put("drums",store.encode(output.drums)).put("active",store.encode(output.active)))
                    state
                }.getOrElse { status.text=it.message ?: "Cannot snapshot project"; return@setPositiveButton }
                val localMix=runCatching{replacementPanel?.localSnapshot()}.getOrElse{status.text=it.message?:"Cannot snapshot replacement session";return@setPositiveButton}
                val existing = projectId
                val generation = importGeneration
                advancedBusy = true
                launchTracked("Save project") {
                    try {
                        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                        val result = withContext(Dispatchers.IO) { runCatching { store.save(existing,title,source,snapshot,localMix) { job?.isActive == false } } }
                        if (generation == importGeneration) result.onSuccess {
                            projectId = it.id; projectName = it.state.getString("name"); savedPending = pending
                            status.text = "Project saved: $projectName"
                        }.onFailure { status.text = it.message ?: "Project save failed" }
                    } finally { advancedBusy = false }
                }
            }.show()
    }

    private data class OpenProject(val saved: ProjectStore.Loaded, val output: RoformerOnlyPipeline.Output?,
        val midi: Map<String,File>, val hits: List<InstrumentDetector.Hit>,
        val choices: Map<String,com.musicstudiopro.replacement.ReplacementSession.Instrument>, val confirmed: Set<String>,
        val pending: String?, val lastPreset: com.musicstudiopro.replacement.ReplacementSession.Instrument?,
        val volumes:Map<String,Int>,
        val localMix:com.musicstudiopro.replacement.LocalMixSnapshot.State?,
        val resolved:Map<com.musicstudiopro.replacement.ReplacementSession.Instrument,com.musicstudiopro.replacement.InstrumentSynthesis.Choice>)

    private fun canSwitchSavedProject():Boolean {
        val currentPending=getSharedPreferences("midi-recovery",MODE_PRIVATE).getString("pending",null)
        if(currentPending!=null && currentPending!=savedPending && !ProjectStore(this).hasSavedPending(currentPending)){
            status.text="Resume or save the paused MIDI batch before switching projects."
            return false
        }
        return true
    }

    private fun loadProject() {
        if(operationBusy() || !canSwitchSavedProject())return
        val projects=ProjectStore(this).list()
        if(projects.isEmpty()){status.text="No saved projects.";return}
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Load saved project (unsaved changes will be closed)")
            .setItems(projects.map{it.label()}.toTypedArray()){_,index->openSavedProject(projects[index].id)}
            .setNegativeButton("Cancel",null).show()
    }

    private fun openSavedProject(id:String,row:com.musicstudiopro.portable.ProjectDriveStorage.CatalogEntry?=null,
        session:com.musicstudiopro.portable.ProjectGoogleSession?=null){
        if(operationBusy() || !canSwitchSavedProject())return
        if(row!=null && (session==null || projectGoogle!==session || !session.active())){
            status.text="Reconnect the project Google account first.";return
        }
        val recovery=getSharedPreferences("midi-recovery",MODE_PRIVATE)
        val store=ProjectStore(this)
        advancedBusy=true
        launchTracked("Load project"){
            val result = try {
                withContext(Dispatchers.IO) { runCatching {
                    if(row!=null)require(store.exactLocalRevision(session!!.subject,row)==id){
                        "Exact local revision is no longer available. Refresh Cloud Restore to download it separately."
                    }
                    val saved = store.load(id)
                    val state = saved.state
                    val output = state.optJSONObject("output")?.let { o ->
                        RoformerOnlyPipeline.Output(o.getLong("frames"),store.decode(o.getJSONArray("base"),"stems"),
                            store.decode(o.getJSONArray("other"),"stems"),store.decode(o.getJSONArray("drums"),"stems"),
                            store.decode(o.getJSONArray("active"),"stems")).also { require(it.valid()) { "Saved stems invalid" } }
                    }
                    val midi = store.decode(state.getJSONArray("midi"),"midi")
                    require(midi.keys.all { it in output?.active.orEmpty() } && midi.values.all { MidiWriter.isComplete(it) })
                    val hits = state.getJSONArray("hits").let { a -> (0 until a.length()).map { i ->
                        val h=a.getJSONObject(i); InstrumentDetector.Hit(h.getString("model"),h.getString("label"),h.getDouble("score").toFloat())
                    } }
                    val choices = linkedMapOf<String,com.musicstudiopro.replacement.ReplacementSession.Instrument>()
                    val confirmed = linkedSetOf<String>()
                    val a = state.getJSONArray("choices")
                    for (i in 0 until a.length()) {
                        val c=a.getJSONObject(i); val id=c.getString("id")
                        require(id in midi)
                        choices[id]=com.musicstudiopro.replacement.ReplacementSession.Instrument(c.getString("font"),c.getInt("bank"),c.getInt("program"))
                        if (c.optBoolean("confirmed")) confirmed.add(id)
                    }
                    require(strings(state.getJSONArray("included")).all { it in output?.active.orEmpty() })
                    val pending = state.optString("pending").takeIf { it.isNotBlank() }?.let { raw ->
                        val batch=org.json.JSONObject(raw)
                        require(output != null)
                        val all=store.decode(batch.getJSONArray("originals"),"stems")
                        require(all == output.active)
                        val selectedFiles=store.decode(batch.getJSONArray("stems"),"stems")
                        require(selectedFiles.all { (id,file) -> all[id] == file })
                        batch.put("source",Uri.fromFile(saved.audio).toString()).toString()
                    }
                    val loadJob=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                    val localMix=output?.let{store.loadLocalMix(saved,it.frames,it.active,it.base["drums"],midi.keys){loadJob?.isActive==false}}
                    val resolved=if(localMix==null)emptyMap() else {
                        val synth=com.musicstudiopro.replacement.InstrumentSynthesis(this@MainActivity)
                        val fonts=runCatching{synth.soundFonts{loadJob?.isActive==false}.associateBy{it.canonicalPath}}.getOrDefault(emptyMap())
                        localMix.tracks.mapNotNull{it.instrument}.distinct().mapNotNull{instrument->
                            val file=runCatching{fonts[File(instrument.soundFontId).canonicalPath]}.getOrNull()?:return@mapNotNull null
                            val preset=runCatching{synth.presets(file).firstOrNull{it.bank==instrument.bank&&it.program==instrument.program}}.getOrNull()?:return@mapNotNull null
                            instrument to com.musicstudiopro.replacement.InstrumentSynthesis.Choice(file,preset)
                        }.toMap()
                    }
                    OpenProject(saved,output,midi,hits,choices,confirmed,pending,
                        com.musicstudiopro.replacement.PresetMemory.decode(state.optJSONObject("lastPreset")),
                        com.musicstudiopro.portable.MixVolumeState.decode(state.optJSONObject("mixVolumes"),
                            com.musicstudiopro.portable.MixVolumeState.allowed(output?.active?.keys.orEmpty(),output?.base?.containsKey("drums")==true)),localMix,resolved)
                } }
            } finally { advancedBusy = false }
            if(row!=null && (projectGoogle!==session || !session!!.active()))return@launchTracked
            result.onSuccess { opened ->
                val state=opened.saved.state
                val edit=recovery.edit().remove("pending")
                opened.pending?.let { edit.putString("pending",it) }
                if (!edit.commit()) { status.text="Cannot restore MIDI recovery state."; return@onSuccess }
                invalidateGroup(); clearReplacement(); releasePlayback()
                importGeneration++; detectionEpoch++
                projectId=opened.saved.id; projectName=state.getString("name"); savedPending=opened.pending
                lastProjectPreset=opened.lastPreset
                projectBestHistory=com.musicstudiopro.replacement.BestInstrumentHistory.decode(state.optJSONObject("bestHistory"),opened.midi.keys)
                selected=Uri.fromFile(opened.saved.audio); originalDocumentUri=state.optString("source").takeIf { it.isNotBlank() }
                estimatedBpm=state.optDouble("bpm").takeIf { it.isFinite() }; estimatedKey=state.optString("key").takeIf { it.isNotBlank() }
                inspectionReport=state.optString("inspection"); detectedHits=opened.hits
                selectedInstruments.clear(); selectedInstruments.addAll(strings(state.getJSONArray("instruments")))
                selectedStems.clear(); selectedStems.addAll(strings(state.getJSONArray("midiSelection")))
                selectedPlaybackStems.clear(); selectedPlaybackStems.addAll(strings(state.getJSONArray("playbackSelection")))
                chosenRoformer.clear(); chosenRoformer.addAll(strings(state.getJSONArray("models"))); useDrum=state.optBoolean("useDrum")
                completedMidi.clear(); completedMidi.putAll(opened.midi)
                sessionId=state.optString("session").takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                roformerCache=opened.output?.let { PipelineCache(importGeneration,it) }
                renderDetectedHits()
                stems.removeAllViews(); midiChecks.clear()
                opened.output?.let { output ->
                    renderStemRows(output)
                    showReplacement(output.active,completedMidi,sessionId ?: "0".repeat(64),selected?.toString())
                    replacementPanel?.restoreMixSelection(strings(state.getJSONArray("included")),state.optBoolean("mixVisible"))
                    replacementPanel?.restoreGroup(state.optJSONArray("midiGroup")?.let{strings(it)}.orEmpty())
                    replacementPanel?.restoreVolumes(opened.volumes)
                }
                play.isEnabled=true; identify.isEnabled=true; inspect.isEnabled=true; refreshSeparationButtons()
                val loadedRevision=row?.revisionId ?: state.optJSONObject("cloudRevision")?.optString("revisionId")
                    ?: state.optString("portableRevision").takeIf{it.isNotBlank()}
                status.text="Project loaded: $projectName"+(loadedRevision?.let{" · Revision "+it.take(8)}?:"") + if (opened.pending != null) " — resume saved MIDI conversion." else if (inspectionReport.isBlank()) "" else "\n$inspectionReport"
                if(opened.localMix!=null)replacementPanel?.restoreLocalSnapshot(opened.localMix,opened.resolved)
                else replacementPanel?.restoreChoices(opened.choices,opened.confirmed)
            }.onFailure { status.text=it.message ?: "Project load failed" }
        }
    }

    private fun showUsageGuide(){
        val guide=TextView(this).apply{
            textSize=16f
            setPadding(24,16,24,24)
            text=listOf(
                "First use",
                "1. Import audio: select a song from your phone. Use Play / pause original to listen.",
                "2. Inspect audio: check BPM and key.",
                "3. Identify instruments: wait for detection. Confidence scores are estimates.",
                "4. Separate Stems Offline runs only BS-RoFormer SW and displays six usable stems.",
                "Continue to Other Separation (optional): selected audited specialists process only the original Other stem. Continue to Drums Separation (optional): MDX23C DrumSep processes only the original Drums stem into Kick, Snare, Toms, Hi-Hat and Cymbals (combined Ride/Crash). Either may be skipped or run first.",
                "SW and MDX23C DrumSep are bundled. Download specialist models only if you want optional Other refinement. You can mix, convert MIDI, replace and export without either refinement.",
                "Overlapping groups and individual targets cannot be selected together. Refined children and a residual replace their parent in the mix.",
                "Instrument Library: import or download SF2 soundpacks.",
                "Internet is needed only for optional downloads. Audio processing stays offline.",
                "After separation: convert selected stems to MIDI (Step 5), choose and preview replacements (Step 6), preview the complete mix (Step 7), then export WAV (Step 8). These features require runtime verification."
            ).joinToString("\n\n")
        }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Music Studio Pro — Step-by-step guide")
            .setView(ScrollView(this).apply{addView(guide)})
            .setPositiveButton("Close",null).show()
    }
    private fun showModelStorage(){
        if(operationBusy()){status.text="Wait for current processing.";return}
        val store=RoformerModelStore(this)
        val labels=arrayOf("Internal storage","Removable SD card"+if(store.sdAvailable()) "" else " (unavailable)")
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("BS-RoFormer model storage")
            .setSingleChoiceItems(labels,if(store.preferSd()) 1 else 0){dialog,index->
                runCatching { store.setPreferSd(index==1) }
                    .onSuccess { status.text="Storage selected. Existing models remain in their original locations.";dialog.dismiss() }
                    .onFailure { status.text=it.message ?: "Storage unavailable" }
            }.setNeutralButton("Copy installed model"){_,_->showModelCopy()}
            .setNegativeButton("Close",null).show()
    }
    private fun showModelCopy(){
        if(operationBusy())return
        val store=RoformerModelStore(this)
        val manager=ModelManager(this)
        val actions=mutableListOf<Pair<String,()->File>>()
        for(model in store.installed().sortedBy{it.target}){
            actions.add(InstrumentLabels.label(model.target) to {store.copyToSelectedStorage(model.sha).file})
        }
        if(manager.drumInstalled.isFile)actions.add("MDX23C DrumSep" to {manager.copyDrumToSelectedStorage()})
        if(actions.isEmpty()){status.text="No installed optional AI models";return}
        val destination=if(store.preferSd()) "SD card" else "internal storage"
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Copy to "+destination)
            .setItems(actions.map{it.first}.toTypedArray()){_,index->
                if(operationBusy())return@setItems
                advancedBusy=true
                launchTracked("Copy AI model") {
                    try{
                        status.text="Copying "+actions[index].first+"..."
                        val result=withContext(Dispatchers.IO){runCatching{actions[index].second()}}
                        status.text=result.fold({"Verified copy ready; original retained."},{it.message ?: "Copy failed"})
                    }finally{advancedBusy=false}
                }
            }.setNegativeButton("Cancel",null).show()
    }
    private fun showDownloadCatalog(){
        if(operationBusy()){status.text="Wait for current processing.";return}
        val manager=ModelManager(this)
        val entries=ModelDownloadCatalog.entries
        val labels=entries.map{e->
            val exists=manager.drumInstalled.isFile
            e.title+" — "+if(exists)"installed (verify)" else "restore offline, "+(e.limit/1000000)+" MB"
        }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Optional model downloads")
            .setItems(labels){_,i->
                val entry=entries[i]
                androidx.appcompat.app.AlertDialog.Builder(this).setTitle(entry.title)
                    .setMessage("Restore the verified MDX23C model from this APK without internet. Audio stays on this device. The model checksum is verified.")
                    .setNegativeButton("Cancel",null).setPositiveButton("Restore / verify"){_,_->downloadModel(entry)}.show()
            }.setNeutralButton("Model storage"){_,_->showModelStorage()}.setPositiveButton("Google Drive"){_,_->showDriveConnection()}.setNegativeButton("Close",null).show()
    }
    private fun downloadModel(entry:ModelDownloadCatalog.Entry){
        if(operationBusy())return
        advancedBusy=true
        val pause=java.util.concurrent.atomic.AtomicBoolean(false)
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(32,24,32,24)}
        val message=TextView(this).apply{text="Checking bundled MDX23C model..."}
        val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{max=100;isIndeterminate=true}
        layout.addView(message);layout.addView(bar)
        val dialog=androidx.appcompat.app.AlertDialog.Builder(this).setTitle(entry.title)
            .setView(layout).setCancelable(false).setNegativeButton("Pause",null).create()
        dialog.show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener{
            pause.set(true);message.text="Pausing...";it.isEnabled=false
        }
        launchTracked("Download AI model", { message.text=it }) {
            try{
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val result=withContext(Dispatchers.IO){runCatching{
                    var last=-1
                    ModelDownloadCatalog.install(this@MainActivity,entry,{pause.get() || job?.isActive==false}){done,total->
                        ProcessingProgress.report("Download AI model",done,total)
                        val percent=(done*100/total).toInt()
                        if(percent!=last){
                            last=percent
                            runOnUiThread{
                                if(dialog.isShowing && !pause.get()){
                                    bar.isIndeterminate=false;bar.progress=percent
                                    message.text=if(percent==100) "100% restored and verified." else
                                        "Restoring: "+percent+"% ("+(done/1048576)+" / "+(total/1048576)+" MiB)"
                                }
                            }
                        }
                    }
                }}
                status.text=result.fold({entry.title+" installed and verified."},{it.message ?: "Download failed; retry to resume"})
                if(result.isFailure && !isFinishing){
                    dialog.dismiss()
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("Restore incomplete").setMessage(status.text.toString()+"\nRetry using the selected storage location.")
                        .setPositiveButton("Resume"){_,_->downloadModel(entry)}
                        .setNegativeButton("Later",null).show()
                }
            }finally{advancedBusy=false;dialog.dismiss()}
        }
    }
    private fun showAdvancedModels(){
        if(operationBusy()) return
        val installed=RoformerModelStore(this).installed().sortedBy { it.target }
        val layout=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(24,16,24,16) }
        layout.addView(TextView(this).apply {
            text="All 53 audited models remain in the catalog. Stage 2 uses only Other targets. DrumSep owns Drums; group/individual overlap is blocked."
        })
        val boxes=installed.map { model ->
            CheckBox(this).apply {
                text=InstrumentLabels.label(model.target)
                isEnabled=model.target in RoformerOnlyPipeline.otherTargets
                isChecked=isEnabled && model.sha in chosenRoformer
                layout.addView(this)
            }
        }
        layout.addView(TextView(this).apply { text="Installed targets: "+installed.map { it.target }.distinct().size+"/53" })
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Other specialists")
            .setView(ScrollView(this).apply { addView(layout) })
            .setNeutralButton("Import ONNX") { _,_ -> roformerPicker.launch(arrayOf("*/*")) }
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Apply",null).create().apply {
                setOnShowListener {
                    getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val chosen=installed.filterIndexed { i,_ -> boxes[i].isChecked }
                        runCatching { RoformerOnlyPipeline.validateOtherTargets(chosen.map { it.target }) }
                            .onSuccess {
                                chosenRoformer.clear()
                                chosenRoformer.addAll(chosen.map { it.sha })
                                getSharedPreferences("advanced-models",MODE_PRIVATE).edit()
                                    .putStringSet("models",chosenRoformer.toSet()).apply()
                                status.text="Other specialist selection saved."
                                dismiss()
                            }.onFailure { status.text=it.message ?: "Overlapping targets" }
                    }
                }
                show()
            }
    }
    private fun requestedOtherTargets(configured:Set<String>, labels:Set<String>):Set<String> {
        val catalog=DriveRoformerDownloads.parseCatalog(assets.open("private-model-catalog.json").bufferedReader().use { it.readText() })
        val explicit=catalog.filter { it.sha in configured && it.target in RoformerOnlyPipeline.otherTargets }.map { it.target }.toSet()
        val detected=labels.mapNotNull { InstrumentPreviewTarget.resolve(it) }.toSet()
        return RoformerOnlyPipeline.selectTargets(explicit,detected)
    }
    // Session-only cache: importing audio invalidates the entire three-stage result.
    private var importGeneration = 0L
    private data class PipelineCache(val generation:Long,val output:RoformerOnlyPipeline.Output)
    private var roformerCache:PipelineCache?=null
    private var replacementPanel: com.musicstudiopro.replacement.ReplacementPanel? = null
    private var replacementContainer: LinearLayout? = null
    private var replacementSourceUri: String? = null
    private var pendingExport: File? = null
    private var pendingExportSource: String? = null
    private var exportGeneration = -1L
    private val wavExport = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val file = pendingExport
        val generation = exportGeneration
        val sourceUri = pendingExportSource
        val protectedUris = listOfNotNull(selected,sourceUri?.let { Uri.parse(it) },originalDocumentUri?.let { Uri.parse(it) })
        pendingExport = null
        pendingExportSource = null
        exportGeneration = -1L
        if (uri == null || file == null || generation != importGeneration) return@registerForActivityResult
        if (uri in protectedUris || !file.isFile) {
            status.text = "Choose a new export document; original audio is protected."
            return@registerForActivityResult
        }
        advancedBusy = true
        launchTracked("Export WAV") {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                        val expected = file.length()
                        val frames = com.musicstudiopro.replacement.AlignedWav.frames(file)
                        require(expected == 44 + frames*4)
                        val saved = requireNotNull(com.musicstudiopro.replacement.ExportRecovery(this@MainActivity).load())
                        require(saved.file.canonicalFile == file.canonicalFile && saved.sourceUri == sourceUri)
                        require(com.musicstudiopro.replacement.FullTrackRenderer.sha256(file) { job?.isActive == false } == saved.sha256) { "Approved WAV has changed; render and approve again." }
                        val written = file.inputStream().buffered().use { input ->
                            val fd = com.musicstudiopro.replacement.ExportSafety.openNew(contentResolver,uri,protectedUris)
                            val out = android.os.ParcelFileDescriptor.AutoCloseOutputStream(fd)
                            out.use { output ->
                                var total = 0L
                                val buffer = ByteArray(65536)
                                while (true) {
                                    if (job?.isActive == false) throw java.util.concurrent.CancellationException()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    output.write(buffer,0,n)
                                    total += n
                                ProcessingProgress.report("Writing WAV",total,expected)
                                }
                                output.flush()
                                total
                            }
                        }
                        check(written == expected) { "Incomplete WAV export" }
                        file.inputStream().buffered().use { original ->
                            val reopened = contentResolver.openInputStream(uri) ?: error("Cannot reopen exported WAV")
                            reopened.buffered().use { copy ->
                                val a = ByteArray(65536)
                                val b = ByteArray(65536)
                                var remaining = expected
                                val readA = java.io.DataInputStream(original)
                                val readB = java.io.DataInputStream(copy)
                                while (remaining > 0) {
                                    if (job?.isActive == false) throw java.util.concurrent.CancellationException()
                                    val n = minOf(remaining,a.size.toLong()).toInt()
                                    readA.readFully(a,0,n)
                                    readB.readFully(b,0,n)
                                    check((0 until n).all { a[it]==b[it] }) { "Export verification mismatch" }
                                    remaining -= n
                                    ProcessingProgress.report("Verifying exported WAV",expected-remaining,expected)
                                }
                                check(readB.read() == -1) { "Unexpected trailing export bytes" }
                            }
                        }
                    }
                }
                if (generation == importGeneration) status.text = result.fold(
                    { runCatching { com.musicstudiopro.replacement.ExportRecovery(this@MainActivity).clear() }.fold(
                        { "Final WAV saved and verified against the rendered file." },
                        { "WAV saved and verified; recovery record could not be cleared." }) },
                    { "Export failed; destination may contain an incomplete file. Use Retry saved WAV export with a new document. " + (it.message ?: "") })
            } finally { advancedBusy = false }
        }
    }
    private fun launchApprovedExport(file: File, sourceUri: String?) {
        if (operationBusy()) return
        try {
            com.musicstudiopro.replacement.ExportRecovery(this).save(file,sourceUri)
            pendingExportSource = sourceUri
            pendingExport = file
            exportGeneration = importGeneration
            wavExport.launch("Music-Studio-Pro-final.wav")
        } catch(e: Exception) {
            pendingExport = null
            pendingExportSource = null
            exportGeneration = -1L
            status.text = e.message ?: "Cannot open export picker"
        }
    }
    private fun retrySavedExport() {
        if (operationBusy()) return
        runCatching { com.musicstudiopro.replacement.ExportRecovery(this).load() }
            .onSuccess { saved ->
                if (saved == null) status.text = "No saved export to retry."
                else launchApprovedExport(saved.file,saved.sourceUri)
            }.onFailure { status.text = it.message ?: "Saved export unavailable. Render and approve the mix again." }
    }
    private fun clearReplacement() {
        replacementPanel?.dispose()
        replacementPanel = null
        replacementSourceUri = null
        replacementContainer?.let { stems.removeView(it) }
        replacementContainer = null
        pendingExport = null
        pendingExportSource = null
        exportGeneration = -1L
    }
    private fun showReplacement(originals: Map<String,File>, midi: Map<String,File>, id: String, sourceUri: String?) {
        if (originals.isEmpty() || !midi.keys.all { it in originals }) return
        val frames = runCatching { com.musicstudiopro.replacement.AlignedWav.frames(originals.values.first()) }.getOrDefault(0L)
        if (frames <= 0 || originals.values.any { !com.musicstudiopro.replacement.AlignedWav.valid(it,44100,frames) }) {
            status.text = "Aligned original stems unavailable; separate the source again."
            return
        }
        clearReplacement()
        sessionId = id
        replacementSourceUri = sourceUri
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        replacementContainer = container
        stems.addView(container)
        replacementPanel = com.musicstudiopro.replacement.ReplacementPanel(
            this,container,originals,midi,frames,
            { !operationBusy() },
            { advancedBusy = it },
            { status.text = it },
            { releasePlayback() },
            { file,original,panel -> addStemPreview(file,panel,true,true,original) },
            { file ->
                launchApprovedExport(file,originalDocumentUri ?: replacementSourceUri ?: selected?.toString())
            },
            { tracks -> sessionId?.let { com.musicstudiopro.replacement.ReplacementRecovery(this).saveChoices(it,tracks,lastProjectPreset,projectBestHistory) } },
            { com.musicstudiopro.replacement.ExportRecovery(this).clear() },
            lastProjectPreset,
            { preset -> lastProjectPreset=preset },
            projectBestHistory,
            { history -> projectBestHistory=history },
            { file,panel -> addStemPreview(file,panel,true,false,null) },
            { estimatedBpm },
            roformerCache?.output?.takeIf{it.active==originals&&it.drums.isNotEmpty()}?.base?.get("drums"),
            { volumes -> sessionId?.let { com.musicstudiopro.replacement.ReplacementRecovery(this).saveVolumes(it,volumes) } },
            { gains -> updateLiveFaders(gains) },
            { id,file,original,panel -> addLiveTrack(id,file,original,panel) },
            { wet,dry,panel -> addLiveControls(panel,listOfNotNull(wet,dry)) })
    }
    private fun reopenCompletedReplacement() {
        if (operationBusy()) return
        advancedBusy = true
        launchTracked("Reopen saved MIDI session") {
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching { com.musicstudiopro.replacement.ReplacementRecovery(this@MainActivity).load() }
                }
            } finally { advancedBusy = false }
            result.onSuccess { saved ->
                invalidateGroup()
                releasePlayback()
                if (selected != null && saved.sourceUri != selected?.toString()) { status.text = "The saved MIDI belongs to another source. Load its project instead."; return@onSuccess }
                completedMidi.clear(); completedMidi.putAll(saved.midi)
                lastProjectPreset=saved.lastPreset
                projectBestHistory=saved.bestHistory
                showReplacement(saved.originals,saved.midi,saved.id,saved.sourceUri)
                replacementPanel?.restoreVolumes(saved.volumes.filterKeys{it in saved.originals ||
                    it=="drums"&&roformerCache?.output?.takeIf{o->o.active==saved.originals&&o.drums.isNotEmpty()}?.base?.containsKey("drums")==true})
                status.text = "Saved MIDI session reopened. No AI conversion needed."
                replacementPanel?.restoreChoices(saved.choices)
            }.onFailure { status.text = it.message ?: "Unable to reopen MIDI session" }
        }
    }
    private var midiJob: kotlinx.coroutines.Job? = null
    private var estimatedBpm: Double? = null
    private var estimatedKey: String? = null
    private fun addMidiConversion(files: Map<String, File>) {
        stems.addView(Button(this).apply {
            text = "5. Convert selected new stems to MIDI"
            setOnClickListener {
                if (operationBusy() || midiJob?.isActive == true) return@setOnClickListener
                val chosen = ProjectTrackState.newMidiSelection(selectedStems,files,completedMidi)
                if (chosen.isEmpty()) { status.text = "Select one or more not-yet-converted stems first."; return@setOnClickListener }
                if (getSharedPreferences("midi-recovery",MODE_PRIVATE).contains("pending")) {
                    status.text = "A paused MIDI session exists. Resume it before starting a new conversion."
                    return@setOnClickListener
                }
                startMidiBatch(chosen,estimatedBpm ?: 120.0,estimatedKey,files,selected?.toString())
            }
        })
    }
    private fun showMidiCheckpointStorage() {
        if (operationBusy() || midiJob?.isActive == true) {
            status.text = "Wait for current processing."
            return
        }
        val root = File(filesDir,"midi")
        val pending = getSharedPreferences("midi-recovery",MODE_PRIVATE).contains("pending")
        val checkpoints = root.listFiles().orEmpty().filter { it.isDirectory &&
            it.name.matches(Regex("[0-9a-f]{64}")) }.flatMap { dir ->
            dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".pitch-checkpoint") &&
                it.canonicalFile.parentFile == dir.canonicalFile }
        }
        val bytes = checkpoints.sumOf { it.length() }
        val builder = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("MIDI checkpoint storage")
            .setMessage("Saved inference checkpoints: "+checkpoints.size+"\nStorage: "+(bytes/1048576)+" MiB\n"+
                if(pending) "A pending conversion exists. Resume it before clearing checkpoints."
                else if(ProjectStore(this).list().isNotEmpty()) "Saved projects may reference these checkpoints; cleanup is disabled to protect them." else "Clearing checkpoints does not remove MIDI files, original audio, stems or AI models.")
            .setNegativeButton("Close",null)
        if(!pending && ProjectStore(this).list().isEmpty() && checkpoints.isNotEmpty()) builder.setPositiveButton("Clear checkpoints") { _,_ ->
            if (operationBusy() || midiJob?.isActive == true ||
                getSharedPreferences("midi-recovery",MODE_PRIVATE).contains("pending")) {
                status.text="Cleanup unavailable during pending processing."
            } else {
                var removed=0
                for(file in checkpoints) if(file.delete()) removed++
                status.text="Removed $removed of ${checkpoints.size} temporary checkpoints."
            }
        }
        builder.show()
    }
    private fun resumeMidiBatch() {
        if (operationBusy() || midiJob?.isActive == true) return
        try {
            val saved = getSharedPreferences("midi-recovery",MODE_PRIVATE).getString("pending",null)
                ?: error("No pending MIDI conversion.")
            val obj = org.json.JSONObject(saved)
            val entries = obj.getJSONArray("stems")
            val chosen = (0 until entries.length()).map { i ->
                val entry = entries.getJSONObject(i)
                val name = entry.getString("name")
                val file = File(entry.getString("path")).canonicalFile
                require(name.matches(Regex("[a-zA-Z0-9_-]+")))
                require(file.path.startsWith(File(filesDir,"stems").canonicalPath+File.separator))
                require(file.isFile && file.length()==entry.getLong("bytes") &&
                    file.lastModified()==entry.getLong("modified")) { "Saved stem missing or changed: $name" }
                name to file
            }
            require(chosen.isNotEmpty())
            val all = obj.optJSONArray("originals")
            val originals = if (all == null) emptyMap() else (0 until all.length()).associate { i ->
                val entry = all.getJSONObject(i)
                val name = entry.getString("name")
                val file = File(entry.getString("path")).canonicalFile
                require(name.matches(Regex("[a-zA-Z0-9_-]+")))
                require(file.path.startsWith(File(filesDir,"stems").canonicalPath+File.separator))
                require(file.isFile && file.length()==entry.getLong("bytes") &&
                    file.lastModified()==entry.getLong("modified")) { "Saved original stem missing or changed: $name" }
                name to file
            }
            require(selected == null || selected.toString() == obj.optString("source")) { "Paused MIDI batch belongs to another project." }
            startMidiBatch(chosen,obj.getDouble("bpm"),obj.optString("key").takeIf{it.isNotEmpty()},originals,obj.optString("source").takeIf { it.isNotBlank() })
        } catch (e: Exception) { status.text=e.message ?: "Cannot recover MIDI session" }
    }
    private fun startMidiBatch(chosen: List<Pair<String,File>>, bpm: Double, key: String?, originals: Map<String,File>, sourceUri: String?) {
                val generation = importGeneration
                val recovery = getSharedPreferences("midi-recovery",MODE_PRIVATE)
                val entries = org.json.JSONArray()
                for ((name,file) in chosen) {
                    entries.put(org.json.JSONObject().put("name",name).put("path",file.absolutePath)
                        .put("bytes",file.length()).put("modified",file.lastModified()))
                }
                val all = org.json.JSONArray()
                for ((name,file) in originals) {
                    all.put(org.json.JSONObject().put("name",name).put("path",file.absolutePath)
                        .put("bytes",file.length()).put("modified",file.lastModified()))
                }
                val pending = org.json.JSONObject().put("stems",entries).put("originals",all).put("bpm",bpm).put("key",key ?: "").put("source",sourceUri.orEmpty())
                if (!recovery.edit().putString("pending",pending.toString()).commit()) {
                    status.text="Could not save MIDI recovery session."
                    return
                }
                // Stable batch identity includes immutable session stem paths and metadata.
                val identity = chosen.sortedBy { it.first }.joinToString("|") {
                    it.first + ":" + it.second.absolutePath + ":" + it.second.length() + ":" + it.second.lastModified()
                } + "|$bpm|$key|v3"
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                val directory = File(filesDir,"midi/"+digest)
                releasePlayback()
                val paused = java.util.concurrent.atomic.AtomicBoolean(false)
                advancedBusy = true
                val dialog = androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Offline audio to MIDI")
                    .setMessage("Converting selected stems. Audio stays on this device.")
                    .setCancelable(false).setNegativeButton("Pause",null).create()
                // Listen to the selected source stems while MIDI transcription runs independently.
                val auditionPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val sourcePicker = Spinner(this).apply {
                    adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, chosen.map { InstrumentLabels.label(it.first) })
                    contentDescription = "Choose source stem to preview during MIDI conversion"
                }
                val sourceControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                auditionPanel.addView(TextView(this).apply { text = "Source stem preview (optional)" })
                auditionPanel.addView(sourcePicker)
                auditionPanel.addView(sourceControls)
                var sourceIndex = -1
                sourcePicker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                        if (position !in chosen.indices || position == sourceIndex) return
                        sourceIndex = position
                        releasePlayback()
                        sourceControls.removeAllViews()
                        addStemPreview(chosen[position].second, sourceControls)
                    }
                    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                }
                dialog.setView(auditionPanel)
                dialog.setOnDismissListener { releasePlayback() }
                dialog.show()
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener { paused.set(true); dialog.setMessage("Pausing at the next processing boundary...") }
                midiJob = launchTracked("Audio to MIDI", { dialog.setMessage(it) }) {
                    try {
                        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                check(directory.isDirectory || directory.mkdirs())
                                val engine = BasicPitchEngine(this@MainActivity)
                                for ((index, entry) in chosen.withIndex()) {
                                    val (name,file) = entry
                                    if (paused.get()) break
                                    val destination = File(directory,name+".mid")
                                    if (MidiWriter.isComplete(destination)) continue
                                    if (destination.exists()) {
                                        val quarantine = File(directory,name+".invalid-"+java.util.UUID.randomUUID())
                                        check(destination.renameTo(quarantine)) { "Cannot quarantine incomplete MIDI: $name" }
                                    }
                                    val targetSamples=com.musicstudiopro.replacement.AlignedWav.frames(file)*BasicPitchEngine.RATE/44100
                                    ProcessingProgress.report("MIDI "+(index+1)+"/"+chosen.size+" — "+name,0,targetSamples)
                                    val notes = engine.transcribe(Uri.fromFile(file),{job?.isActive==false || paused.get()},File(directory,name+".pitch-checkpoint")) { samples ->
                                        ProcessingProgress.report("MIDI "+(index+1)+"/"+chosen.size+" — "+name,samples,targetSamples)
                                        runOnUiThread { if(importGeneration==generation) dialog.setMessage(
                                            "Instrument "+(index+1)+"/"+chosen.size+": "+InstrumentLabels.label(name)+" — "+(samples/BasicPitchEngine.RATE)+" seconds processed") }
                                    }
                                    if(job?.isActive==false || paused.get()) throw java.util.concurrent.CancellationException()
                                    MidiWriter.write(notes,destination,bpm,key)
                                    // Keep checkpoints until explicit cleanup; never remove original stems.
                                }
                                directory
                            }
                        }

                        if(importGeneration==generation) status.text = result.fold(
                            {if(paused.get()) "Paused. Tap Step 5 with the same selection to resume saved inference windows." else "MIDI conversion complete: "+chosen.size+" files. "+it.absolutePath},
                            {if(paused.get()) "Paused. Tap Step 5 with the same selection to resume saved inference windows." else it.message ?: "MIDI conversion failed"})
                        if (importGeneration == generation && originals.isNotEmpty()) {
                            val newly = chosen.associate { it.first to File(directory,it.first+".mid") }
                                .filterValues { MidiWriter.isComplete(it) }
                            ProjectTrackState.mergeMidi(completedMidi,newly)
                            updateMidiChecks()
                            if (replacementPanel == null) showReplacement(originals,completedMidi,digest,sourceUri)
                            else replacementPanel?.addMidi(completedMidi)
                            sessionId = digest
                            if (result.isSuccess && !paused.get() && newly.size == chosen.size) {
                                runCatching {
                                    com.musicstudiopro.replacement.ReplacementRecovery(this@MainActivity)
                                        .complete(digest,originals,completedMidi,sourceUri,replacementPanel?.tracksSnapshot().orEmpty(),lastProjectPreset,projectBestHistory,replacementPanel?.volumeSnapshot().orEmpty())
                                }.onFailure { status.text = it.message ?: "Unable to persist completed MIDI session" }
                            }
                        } else if (result.isSuccess && !paused.get() && importGeneration == generation) {
                            recovery.edit().remove("pending").commit()
                        }
                    } finally {
                        dialog.dismiss()
                        advancedBusy = false
                    }
                }
    }
    private fun refreshSeparationButtons() {
        if(!::separate.isInitialized || !::continueOther.isInitialized || !::continueDrums.isInitialized ||
            !::resetOther.isInitialized || !::resetDrums.isInitialized) return
        val output=roformerCache?.takeIf { it.generation==importGeneration }?.output
        val otherDone=output?.other?.isNotEmpty()==true
        val drumsDone=output?.drums?.isNotEmpty()==true
        separate.isEnabled=selected!=null && !separating
        separate.text="4. Separate Stems Offline — BS-RoFormer SW"
        continueOther.isEnabled=output!=null && !otherDone && !separating
        continueOther.text=if(otherDone) "Other Separation Complete" else "Continue to Other Separation (Optional)"
        continueDrums.isEnabled=output!=null && !drumsDone && !separating
        continueDrums.text=if(drumsDone) "Drums Separation Complete" else "Continue to Drums Separation (Optional)"
        resetOther.visibility=if(otherDone) android.view.View.VISIBLE else android.view.View.GONE
        resetDrums.visibility=if(drumsDone) android.view.View.VISIBLE else android.view.View.GONE
        resetOther.isEnabled=otherDone && !separating
        resetDrums.isEnabled=drumsDone && !separating
    }

    private fun confirmSeparationReset(parent:String) {
        if(operationBusy() || midiJob?.isActive==true) { status.text="Finish current processing before resetting.";return }
        if(getSharedPreferences("midi-recovery",MODE_PRIVATE).contains("pending")) {
            status.text="Resume the paused MIDI batch before resetting separated stems.";return
        }
        val cached=roformerCache?.takeIf{it.generation==importGeneration} ?: return
        val children=if(parent=="other")cached.output.other else cached.output.drums
        if(children.isEmpty())return
        val name=if(parent=="other")"Other" else "Drums"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Undo / Reset "+name+" Separation?")
            .setMessage("Restore the original BS-RoFormer "+name+" stem. Only its refined stems, residual, MIDI and replacement choices will leave the active project. Other stems, saved projects, original audio, downloaded models and exported files remain unchanged. You can separate "+name+" again without running SW.")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Reset "+name){_,_->
                if(roformerCache!==cached || operationBusy() || midiJob?.isActive==true ||
                    getSharedPreferences("midi-recovery",MODE_PRIVATE).contains("pending")) {
                    status.text="Project or processing changed; reset not applied.";return@setPositiveButton
                }
                resetSeparation(cached,parent)
            }.show()
    }

    private fun resetSeparation(cached:PipelineCache,parent:String) {
        val previous=cached.output
        val output=runCatching{previous.resetRefinement(parent)}.getOrElse{
            status.text=it.message ?: "Cannot reset separation.";return
        }
        val unchanged=output.active.filter{(id,file)->previous.active[id]==file}.keys
        val removed=previous.active.keys-unchanged
        val oldPanel=replacementPanel
        val keptMidi=completedMidi.filterKeys{it in unchanged}
        val keptHistory=projectBestHistory.filterKeys{it in keptMidi}
        val keptTracks=oldPanel?.tracksSnapshot().orEmpty().filter{it.id in keptMidi}
        val keptVolumes=oldPanel?.matchingVolumes(output.active,output.base["drums"].takeIf{output.drums.isNotEmpty()}).orEmpty()
        val oldIncluded=oldPanel?.includedSnapshot() ?: previous.active.keys
        val oldVisible=oldPanel?.selectionWasVisible()==true
        val nextIncluded=(oldIncluded.intersect(unchanged)+
            (if(oldIncluded.any{it in removed})setOf(parent) else emptySet())).toSet()
        val persisted=runCatching {
            com.musicstudiopro.replacement.ExportRecovery(this).clear()
            com.musicstudiopro.replacement.ReplacementRecovery(this).updateAfterRefinement(sessionId,output.active,keptMidi,selected?.toString(),keptTracks,lastProjectPreset,keptHistory,keptVolumes)
        }
        if(persisted.isFailure){status.text=persisted.exceptionOrNull()?.message ?: "Cannot update recovery; reset not applied.";return}
        fun restoreSelection(selection:MutableSet<String>){
            val parentSelected=selection.any{it in removed}
            selection.retainAll(unchanged)
            if(parentSelected)selection.add(parent)
        }
        restoreSelection(selectedStems);restoreSelection(selectedPlaybackStems)
        completedMidi.clear();completedMidi.putAll(keptMidi)
        projectBestHistory=keptHistory
        roformerCache=PipelineCache(cached.generation,output)
        val drumState=oldPanel?.detachDrumState()
        invalidateGroup();releasePlayback();clearReplacement()
        stems.removeAllViews()
        renderStemRows(output)
        showReplacement(output.active,completedMidi,sessionId ?: "0".repeat(64),selected?.toString())
        if(oldPanel!=null)replacementPanel?.inheritUnchanged(oldPanel,unchanged,nextIncluded,oldVisible)
        drumState?.let{transfer->replacementPanel?.restoreDrumState(transfer)?:transfer.discard()}
        refreshSeparationButtons()
        status.text=(if(parent=="other")"Other" else "Drums")+" separation reset. Original parent restored. You can separate it again."
    }

    private fun separateAudio(stage:Int=1) {
        val uri=selected ?: return
        if(operationBusy()) return
        if (getSharedPreferences("midi-recovery",MODE_PRIVATE).contains("pending")) { status.text = "Resume the paused MIDI batch before changing separated stems."; return }
        require(stage in 1..3)
        val generation=importGeneration
        val cached=roformerCache?.takeIf { it.generation==generation }?.output
        if(stage!=1 && cached==null) {
            status.text="Complete Separate Stems Offline (SW) first."
            return
        }
        if((stage==2 && cached?.other?.isNotEmpty()==true) || (stage==3 && cached?.drums?.isNotEmpty()==true)) {
            status.text="Reset the completed separation first.";return
        }
        val cancel=java.util.concurrent.atomic.AtomicBoolean(false)
        separationCancelled=cancel
        val configured=chosenRoformer.toSet()
        val labels=selectedInstruments.toSet()
        val root=File(filesDir,"stems/roformer-"+java.util.UUID.randomUUID())
        var unpublished=false
        separating=true
        refreshSeparationButtons()
        val running=when(stage) { 1->separate; 2->continueOther; else->continueDrums }
        val started=android.os.SystemClock.elapsedRealtime()
        var phase=when(stage) { 1->"Verifying SW"; 2->"Preparing Other separation"; else->"Preparing Drums separation" }
        fun updateSeparationStatus() {
            if(importGeneration!=generation) return
            val elapsed=(android.os.SystemClock.elapsedRealtime()-started)/1000
            val message=if(cancel.get()) "Cancelling separation…" else phase
            status.text="$message — ${elapsed/60}m ${elapsed%60}s elapsed"
            running.text=if(cancel.get()) "Cancelling…" else "Separating offline… ${elapsed/60}m ${elapsed%60}s"
        }
        val heartbeat=object:Runnable {
            override fun run() {
                if(separating && separationCancelled===cancel) {
                    updateSeparationStatus()
                    playbackHandler.postDelayed(this,1000)
                }
            }
        }
        heartbeat.run()
        launchTracked(when(stage) { 1->"BS-RoFormer SW";2->"Other Separation";else->"Drums Separation" }) {
            try {
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val result=withContext(Dispatchers.IO) {
                    runCatching {
                        val pipeline=RoformerOnlyPipeline(this@MainActivity)
                        val cancelled={cancel.get() || job?.isActive==false}
                        val progress:(String,Long,Long)->Unit={name,done,total->
                            ProcessingProgress.report(name,done,total)
                            runOnUiThread {
                            if(importGeneration==generation && separationCancelled===cancel && !cancel.get()) {
                                phase=if(total>0) "$name: ${done*100/total}%" else name
                                updateSeparationStatus()
                            }
                        }}
                        val output=when(stage) {
                            1 -> pipeline.separateBase(uri,root,cancelled,progress)
                            2 -> pipeline.refineOther(requireNotNull(cached),root,requestedOtherTargets(configured,labels),cancelled,progress)
                            else -> pipeline.refineDrums(requireNotNull(cached),root,cancelled,progress)
                        }
                        unpublished=root.exists()
                        output
                    }
                }
                if(importGeneration!=generation || cancel.get()) {
                    status.text="Separation cancelled. Previous stems retained."
                    return@launchTracked
                }
                result.onSuccess { output ->
                    val oldActive = roformerCache?.output?.active.orEmpty()
                    val previousTracks = replacementPanel?.tracksSnapshot().orEmpty()
                    val oldIncluded = replacementPanel?.includedSnapshot().orEmpty()
                    val oldVisible = replacementPanel?.selectionWasVisible() == true
                    val unchanged = output.active.filter { (id,file) -> oldActive[id] == file }.keys
                    val retainedMidi=completedMidi.filterKeys { it in unchanged }
                    val retainedHistory=projectBestHistory.filterKeys { it in retainedMidi }
                    val retainedVolumes=if(stage==1)emptyMap()else replacementPanel?.matchingVolumes(output.active,output.base["drums"].takeIf{output.drums.isNotEmpty()}).orEmpty()
                    val persisted=runCatching {
                        com.musicstudiopro.replacement.ExportRecovery(this@MainActivity).clear()
                        com.musicstudiopro.replacement.ReplacementRecovery(this@MainActivity).updateAfterRefinement(
                            sessionId,output.active,retainedMidi,selected?.toString(),
                            previousTracks.filter { it.id in retainedMidi },lastProjectPreset,retainedHistory,retainedVolumes)
                    }
                    if(persisted.isFailure){
                        status.text=persisted.exceptionOrNull()?.message ?: "Cannot update recovery; previous stems retained."
                        return@onSuccess
                    }
                    completedMidi.keys.retainAll(unchanged)
                    projectBestHistory=retainedHistory
                    val drumState=if(stage!=1)replacementPanel?.detachDrumState() else null
                    roformerCache=PipelineCache(generation,output)
                    unpublished=false
                    invalidateGroup()
                    clearReplacement()
                    releasePlayback()
                    stems.removeAllViews()
                    val previousSelection=selectedStems.toSet()
                    val previousPlayback=selectedPlaybackStems.toSet()
                    selectedStems.clear()
                    selectedPlaybackStems.clear()
                    val base=output.active
                    if(stage==1) selectedStems.addAll(labels.mapNotNull { targetFor(it,base.keys) })
                    else {
                        selectedStems.addAll(previousSelection.intersect(base.keys))
                        if("other" in previousSelection && output.other.isNotEmpty()) selectedStems.addAll(output.other.keys+"other_residual")
                        if("drums" in previousSelection && output.drums.isNotEmpty()) selectedStems.addAll(output.drums.keys+"drums_residual")
                        selectedPlaybackStems.addAll(previousPlayback.intersect(base.keys))
                        if ("other" in previousPlayback && output.other.isNotEmpty()) selectedPlaybackStems.addAll((output.other.keys+"other_residual").intersect(base.keys))
                        if ("drums" in previousPlayback && output.drums.isNotEmpty()) selectedPlaybackStems.addAll((output.drums.keys+"drums_residual").intersect(base.keys))
                    }
                    status.text=when(stage) {
                        1 -> "SW complete: six stems ready. Other and Drums refinement are optional."
                        2 -> "Other separation complete. Drums refinement remains optional. ${base.size} active stems."
                        else -> "Drums separation complete. Other refinement remains optional. ${base.size} active stems."
                    }
                    renderStemRows(output)
                    showReplacement(output.active,completedMidi,sessionId ?: "0".repeat(64),selected?.toString())
                    replacementPanel?.restoreVolumes(retainedVolumes)
                    if(oldVisible){
                        val newIds=output.active.keys-unchanged
                        val selectedNew=when(stage){
                            2->if("other" in oldIncluded)newIds else emptySet()
                            3->if("drums" in oldIncluded)newIds else emptySet()
                            else->newIds
                        }
                        replacementPanel?.restoreMixSelection(oldIncluded.intersect(unchanged)+selectedNew,true)
                    }
                    drumState?.let{transfer->replacementPanel?.restoreDrumState(transfer)?:transfer.discard()}
                    val retained = previousTracks.filter { it.id in unchanged && it.id in completedMidi }
                    val choices = retained.mapNotNull { t -> t.instrument?.let { t.id to it } }.toMap()
                    val confirmed = retained.filter { it.confirmed }.map { it.id }.toSet()
                    if (choices.isNotEmpty()) playbackHandler.post { replacementPanel?.restoreChoices(choices,confirmed) }
                }.onFailure { status.text=it.message ?: "Separation failed. Previous stems retained." }
            } finally {
                playbackHandler.removeCallbacks(heartbeat)
                if(unpublished) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { root.deleteRecursively() }
                separationCancelled=null
                separating=false
                refreshSeparationButtons()
            }
        }
    }
    private fun renderStemRows(output: RoformerOnlyPipeline.Output) {
        midiChecks.clear()
        val base = output.active
                    stems.addView(TextView(this@MainActivity).apply { text="Separated original stems — MIDI selection (left) / Group playback (right). Replacement mode is below." })
                    addGroupPreview(base)
                    stems.addView(TextView(this@MainActivity).apply { text = "Tick Group beside any active stems, then Play selected stems together. The mix has one Play/Pause and seek timeline. Changing the selection requires a new preview." })
                    addMidiConversion(base)
                    for((name,file) in base) {
                        stems.addView(LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            addView(CheckBox(this@MainActivity).apply {
                                text = InstrumentLabels.label(name)
                                contentDescription = "$name MIDI selection"
                                isChecked = name in selectedStems && name !in completedMidi
                                midiChecks[name] = this
                                setOnCheckedChangeListener { _, checked ->
                                    if (checked) selectedStems.add(name) else selectedStems.remove(name)
                                }
                            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                            addView(CheckBox(this@MainActivity).apply {
                                text = "Group"
                                contentDescription = "$name group playback"
                                isChecked = name in selectedPlaybackStems
                                setOnCheckedChangeListener { _, checked ->
                                    if (checked) selectedPlaybackStems.add(name) else selectedPlaybackStems.remove(name)
                                    invalidateGroup()
                                }
                            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                        })
                        addLiveTrack(name,file,null,stems,false)
                    }
                    updateMidiChecks()
                    stems.addView(TextView(this@MainActivity).apply { text="Preserved parent previews (not included in active mix)" })
                    for((name,file) in output.base.filterKeys { it !in output.active }) {
                        stems.addView(TextView(this@MainActivity).apply { text=InstrumentLabels.label(name) })
                        addLiveTrack(name,file,null,stems,false)
                    }
    }
    private fun updateMidiChecks() {
        for ((id,check) in midiChecks) {
            val ready = completedMidi[id]?.let { MidiWriter.isComplete(it) } == true
            check.text = InstrumentLabels.label(id)+if(ready) " — MIDI ready" else ""
            check.isEnabled = !ready
            if (ready) { selectedStems.remove(id); check.isChecked = false }
        }
    }
    private fun identifyInstruments() {
        val uri=selected ?: return
        if (operationBusy()) return
        val generation = importGeneration
        val epoch = ++detectionEpoch
        if (auditionButton != null) releasePlayback()
        identify.isEnabled=false
        status.text="Analyzing instruments offline..."
        identificationJob = launchTracked("Identify instruments") {
            val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            val result=withContext(Dispatchers.IO) { runCatching { InstrumentDetector(this@MainActivity).detect(uri,{job?.isActive==false}) } }
            if(selected==uri && generation==importGeneration && epoch==detectionEpoch) {
                result.onSuccess { hits ->
                    instruments.removeAllViews()
                    status.text=if(hits.isEmpty()) "No confident instrument candidates." else "Select instrument candidates for separation and replacement. Scores are model estimates."
                    detectedHits = hits
                    renderDetectedHits()
                }.onFailure { status.text=it.message ?: "Instrument analysis failed" }
            }
            if (epoch==detectionEpoch) identify.isEnabled=selected!=null
        }
        val running = identificationJob
        running?.invokeOnCompletion { cause ->
            runOnUiThread {
                if (!isDestroyed && identificationJob === running) {
                    identify.isEnabled = selected != null
                    if (cause is kotlinx.coroutines.CancellationException && generation == importGeneration)
                        status.text = "Instrument identification cancelled."
                }
            }
        }
    }
    private fun renderDetectedHits() {
        instruments.removeAllViews()
        val hits = detectedHits
                    for ((label, evidence) in hits.groupBy { it.label }) {
                        val check = CheckBox(this@MainActivity).apply {
                            text=InstrumentLabels.label(label)+" — "+evidence.joinToString(" / ") { it.model.substringBefore(".onnx")+": "+(it.score*100).toInt()+"%" }
                            isChecked=label in selectedInstruments
                            setOnCheckedChangeListener { _, checked -> if(checked) selectedInstruments.add(label) else selectedInstruments.remove(label) }
                        }
                        val listen = Button(this@MainActivity).apply {
                            text = "Play"
                            contentDescription = "Play isolated $label"
                            setOnClickListener { playIdentifiedInstrument(label, this) }
                        }
                        instruments.addView(LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            addView(check, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                            addView(listen, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                        })
                    }
    }
    private data class AuditionResult(val file:File,val output:RoformerOnlyPipeline.Output)

    private fun playIdentifiedInstrument(label: String, button: Button) {
        if (auditionLoading === button) {
            cancelInstrumentPreparation()
            status.text = "Cancelling instrument preview..."
            return
        }
        if (auditionButton === button) {
            releasePlayback()
            status.text = "Instrument preview stopped."
            return
        }
        val uri = selected ?: return
        if (operationBusy()) {
            status.text = "Finish or cancel the current operation first."
            return
        }
        val target = InstrumentPreviewTarget.resolve(label)
        if (target == null) {
            status.text = "No individual separation model is available for $label."
            return
        }
        invalidateGroup()
        releasePlayback()
        val generation = importGeneration
        val epoch = detectionEpoch
        val cached=roformerCache
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        auditionCancel = cancel
        auditionLoading = button
        button.text = "Cancel"
        status.text = "Preparing "+InstrumentLabels.label(label)+" from separated stems..."
        auditionJob = launchTracked("Prepare instrument preview") {
            val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            try {
                val result = withContext(Dispatchers.IO) {
                    val output=cached?.takeIf { it.generation==generation && it.output.valid() }?.output
                        ?: error("Run Separate Stems Offline first.")
                    val baseName=InstrumentPreviewTarget.baseName(target)
                    val file=when {
                        target in output.drums -> output.drums.getValue(target)
                        target in setOf("ride","crash") && "cymbals" in output.drums -> output.drums.getValue("cymbals")
                        baseName!=null && baseName in output.base -> output.base.getValue(baseName)
                        target in output.other -> output.other.getValue(target)
                        target in FiveStemDrumEngine.names || target in Mdx23cDrumEngine.names -> error("Use Continue to Drums Separation (Optional) to create this stem.")
                        target in RoformerOnlyPipeline.otherTargets -> error("Use Continue to Other Separation (Optional) with this specialist selected.")
                        else -> error("No individual estimate for $label")
                    }
                    require(com.musicstudiopro.replacement.AlignedWav.valid(file,44100,output.frames))
                    AuditionResult(file,output)
                }
                if (cancel.get() || importGeneration != generation || detectionEpoch != epoch || auditionLoading !== button)
                    return@launchTracked
                auditionLoading = null
                auditionCancel = null
                auditionButton = button
                auditionScratch = null
                playingStem = true
                activeStem = result.file
                button.text = "Loading..."
                val next = MediaPlayer()
                player = next
                next.setDataSource(result.file.absolutePath)
                next.setOnPreparedListener {
                    if (player === it && auditionButton === button) {
                        playbackReady = true
                        if (autoStart) {
                            runCatching { it.start() }.onSuccess {
                                button.text = "Stop"
                                status.text = if(target in setOf("ride","crash") && "cymbals" in result.output.drums && target !in result.output.drums) "Playing combined Cymbals (Ride/Crash)" else "Playing isolated "+InstrumentLabels.label(label)
                            }.onFailure { releasePlayback(); status.text = "Instrument playback failed" }
                        } else releasePlayback()
                    }
                }
                next.setOnCompletionListener { if (player === it) releasePlayback() }
                next.setOnErrorListener { p, _, _ ->
                    if (player === p) { releasePlayback(); status.text = "Instrument playback failed" }
                    true
                }
                next.prepareAsync()
            } catch (e: Exception) {
                if (auditionButton === button) releasePlayback()
                if (importGeneration == generation && detectionEpoch == epoch)
                    status.text = if (cancel.get() || e is java.util.concurrent.CancellationException) "Instrument preview cancelled."
                        else e.message ?: "Instrument preview failed."
            } finally {
                if (auditionLoading === button) {
                    auditionLoading = null
                    button.text = "Play"
                    button.isEnabled = true
                }
                if (auditionCancel === cancel) auditionCancel = null
            }
        }
    }

    private fun preview() {
        val uri = selected ?: return
        try {
            invalidateGroup()
            if(playingStem || auditionLoading != null) releasePlayback()
            val existing = player
            if (existing != null) {
                if (existing.isPlaying) existing.pause() else existing.start()
                return
            }
            val next = MediaPlayer()
            player = next
            next.setDataSource(this, uri)
            play.isEnabled = false
            next.setOnPreparedListener { if (player === it) { playbackReady = true; play.isEnabled = true; if (autoStart) it.start() } }
            next.setOnErrorListener { _, _, _ ->
                player?.release()
                player = null
                play.isEnabled = true
                status.text = "Unable to play this audio."
                true
            }
            next.prepareAsync()
        } catch (e: Exception) {
            player?.release()
            player = null
            play.isEnabled = true
            status.text = e.message ?: "Playback failed."
        }
    }
    private fun inspectAudio() {
        val uri = selected ?: return
        if (operationBusy()) return
        val generation = importGeneration
        inspect.isEnabled = false
        inspectionJob = launchTracked("Inspect audio") {
            val report = withContext(Dispatchers.IO) {
                runCatching {
                    val metadata = MediaMetadataRetriever()
                    val duration = try {
                        metadata.setDataSource(this@MainActivity, uri)
                        metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    } finally { metadata.release() }
                    val analysis = MusicAnalysis()
                    val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                    var decodedFrames=0L
                    val decoded = AudioDecoder.decode(this@MainActivity, uri, {job?.isActive == false}) { pcm, rate, channels ->
                        analysis.accept(pcm, rate, channels)
                        decodedFrames+=pcm.size/channels
                        ProcessingProgress.report("Inspect audio",decodedFrames,(duration?.toLongOrNull() ?: 0L)*rate/1000)
                    }
                    ProcessingProgress.report("Finalizing BPM and key")
                    val music = analysis.finish()
                    val names = assets.list("models").orEmpty().sorted()
                    "Duration: " + (duration?.toLongOrNull()?.div(1000)?.toString() ?: "unknown") +
                        " seconds\nDecoded: " + decoded.sampleRate + " Hz, " + decoded.channels + " channels" +
                        "\nEstimated BPM: " + (music.bpm?.let { "%.1f".format(it) } ?: "uncertain") +
                        "\nEstimated key: " + (music.key ?: "uncertain") +
                        "\nPackaged models: " + names.joinToString(", ") +
                        "\nAsset presence does not establish inference compatibility."
                }.getOrElse { it.message ?: "Inspection failed." }
            }
            if (selected == uri && generation == importGeneration) {
                estimatedBpm = Regex("Estimated BPM: ([0-9]+(?:[.,][0-9]+)?)").find(report)?.groupValues?.get(1)?.replace(',','.')?.toDoubleOrNull()
                estimatedKey = Regex("Estimated key: ([^\\n]+)").find(report)?.groupValues?.get(1)?.takeUnless { it == "uncertain" }
                inspectionReport = report
                status.text = report
            }
            inspect.isEnabled = selected != null
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        pendingExport?.let { file ->
            outState.putString("export.path",file.absolutePath)
            outState.putLong("export.bytes",file.length())
            outState.putLong("export.modified",file.lastModified())
            outState.putString("export.source",pendingExportSource)
        }
        super.onSaveInstanceState(outState)
    }
    override fun onStart() {
        super.onStart()
        playbackHandler.removeCallbacks(playbackTick)
        playbackHandler.post(playbackTick)
    }
    override fun onStop() {
        // Screen-off pauses playback only, not the active processing coroutine.
        if (auditionButton != null && auditionLoading == null) releasePlayback()
        autoStart = false
        playbackHandler.removeCallbacks(playbackTick)
        runCatching { if (playbackReady && player?.isPlaying == true) player?.pause();livePlayer?.pause() }
        refreshStemControls()
        super.onStop()
    }
    override fun onTrimMemory(level:Int) {
        super.onTrimMemory(level)
        if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && level!=android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) SwSessionPool.clearOnWorker()
    }
    override fun onLowMemory() { super.onLowMemory();SwSessionPool.clearOnWorker() }
    override fun onDestroy() {
        if(isFinishing)com.musicstudiopro.replacement.InstrumentSynthesis.clearBrowserCache()
        projectGoogle=null;requestedProjectAccount=null
        separationCancelled?.set(true)
        playbackHandler.removeCallbacks(playbackTick)
        invalidateGroup()
        clearReplacement()
        releasePlayback()
        super.onDestroy()
    }
}
