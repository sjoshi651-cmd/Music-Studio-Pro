package com.musicstudiopro

import java.io.File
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
        val p = player ?: return
        if (!playingStem || !playbackReady) return
        runCatching {
            val duration = p.duration.coerceAtLeast(0)
            val position = p.currentPosition.coerceIn(0, duration)
            controls.seek.max = duration
            if (!draggingStem) {
                controls.seek.progress = position
                controls.time.text = clock(position) + " / " + clock(duration)
            }
            controls.toggle.text = if (p.isPlaying) "Pause" else "Play"
        }
    }
    private fun releasePlayback() {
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
        if (activeStem?.parentFile?.name == "stem-group-mixes") releasePlayback()
        groupPanel?.removeAllViews()
    }
    private fun targetFor(label: String, names: Set<String>): String? {
        val key = label.lowercase(java.util.Locale.ROOT).trim().replace(Regex("[ _]+"), "-")
        val aliases = mapOf("drum" to "drums", "drum-kit" to "drums", "bass-guitar" to "bass",
            "snare-drum" to "snare", "bass-drum" to "kick", "cymbal" to "cymbals", "synthesizer" to "synth")
        return names.firstOrNull { it.replace('_','-') == (aliases[key] ?: key) }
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
                .render(tracks,44100,frames,cancelled)
        } finally { dir.deleteRecursively() }
    }
    private fun addGroupPreview(files: Map<String, File>) {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val button = Button(this).apply { text = "Play selected instruments" }
        groupPanel = panel
        groupButton = button
        stems.addView(button)
        stems.addView(panel)
        button.setOnClickListener {
            if (operationBusy()) return@setOnClickListener
            val inputs = selectedStems.mapNotNull { files[it] }
            if (inputs.isEmpty()) { status.text = "Tick one or more stems first."; return@setOnClickListener }
            invalidateGroup()
            releasePlayback()
            val epoch = groupEpoch
            button.isEnabled = false
            status.text = "Preparing synchronized preview..."
            groupJob = lifecycleScope.launch {
                val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val result = withContext(Dispatchers.IO) { runCatching { renderGroup(inputs) { job?.isActive == false } } }
                if (epoch == groupEpoch) {
                    button.isEnabled = true
                    result.onSuccess { addStemPreview(it, panel, true); status.text = "Selected instruments ready" }
                        .onFailure { status.text = it.message ?: "Group preview failed" }
                }
            }
        }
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
    private lateinit var play: Button
    private lateinit var inspect: Button
    private lateinit var identify: Button
    private lateinit var separate: Button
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
    private lateinit var instruments: LinearLayout
    private val selectedInstruments = linkedSetOf<String>()
    private var advancedBusy=false
    private var inspectionJob: kotlinx.coroutines.Job? = null
    private fun inferenceBusy() = identificationJob?.isCompleted == false || inspectionJob?.isCompleted == false
    private var startupCleanupRunning = false
    private fun operationBusy() = startupCleanupRunning || separating || advancedBusy || pendingExport != null || inferenceBusy() || groupJob?.isCompleted == false || auditionJob?.isCompleted == false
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
        val labels=entries.map{it.target+" — "+if(it.sha in installed) "installed" else (it.bytes/1048576).toString()+" MiB"}.toTypedArray()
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
        lifecycleScope.launch{
            var completed=0
            try{
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val result=withContext(Dispatchers.IO){runCatching{
                    for((index,entry) in queue.withIndex()){
                        if(pause.get() || job?.isActive==false)throw ModelDownloadCatalog.Paused()
                        var last=-1
                        DriveRoformerDownloads.install(this@MainActivity,entry,token,{pause.get() || job?.isActive==false}){done,total->
                            val percent=(done*100/total).toInt()
                            if(percent!=last){last=percent;runOnUiThread{
                                if(dialog.isShowing && !pause.get()){
                                    bar.progress=percent
                                    message.text=(index+1).toString()+"/"+entries.size+" — "+entry.target+" — "+percent+"% ("+(done/1048576)+"/"+(total/1048576)+" MiB)"+if(percent==100) " — verifying / installing" else ""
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
                    lifecycleScope.launch{
                        try{
                            val result=withContext(Dispatchers.IO){runCatching{RoformerModelStore(this@MainActivity).install(model,uri,sha)}}
                            status.text=result.fold({"Installed "+it.target+"; select it in Advanced Model Manager."},{it.message ?: "Installation failed"})
                        }finally{advancedBusy=false;pendingRoformer=null;pendingManifest=null}
                    }
                }.show()
        }
    }
    private val drumPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null && !operationBusy()) lifecycleScope.launch {
            advancedBusy=true
            status.text="Verifying DrumSep model..."
            try {
                val result=withContext(Dispatchers.IO) { runCatching { ModelManager(this@MainActivity).importDrum(uri) } }
                status.text=result.fold({"DrumSep installed; experimental offline processing."},{it.message ?: "DrumSep installation failed"})
            } finally { advancedBusy=false }
        }
    }
    private val modelPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null && !operationBusy()) lifecycleScope.launch {
            advancedBusy=true
            status.text="Verifying optional AI model..."
            try {
                val result=withContext(Dispatchers.IO) { runCatching { ModelManager(this@MainActivity).importModel(uri) } }
                status.text=result.fold({ "Six-stem model installed. Processing remains offline." },{ it.message ?: "Model installation failed" })
            } finally { advancedBusy=false }
        }
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (operationBusy()) return@registerForActivityResult
            identificationJob?.cancel()
            detectionEpoch++
            invalidateGroup()
            clearReplacement()
            releasePlayback()
            importGeneration++
            estimatedBpm = null
            estimatedKey = null
            baseCache = null
            refinedCache = null
            runCatching { contentResolver.takePersistableUriPermission(uri,android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            selected = uri
            selectedStems.clear()
            stems.removeAllViews()
            separate.isEnabled = !separating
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
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching { com.musicstudiopro.replacement.TemporaryWorkspaces.cleanupAtProcessStartup(cacheDir,protectedExport) }
                }
            } finally { startupCleanupRunning = false }
        }
        val prefs=getSharedPreferences("advanced-models",MODE_PRIVATE)
        useDrum=prefs.getBoolean("drums",false)
        chosenRoformer.addAll(prefs.getStringSet("models",emptySet()).orEmpty())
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
            text = "4. Separate stems offline"
            isEnabled = false
            setOnClickListener { separateAudio() }
        }
        root.addView(separate)
        root.addView(Button(this).apply {
            text = "Cancel stem separation"
            setOnClickListener { separationCancelled?.let { it.set(true); status.text = "Cancelling separation at the next processing boundary..." } }
        })
        root.addView(Button(this).apply {
            text="AI Model Manager"
            setOnClickListener {
                if(operationBusy()){status.text="Wait for current processing.";return@setOnClickListener}
                val manager=ModelManager(this@MainActivity)
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Offline AI models")
                    .setMessage("Four-stem: bundled\nSix-stem: "+(if(manager.installed.isFile) "installed" else "optional, 258 MB")+"\nAdds guitar and piano. Download only; no song upload.")
                    .setPositiveButton("Download model") { _,_ ->
                        startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,Uri.parse(ModelManager.URL)))
                    }
                    .setNeutralButton("Import downloaded ONNX") { _,_ -> modelPicker.launch(arrayOf("*/*")) }
                    .setNegativeButton("Close",null).show()
            }
        })
        root.addView(Button(this).apply {
            text="Optional DrumSep model"
            setOnClickListener {
                val manager=ModelManager(this@MainActivity)
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("DrumSep experimental")
                    .setMessage(if(manager.drumInstalled.isFile) "Installed; offline drum refinement." else "168 MB; download and import to enable experimental drum refinement.")
                    .setPositiveButton("Download") { _,_ -> startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,Uri.parse(DrumSepEngine.URL))) }
                    .setNeutralButton("Import ONNX") { _,_ -> drumPicker.launch(arrayOf("*/*")) }
                    .setNegativeButton("Close",null).show()
            }
        })
        root.addView(Button(this).apply{
            text="Download AI models"
            setOnClickListener{showDownloadCatalog()}
        })
        root.addView(Button(this).apply{
            text="Advanced Model Manager"
            setOnClickListener{showAdvancedModels()}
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
    private fun showUsageGuide(){
        val guide=TextView(this).apply{
            textSize=16f
            setPadding(24,16,24,24)
            text=listOf(
                "First use",
                "1. Import audio: select a song from your phone. Use Play / pause original to listen.",
                "2. Inspect audio: check BPM and key.",
                "3. Identify instruments: wait for detection. Confidence scores are estimates.",
                "4. Separate stems: create separate tracks using the bundled four-stem model. Listen to each track below.",
                "Advanced separation (optional)",
                "5. Open Download AI models. Use Model storage to choose internal storage or SD card.",
                "6. Download HTDemucs 6-stem. Download DrumSep for individual drum separation.",
                "7. For BS-RoFormer, open Download AI models > Google Drive > Authorize / refresh. After authorization, reopen Google Drive > Browse / download models.",
                "8. Select models and tap Download selected, or Download all missing. To resume paused downloads, keep the same storage location.",
                "9. Open Advanced Model Manager, select installed models and tap Apply. DrumSep processes drums only; BS-RoFormer processes matching base stems. Avoid overlapping group and individual models.",
                "10. Run Step 4 again and wait for processing to finish.",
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
            actions.add(model.target to {store.copyToSelectedStorage(model.sha).file})
        }
        if(manager.installed.isFile)actions.add("HTDemucs 6-stem" to {manager.copyToSelectedStorage(false)})
        if(manager.drumInstalled.isFile)actions.add("DrumSep" to {manager.copyToSelectedStorage(true)})
        if(actions.isEmpty()){status.text="No installed optional AI models";return}
        val destination=if(store.preferSd()) "SD card" else "internal storage"
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Copy to "+destination)
            .setItems(actions.map{it.first}.toTypedArray()){_,index->
                if(operationBusy())return@setItems
                advancedBusy=true
                lifecycleScope.launch {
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
            val exists=if(e.id=="six")manager.installed.isFile else manager.drumInstalled.isFile
            e.title+" — "+if(exists)"installed (verify)" else "download, up to "+(e.limit/1000000)+" MB"
        }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Optional model downloads")
            .setItems(labels){_,i->
                val entry=entries[i]
                androidx.appcompat.app.AlertDialog.Builder(this).setTitle(entry.title)
                    .setMessage("Download model weights only over HTTPS. Audio stays on this device. Checksum and runtime compatibility are verified before installation.")
                    .setNegativeButton("Cancel",null).setPositiveButton("Download / verify"){_,_->downloadModel(entry)}.show()
            }.setNeutralButton("Model storage"){_,_->showModelStorage()}.setPositiveButton("Google Drive"){_,_->showDriveConnection()}.setNegativeButton("Close",null).show()
    }
    private fun downloadModel(entry:ModelDownloadCatalog.Entry){
        if(operationBusy())return
        advancedBusy=true
        val pause=java.util.concurrent.atomic.AtomicBoolean(false)
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(32,24,32,24)}
        val message=TextView(this).apply{text="Connecting / checking saved download..."}
        val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{max=100;isIndeterminate=true}
        layout.addView(message);layout.addView(bar)
        val dialog=androidx.appcompat.app.AlertDialog.Builder(this).setTitle(entry.title)
            .setView(layout).setCancelable(false).setNegativeButton("Pause",null).create()
        dialog.show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener{
            pause.set(true);message.text="Pausing...";it.isEnabled=false
        }
        lifecycleScope.launch{
            try{
                val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val result=withContext(Dispatchers.IO){runCatching{
                    var last=-1
                    ModelDownloadCatalog.install(this@MainActivity,entry,{pause.get() || job?.isActive==false}){done,total->
                        val percent=(done*100/total).toInt()
                        if(percent!=last){
                            last=percent
                            runOnUiThread{
                                if(dialog.isShowing && !pause.get()){
                                    bar.isIndeterminate=false;bar.progress=percent
                                    message.text=if(percent==100) "100% downloaded — verifying / installing..." else
                                        "Downloading: "+percent+"% ("+(done/1048576)+" / "+(total/1048576)+" MiB)"
                                }
                            }
                        }
                    }
                }}
                status.text=result.fold({entry.title+" installed and verified."},{it.message ?: "Download failed; retry to resume"})
                if(result.isFailure && !isFinishing){
                    dialog.dismiss()
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("Download incomplete").setMessage(status.text.toString()+"\nResume using the same storage location.")
                        .setPositiveButton("Resume"){_,_->downloadModel(entry)}
                        .setNegativeButton("Later",null).show()
                }
            }finally{advancedBusy=false;dialog.dismiss()}
        }
    }
    private fun showAdvancedModels(){
        if(operationBusy()){status.text="Wait for current processing.";return}
        val manager=ModelManager(this)
        val installed=RoformerModelStore(this).installed().sortedBy{it.target}
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(24,16,24,16)}
        layout.addView(TextView(this).apply{text="Six-stem: "+if(manager.installed.isFile) "installed" else "required for refinement"})
        val drum=CheckBox(this).apply{text="DrumSep — drums only";isEnabled=manager.drumInstalled.isFile;isChecked=useDrum && isEnabled}
        layout.addView(drum)
        layout.addView(TextView(this).apply{text="BS-RoFormer — routes to matching base stems. Overlapping targets and DrumSep conflicts are blocked. Runtime quality remains experimental."})
        val boxes=installed.map{m->
            CheckBox(this).apply{
                text=m.target+" ("+(m.file.length()/1048576)+" MiB)"
                isEnabled=m.target in AdvancedStemPipeline.allTargets
                isChecked=isEnabled && m.sha in chosenRoformer
                layout.addView(this)
            }
        }
        val allTargets=AdvancedStemPipeline.allTargets
        val missing=allTargets-installed.map{it.target}.toSet()
        layout.addView(TextView(this).apply{text="Not installed ("+missing.size+"): "+missing.sorted().joinToString(", ")})
        layout.addView(TextView(this).apply{text="Installed targets: "+installed.map{it.target}.distinct().size+"/53. Missing models remain optional; all catalog targets have parent routes; runtime parity remains pending."})
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Advanced offline models")
            .setView(ScrollView(this).apply{addView(layout)})
            .setNeutralButton("Import production model"){_,_->roformerPicker.launch(arrayOf("*/*"))}
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Apply",null).create().apply{
                setOnShowListener{
                    getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener{
                        val chosen=installed.filterIndexed{i,_->boxes[i].isChecked}
                        runCatching{
                            require(manager.installed.isFile || (!drum.isChecked && chosen.isEmpty())){"Install six-stem model first"}
                            AdvancedStemPipeline.validateTargets(chosen.map{it.target},drum.isChecked)
                        }.onSuccess{
                            useDrum=drum.isChecked
                            chosenRoformer.clear();chosenRoformer.addAll(chosen.map{it.sha})
                            getSharedPreferences("advanced-models",MODE_PRIVATE).edit().putBoolean("drums",useDrum).putStringSet("models",chosenRoformer.toSet()).apply()
                            status.text="Advanced selection saved: "+chosen.size+" specialist models."
                            dismiss()
                        }.onFailure{Toast.makeText(this@MainActivity,it.message ?: "Invalid selection",Toast.LENGTH_LONG).show()}
                    }
                }
                show()
            }
    }
    // Session-only cache: importing any audio invalidates it, even if the URI is unchanged.
    private var importGeneration = 0L
    private data class BaseCache(val generation: Long, val six: Boolean, val output: StemSeparator.Output)
    private data class RefinedCache(val generation: Long, val six: Boolean, val drum: Boolean,
        val models: Set<String>, val output: StemSeparator.Output)
    private var baseCache: BaseCache? = null
    private var refinedCache: RefinedCache? = null
    private fun validCached(output: StemSeparator.Output): Boolean =
        output.frames > 0 && output.files.isNotEmpty() &&
            output.files.values.all { com.musicstudiopro.replacement.AlignedWav.valid(it,44100,output.frames) }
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
        val protectedUris = listOfNotNull(selected,sourceUri?.let { Uri.parse(it) })
        pendingExport = null
        pendingExportSource = null
        exportGeneration = -1L
        if (uri == null || file == null || generation != importGeneration) return@registerForActivityResult
        if (uri in protectedUris || !file.isFile) {
            status.text = "Choose a new export document; original audio is protected."
            return@registerForActivityResult
        }
        advancedBusy = true
        lifecycleScope.launch {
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
        if (originals.isEmpty() || midi.isEmpty() || !midi.keys.all { it in originals }) return
        val frames = runCatching { com.musicstudiopro.replacement.AlignedWav.frames(originals.values.first()) }.getOrDefault(0L)
        if (frames <= 0 || originals.values.any { !com.musicstudiopro.replacement.AlignedWav.valid(it,44100,frames) }) {
            status.text = "Aligned original stems unavailable; separate the source again."
            return
        }
        clearReplacement()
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
                launchApprovedExport(file,replacementSourceUri ?: selected?.toString())
            },
            { tracks -> com.musicstudiopro.replacement.ReplacementRecovery(this).saveChoices(id,tracks) })
    }
    private fun reopenCompletedReplacement() {
        if (operationBusy()) return
        advancedBusy = true
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching { com.musicstudiopro.replacement.ReplacementRecovery(this@MainActivity).load() }
                }
            } finally { advancedBusy = false }
            result.onSuccess { saved ->
                invalidateGroup()
                releasePlayback()
                showReplacement(saved.originals,saved.midi,saved.id,saved.sourceUri)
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
            text = "5. Convert selected stems to MIDI"
            setOnClickListener {
                if (operationBusy() || midiJob?.isActive == true) return@setOnClickListener
                val chosen = selectedStems.mapNotNull { name -> files[name]?.let { name to it } }
                if (chosen.isEmpty()) { status.text = "Select one or more instrument stems first."; return@setOnClickListener }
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
                else "Clearing checkpoints does not remove MIDI files, original audio, stems or AI models.")
            .setNegativeButton("Close",null)
        if(!pending && checkpoints.isNotEmpty()) builder.setPositiveButton("Clear checkpoints") { _,_ ->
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
                clearReplacement()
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
                    adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, chosen.map { it.first })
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
                midiJob = lifecycleScope.launch {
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
                                    val notes = engine.transcribe(Uri.fromFile(file),{job?.isActive==false || paused.get()},File(directory,name+".pitch-checkpoint")) { samples ->
                                        runOnUiThread { if(importGeneration==generation) dialog.setMessage(
                                            "Instrument "+(index+1)+"/"+chosen.size+": "+name+" — "+(samples/BasicPitchEngine.RATE)+" seconds processed") }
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
                        if (result.isSuccess && !paused.get() && importGeneration == generation) {
                            val completed = chosen.associate { it.first to File(directory,it.first+".mid") }
                            if (completed.values.all { MidiWriter.isComplete(it) }) {
                                if (originals.isNotEmpty()) {
                                    runCatching {
                                        com.musicstudiopro.replacement.ReplacementRecovery(this@MainActivity)
                                            .complete(digest,originals,completed,sourceUri)
                                    }.onSuccess { showReplacement(originals,completed,digest,sourceUri) }
                                     .onFailure { status.text = it.message ?: "Unable to persist completed MIDI session" }
                                } else {
                                    recovery.edit().remove("pending").commit()
                                    status.text = "Legacy MIDI conversion completed; separate the original song again for full-track replacement."
                                }
                            } else status.text = "Incomplete MIDI output; resume saved conversion."
                        }
                    } finally {
                        dialog.dismiss()
                        advancedBusy = false
                    }
                }
    }
    private fun separateAudio() {
        val uri=selected ?: return
        if(operationBusy()) return
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        separationCancelled = cancel
        val instrumentSelection = selectedInstruments.toSet()
        val generation = importGeneration
        val previousBase = baseCache
        val previousRefined = refinedCache
        val configured = chosenRoformer.toSet()
        val configuredDrums = useDrum
        var completedBase: BaseCache? = null
        var completedRefined: RefinedCache? = null
        separating=true
        separate.isEnabled=false
        status.text="Separating audio offline..."
        lifecycleScope.launch {
            val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            val result=withContext(Dispatchers.IO) {
                runCatching {
                    val manager=ModelManager(this@MainActivity)
                    val model=manager.installed.takeIf { it.isFile }
                    if(model!=null) ModelManager.verifyDigest(model,ModelManager.SHA)
                    val six = model != null
                    val installed = RoformerModelStore(this@MainActivity).installed()
                    val eligible = AdvancedStemPipeline.allTargets
                    val targets = instrumentSelection.mapNotNull { targetFor(it, eligible) }.toSet()
                    val automatic = installed.filter { it.target in targets }.distinctBy { it.target }
                    // Explicitly enabled models remain enabled; selected instruments add compatible installed targets.
                    val models = installed.filter { it.sha in configured }.toMutableList()
                    require(models.size == configured.size) { "Selected model missing" }
                    for (candidate in automatic) {
                        if (models.any { it.target == candidate.target }) continue
                        if (runCatching { AdvancedStemPipeline.validateTargets(models.map { it.target } + candidate.target,configuredDrums) }.isSuccess)
                            models.add(candidate)
                    }
                    val drumTargets = setOf("kick","snare","cymbals","toms")
                    val drumsRequested = configuredDrums || (manager.drumInstalled.isFile &&
                        models.none { AdvancedStemPipeline.parentFor(it.target)=="drums" } &&
                        instrumentSelection.any { targetFor(it, drumTargets) != null })
                    AdvancedStemPipeline.validateTargets(models.map { it.target },drumsRequested)
                    val requested = models.map { it.sha }.toSet()
                    val base = previousBase?.takeIf { it.generation == generation && it.six == six && validCached(it.output) }?.output
                        ?: StemSeparator(this@MainActivity).separate(uri, File(filesDir,"stems/"+java.util.UUID.randomUUID()),
                            cancelled={job?.isActive==false || cancel.get()},progress={done,total ->
                                runOnUiThread { if(importGeneration==generation) status.text="Separating: "+(done*100/total)+"%" }
                            },optionalModel=model,sourceNames=if(six) ModelManager.sources else StemSeparator.names)
                    completedBase = BaseCache(generation,six,base)
                    val output = if(drumsRequested || requested.isNotEmpty()){
                        require(six){"Six-stem model required for advanced separation"}
                        val cached = previousRefined?.takeIf { it.generation == generation && it.six == six &&
                            it.drum == drumsRequested && it.models == requested && validCached(it.output) }
                        cached?.output ?: run {
                            val refined=AdvancedStemPipeline().refine(base.files,File(filesDir,"stems/refined-"+java.util.UUID.randomUUID()),
                                if(drumsRequested) manager.drumInstalled else null,models,cancelled={job?.isActive==false || cancel.get()},
                                progress={name,done,total->runOnUiThread{if(importGeneration==generation) status.text="Refining $name: $done/$total"}})
                            StemSeparator.Output(base.frames,refined.active)
                        }
                    } else base
                    if (cancel.get()) throw java.util.concurrent.CancellationException("Separation cancelled")
                    completedRefined = RefinedCache(generation,six,drumsRequested,requested,output)
                    output
                }
            }
            if(importGeneration==generation) {
                completedBase?.let { baseCache = it }
                completedRefined?.let { refinedCache = it }
                if (cancel.get()) status.text = "Separation cancelled. Previous completed stems are retained."
                else result.onSuccess { output ->
                    invalidateGroup()
                    clearReplacement()
                    if (playingStem) releasePlayback()
                    stems.removeAllViews()
                    selectedStems.clear()
                    val mapped = instrumentSelection.mapNotNull { label ->
                        targetFor(label, output.files.keys) ?: targetFor(label, AdvancedStemPipeline.allTargets)?.let { AdvancedStemPipeline.outputName(it) }?.takeIf { it in output.files }
                    }.toSet()
                    val missing = instrumentSelection.filter { targetFor(it, output.files.keys) == null }
                    selectedStems.addAll(mapped)
                    status.text = output.files.size.toString() + " stems ready. " + mapped.size + " selected from identification." +
                        (if (missing.isEmpty()) "" else "\nNo individual stem available: " + missing.joinToString())
                    addGroupPreview(output.files)
                    addMidiConversion(output.files)
                    for((name,file) in output.files) {
                        stems.addView(CheckBox(this@MainActivity).apply {
                            text=name
                            isChecked = name in selectedStems
                            setOnCheckedChangeListener { _,checked ->
                                invalidateGroup()
                                if(checked) selectedStems.add(name) else selectedStems.remove(name)
                            }
                        })
                        addStemPreview(file)
                    }
                }.onFailure { status.text=it.message ?: "Separation failed" }
            }
            separationCancelled = null
            separating=false
            separate.isEnabled=selected!=null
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
        identificationJob = lifecycleScope.launch {
            val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            val result=withContext(Dispatchers.IO) { runCatching { InstrumentDetector(this@MainActivity).detect(uri,{job?.isActive==false}) } }
            if(selected==uri && generation==importGeneration && epoch==detectionEpoch) {
                result.onSuccess { hits ->
                    instruments.removeAllViews()
                    status.text=if(hits.isEmpty()) "No confident instrument candidates." else "Select instrument candidates for separation and replacement. Scores are model estimates."
                    for ((label, evidence) in hits.groupBy { it.label }) {
                        val check = CheckBox(this@MainActivity).apply {
                            text=label+" — "+evidence.joinToString(" / ") { it.model.substringBefore(".onnx")+": "+(it.score*100).toInt()+"%" }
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
    private data class AuditionResult(val file: File, val scratch: File?, val base: BaseCache?)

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
        val previousBase = baseCache
        val previousRefined = refinedCache
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        auditionCancel = cancel
        auditionLoading = button
        button.text = "Cancel"
        status.text = "Preparing $label offline..."
        auditionJob = lifecycleScope.launch {
            val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            var ownedScratch: File? = null
            var newBase: BaseCache? = null
            try {
                val result = withContext(Dispatchers.IO) {
                    val cancelled = { cancel.get() || job?.isActive == false }
                    fun checkCancelled() {
                        if (cancelled()) throw java.util.concurrent.CancellationException("Preview cancelled")
                    }
                    fun progress(stage: String, done: Long, total: Long) {
                        runOnUiThread {
                            if (!cancel.get() && importGeneration == generation && detectionEpoch == epoch &&
                                auditionLoading === button)
                                status.text = "Preparing $label — $stage: $done/$total"
                        }
                    }
                    checkCancelled()
                    val cached = previousRefined?.takeIf { it.generation == generation && validCached(it.output) }?.output
                    val cachedName = cached?.let { InstrumentPreviewTarget.existingName(target, it.files.keys) }
                    if (cached != null && cachedName != null)
                        return@withContext AuditionResult(cached.files.getValue(cachedName), null, null)
                    val manager = ModelManager(this@MainActivity)
                    val baseName = InstrumentPreviewTarget.baseName(target)
                    val specialist = if (target == "cymbals" || baseName != null) null else
                        RoformerModelStore(this@MainActivity).installed().firstOrNull { it.target == target && !it.diagnostic }
                    val drumModel = if (target in DrumSepEngine.names && specialist == null && baseName == null)
                        manager.drumInstalled.takeIf { it.isFile } else null
                    require(baseName != null || specialist != null || drumModel != null) {
                        "Install the $target separation model in AI Model Manager to preview $label."
                    }
                    val sixModel = manager.installed.takeIf { it.isFile }
                    if (sixModel != null) ModelManager.verifyDigest(sixModel, ModelManager.SHA)
                    val six = sixModel != null
                    require(specialist == null || six) { "Install HTDemucs 6-stem in AI Model Manager first." }
                    require(baseName == null || baseName in (if (six) ModelManager.sources else StemSeparator.names)) {
                        "Install HTDemucs 6-stem in AI Model Manager to preview $label."
                    }
                    val base = previousBase?.takeIf { it.generation == generation && it.six == six && validCached(it.output) }?.output
                        ?: StemSeparator(this@MainActivity).separate(uri, File(filesDir, "stems/"+java.util.UUID.randomUUID()),
                            cancelled=cancelled, progress={ a,b -> progress("separation",a,b) },
                            optionalModel=sixModel, sourceNames=if(six) ModelManager.sources else StemSeparator.names)
                            .also { newBase = BaseCache(generation,six,it) }
                    checkCancelled()
                    val file = if (baseName != null) base.files.getValue(baseName) else {
                        val dir = File(cacheDir, "instrument-preview-"+java.util.UUID.randomUUID())
                        check(dir.mkdirs())
                        ownedScratch = dir
                        if (specialist != null) {
                            val parent = AdvancedStemPipeline.parentFor(target)
                            File(dir, "isolated.wav").also { out ->
                                RoformerEngine().separate(specialist,base.files.getValue(parent),out,cancelled=cancelled,
                                    progress={ a,b -> progress("refinement",a,b) })
                            }
                        } else {
                            DrumSepEngine().separate(requireNotNull(drumModel),base.files.getValue("drums"),File(dir,"drums"),
                                cancelled=cancelled,progress={ a,b -> progress("drum separation",a,b) }).getValue(target)
                        }
                    }
                    checkCancelled()
                    require(com.musicstudiopro.replacement.AlignedWav.valid(file,44100,base.frames)) { "Invalid instrument preview" }
                    AuditionResult(file,ownedScratch,newBase)
                }
                if (cancel.get() || importGeneration != generation || detectionEpoch != epoch || auditionLoading !== button)
                    return@launch
                result.base?.let { baseCache = it; newBase = null }
                auditionLoading = null
                auditionCancel = null
                auditionButton = button
                auditionScratch = result.scratch
                ownedScratch = null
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
                                status.text = "Playing isolated $label"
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
                ownedScratch?.deleteRecursively()
                // Only unpublished, newly generated base outputs belong to this job.
                newBase?.output?.files?.values?.firstOrNull()?.parentFile?.deleteRecursively()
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
        inspectionJob = lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                runCatching {
                    val metadata = MediaMetadataRetriever()
                    val duration = try {
                        metadata.setDataSource(this@MainActivity, uri)
                        metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    } finally { metadata.release() }
                    val analysis = MusicAnalysis()
                    val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                    val decoded = AudioDecoder.decode(this@MainActivity, uri, {job?.isActive == false}) { pcm, rate, channels -> analysis.accept(pcm, rate, channels) }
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
        if (groupJob?.isActive == true) invalidateGroup()
        if (auditionButton != null || auditionLoading != null) releasePlayback()
        autoStart = false
        playbackHandler.removeCallbacks(playbackTick)
        runCatching { if (playbackReady && player?.isPlaying == true) player?.pause() }
        refreshStemControls()
        super.onStop()
    }
    override fun onDestroy() {
        playbackHandler.removeCallbacks(playbackTick)
        invalidateGroup()
        clearReplacement()
        releasePlayback()
        super.onDestroy()
    }
}
