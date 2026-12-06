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
    private var pendingWavExport: File? = null
    private val createWavDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val source = pendingWavExport
        pendingWavExport = null
        if (source == null) {
            if (uri != null) status.text = "Export source unavailable. Render and confirm again."
        } else if (uri == null) {
            com.musicstudiopro.replacement.PreviewFileOwnership.release(source)
            status.text = "Export cancelled. Confirmed mix unchanged."
        } else {
            wavExportInProgress = true
            lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    status.text = "Saving and verifying final WAV..."
                    val result = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        runCatching {
                            com.musicstudiopro.replacement.VerifiedWavExport.copy(applicationContext.contentResolver,source,uri)
                        }
                    }
                    if (!isDestroyed) status.text = result.fold({ "Final WAV saved and verified successfully" }, { "WAV export failed: "+it.message })
                } finally {
                    com.musicstudiopro.replacement.PreviewFileOwnership.release(source)
                    wavExportInProgress = false
                }
            }
        }
    }
    private fun exportConfirmedWav(file: File) {
        check(pendingWavExport == null && !wavExportInProgress) { "An export is already pending or running" }
        com.musicstudiopro.replacement.ExportWavValidation.validate(file)
        com.musicstudiopro.replacement.PreviewFileOwnership.retain(file)
        pendingWavExport = file
        try {
            createWavDocument.launch("Music-Studio-Pro-"+System.currentTimeMillis()+".wav")
        } catch (e: Exception) {
            pendingWavExport = null
            com.musicstudiopro.replacement.PreviewFileOwnership.release(file)
            throw e
        }
    }
    companion object {
        private var wavExportInProgress = false
    }
    private var player: MediaPlayer? = null
    private var playingStem = false
    private var activeStem: File? = null
    private var playbackReady = false
    private var autoStart = true
    private var draggingStem = false
    private var stemControls: StemControls? = null
    private val playbackHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private data class StemControls(val toggle: Button, val seek: SeekBar, val time: TextView,
        val back: Button, val forward: Button)
    private val playbackTick = object : Runnable {
        override fun run() {
            refreshStemControls()
            playbackHandler.postDelayed(this, 250)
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
        val previous = player
        player = null
        runCatching { previous?.release() }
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
        groupJob = null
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
            val frames = (inputs.first().length() - 44) / 4
            require(frames > 0)
            val tracks = inputs.mapIndexed { index, source ->
                require(source.length() == 44 + frames * 4)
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
    private fun addStemPreview(file: File, parent: LinearLayout = stems, startNow: Boolean = false) {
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
            if (activeStem == file && player != null) {
                if (playbackReady) runCatching {
                    val p = player ?: return@runCatching
                    if (p.isPlaying) p.pause() else {
                        if (p.currentPosition >= p.duration) p.seekTo(0)
                        com.musicstudiopro.replacement.PreviewPlayer.pauseActive()
                        p.start()
                    }
                    refreshStemControls()
                }.onFailure { releasePlayback(); status.text = it.message ?: "Playback failed" }
            } else {
                if (parent === stems) invalidateGroup()
                releasePlayback()
                playingStem = true
                activeStem = file
                stemControls = controls
                toggle.text = "Loading..."
                toggle.isEnabled = false
                runCatching {
                    val next = MediaPlayer()
                    player = next
                    next.setDataSource(file.absolutePath)
                    next.setOnPreparedListener {
                        if (player === it) {
                            playbackReady = true
                            toggle.isEnabled = true
                            seek.isEnabled = true
                            back.isEnabled = true
                            forward.isEnabled = true
                            if (autoStart) { com.musicstudiopro.replacement.PreviewPlayer.pauseActive(); it.start() }
                            refreshStemControls()
                        }
                    }
                    next.setOnCompletionListener { if (player === it) refreshStemControls() }
                    next.setOnErrorListener { p, _, _ ->
                        if (player === p) { releasePlayback(); status.text = "Stem preview failed" }
                        true
                    }
                    next.prepareAsync()
                }.onFailure { releasePlayback(); status.text = it.message ?: "Stem preview failed" }
            }
        }
        back.setOnClickListener { if (activeStem == file && playbackReady) player?.let { seekStem(it.currentPosition - 10000) } }
        forward.setOnClickListener { if (activeStem == file && playbackReady) player?.let { seekStem(it.currentPosition + 10000) } }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { if (activeStem == file) draggingStem = true }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && activeStem == file) {
                    time.text = clock(progress) + " / " + clock(bar.max)
                    if (!draggingStem) seekStem(progress)
                }
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (activeStem == file) { draggingStem = false; seekStem(bar.progress) }
            }
        })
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
    private val selectedStems = linkedSetOf<String>()
    private lateinit var instruments: LinearLayout
    private val selectedInstruments = linkedSetOf<String>()
    private var advancedBusy=false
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
        if(separating || advancedBusy)return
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
        if(separating || advancedBusy)return
        val entries=runCatching{savedDriveEntries()}.getOrElse{status.text="Private catalog unavailable";return}
        if(entries.isEmpty()){showDriveModels();return}
        val token=driveToken
        if(token.isNullOrBlank()){authorizeDrive();return}
        downloadDriveModels(entries,token)
    }
    private fun showDriveModels(){
        if(separating || advancedBusy)return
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
        if(separating || advancedBusy || entries.isEmpty())return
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
        if(separating || advancedBusy)return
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
        if(uri!=null && !separating && !advancedBusy) lifecycleScope.launch {
            advancedBusy=true
            status.text="Verifying DrumSep model..."
            val result=withContext(Dispatchers.IO) { runCatching { ModelManager(this@MainActivity).importDrum(uri) } }
            status.text=result.fold({"DrumSep installed; experimental offline processing."},{it.message ?: "DrumSep installation failed"})
            advancedBusy=false
        }
    }
    private val modelPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null && !separating && !advancedBusy) lifecycleScope.launch {
            advancedBusy=true
            status.text="Verifying optional AI model..."
            val result=withContext(Dispatchers.IO) { runCatching { ModelManager(this@MainActivity).importModel(uri) } }
            status.text=result.fold({ "Six-stem model installed. Processing remains offline." },{ it.message ?: "Model installation failed" })
            advancedBusy=false
        }
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            invalidateGroup()
            releasePlayback()
            importGeneration++
            estimatedBpm = null
            estimatedKey = null
            baseCache = null
            refinedCache = null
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
        pendingWavExport = savedInstanceState?.getString("pending-wav-export")?.let { name ->
            if (name.startsWith("preview-") && name.endsWith(".wav") && File(name).name == name) {
                File(cacheDir, name).takeIf { it.isFile }?.also {
                    com.musicstudiopro.replacement.PreviewFileOwnership.restoreExport(it)
                }
            } else null
        }
        runCatching { com.musicstudiopro.replacement.OrphanPreviewCleanup.once(cacheDir, pendingWavExport) }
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
            setOnClickListener { picker.launch(arrayOf("audio/*")) }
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
        instruments = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(instruments)
        separate = Button(this).apply {
            text = "4. Separate stems offline"
            isEnabled = false
            setOnClickListener { separateAudio() }
        }
        root.addView(separate)
        root.addView(Button(this).apply {
            text="AI Model Manager"
            setOnClickListener {
                if(separating || advancedBusy){status.text="Wait for current processing.";return@setOnClickListener}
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
            text = "MIDI checkpoint storage"
            setOnClickListener { showMidiCheckpointStorage() }
        })
        root.addView(Button(this).apply {
            text = "Instrument Library"
            setOnClickListener { startActivity(android.content.Intent(this@MainActivity, com.musicstudiopro.soundpacks.SoundStoreActivity::class.java)) }
        })
        root.addView(TextView(this).apply {
            text = "Development build: instrument identification is experimental; stem separation is experimental; replacement selection is experimental; rendering is not yet enabled."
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
                "9. Open Advanced Model Manager, select installed models and tap Apply. DrumSep processes drums only; BS-RoFormer processes the other stem only. Avoid overlapping group and individual models.",
                "10. Run Step 4 again and wait for processing to finish.",
                "Instrument Library: import or download SF2 soundpacks.",
                "Internet is needed only for optional downloads. Audio processing stays offline.",
                "Instrument selection is available after separation; replacement rendering and final export are not yet available."
            ).joinToString("\n\n")
        }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Music Studio Pro — Step-by-step guide")
            .setView(ScrollView(this).apply{addView(guide)})
            .setPositiveButton("Close",null).show()
    }
    private fun showModelStorage(){
        if(separating || advancedBusy){status.text="Wait for current processing.";return}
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
        if(separating || advancedBusy)return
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
                if(separating || advancedBusy)return@setItems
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
        if(separating || advancedBusy){status.text="Wait for current processing.";return}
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
        if(separating || advancedBusy)return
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
        if(separating || advancedBusy){status.text="Wait for current processing.";return}
        val manager=ModelManager(this)
        val installed=RoformerModelStore(this).installed().sortedBy{it.target}
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(24,16,24,16)}
        layout.addView(TextView(this).apply{text="Six-stem: "+if(manager.installed.isFile) "installed" else "required for refinement"})
        val drum=CheckBox(this).apply{text="DrumSep — drums only";isEnabled=manager.drumInstalled.isFile;isChecked=useDrum && isEnabled}
        layout.addView(drum)
        layout.addView(TextView(this).apply{text="BS-RoFormer — other stem only. Select verified installed models. Group and individual overlaps are blocked. Runtime quality remains experimental."})
        val boxes=installed.map{m->
            CheckBox(this).apply{
                text=m.target+" ("+(m.file.length()/1048576)+" MiB)"
                isEnabled=m.target in AdvancedStemPipeline.individualOther || m.target in AdvancedStemPipeline.groupOther
                isChecked=isEnabled && m.sha in chosenRoformer
                layout.addView(this)
            }
        }
        val allTargets=AdvancedStemPipeline.individualOther+AdvancedStemPipeline.groupOther+setOf("acoustic-guitar","back-vocal","bass","digital-piano","drums","electric-guitar","guitar","hh","kick","lead-vocal","piano","snare","toms","vocal")
        val missing=allTargets-installed.map{it.target}.toSet()
        layout.addView(TextView(this).apply{text="Not installed ("+missing.size+"): "+missing.sorted().joinToString(", ")})
        layout.addView(TextView(this).apply{text="Installed targets: "+installed.map{it.target}.distinct().size+"/53. Missing models remain optional; direct-stem and drum-family models are preserved but not used on other."})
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
                            AdvancedStemPipeline.validateTargets(chosen.map{it.target})
                        }.onSuccess{
                            useDrum=drum.isChecked
                            chosenRoformer.clear();chosenRoformer.addAll(chosen.map{it.sha})
                            getSharedPreferences("advanced-models",MODE_PRIVATE).edit().putBoolean("drums",useDrum).putStringSet("models",chosenRoformer.toSet()).apply()
                            status.text="Advanced selection saved: "+chosen.size+" other models."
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
            output.files.values.all { it.isFile && it.length() == 44 + output.frames * 4 }
    private var midiJob: kotlinx.coroutines.Job? = null
    private var estimatedBpm: Double? = null
    private var estimatedKey: String? = null
    private fun addReplacementSelection(files: Map<String, File>) {
        val session = com.musicstudiopro.replacement.ReplacementSession(files.keys.sorted())
        val generation = importGeneration
        val historyStore = com.musicstudiopro.replacement.ReplacementHistoryStore(File(filesDir, "replacement-history"))
        var historyKey: String? = null
        var playbackPanel: com.musicstudiopro.replacement.FullMixPlaybackPanel? = null
        var bollywoodView: LinearLayout? = null
        var bollywoodJob: kotlinx.coroutines.Job? = null
        var bollywoodRenderJob: kotlinx.coroutines.Job? = null
        var bollywoodSaveJob: kotlinx.coroutines.Job? = null
        var bollywoodPreview: com.musicstudiopro.bollywood.BollywoodPreviewPanel? = null
        fun closeBollywood() {
            bollywoodJob?.cancel()
            bollywoodRenderJob?.cancel()
            bollywoodPreview?.close(); bollywoodPreview = null
            bollywoodView?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
            bollywoodView = null
        }
        var saveJob: kotlinx.coroutines.Job? = null
        fun persist() {
            val key = historyKey ?: return
            val snapshot = session.history()
            val previous = saveJob
            saveJob = lifecycleScope.launch {
                previous?.join()
                val result = withContext(Dispatchers.IO) {
                    runCatching { historyStore.save(key, snapshot) }
                }
                result.onFailure { status.text = "Replacement history save failed: " + it.message }
            }
        }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val open = Button(this).apply { text = "6. Select replacement instruments" }
        panel.addView(open)
        stems.addView(panel)
        panel.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) {}
            override fun onViewDetachedFromWindow(v: android.view.View) {
                closeBollywood()
                playbackPanel?.close()
                playbackPanel = null
            }
        })
        open.setOnClickListener {
            if (separating || advancedBusy || generation != importGeneration) return@setOnClickListener
            open.isEnabled = false
            lifecycleScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val fonts = com.musicstudiopro.replacement.InstrumentSynthesis(this@MainActivity).soundFonts()
                            val digest = java.security.MessageDigest.getInstance("SHA-256")
                            for ((name, file) in files.toSortedMap()) {
                                val label = name.toByteArray(Charsets.UTF_8)
                                digest.update(java.nio.ByteBuffer.allocate(4).putInt(label.size).array())
                                digest.update(label)
                                digest.update(java.nio.ByteBuffer.allocate(8).putLong(file.length()).array())
                                file.inputStream().buffered().use { input ->
                                    val buffer = ByteArray(65536)
                                    while (true) {
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        digest.update(buffer, 0, n)
                                    }
                                }
                            }
                            val key = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                            Triple(com.musicstudiopro.replacement.ReplacementPresetCatalog.discover(fonts),
                                key, runCatching { historyStore.load(key) })
                        }
                    }
                    if (generation != importGeneration || !panel.isAttachedToWindow) return@launch
                    result.onSuccess { (catalog, key, saved) ->
                        if (historyKey == null) {
                            saved.fold({ history ->
                                if (history != null) runCatching { session.restoreHistory(history) }.onFailure {
                                    android.widget.Toast.makeText(this@MainActivity, "Saved selection history could not be restored", android.widget.Toast.LENGTH_LONG).show()
                                }
                            }, {
                                android.widget.Toast.makeText(this@MainActivity, "Saved selection history is unreadable", android.widget.Toast.LENGTH_LONG).show()
                            })
                            historyKey = key
                        }
                        val controller = com.musicstudiopro.replacement.ReplacementSelectionController(session, catalog)
                        closeBollywood()
                        playbackPanel?.close()
                        playbackPanel = null
                        while (panel.childCount > 1) panel.removeViewAt(1)
                        val summary = TextView(this@MainActivity)
                        panel.addView(summary)
                        fun refresh() {
                            closeBollywood()
                            playbackPanel?.let { it.close(); panel.removeView(it.view) }; playbackPanel = null
                            summary.text = session.snapshot().joinToString("\n") { track ->
                                val label = track.instrument?.let { instrument ->
                                    runCatching { controller.resolve(instrument).preset.name }.getOrDefault("Unavailable preset")
                                } ?: "Original"
                                track.id + ": " + label
                            }
                        }
                        for (name in files.keys.sorted()) {
                            panel.addView(Button(this@MainActivity).apply {
                                text = "Choose: " + name
                                setOnClickListener {
                                    val percussion = com.musicstudiopro.replacement.PercussionTargets.choices(name).isNotEmpty()
                                    controller.show(this@MainActivity, name, percussion) { refresh(); persist() }
                                }
                            })
                        }
                        panel.addView(Button(this@MainActivity).apply {
                            text = "Undo selection"
                            setOnClickListener { controller.undo(); refresh(); persist() }
                        })
                        panel.addView(Button(this@MainActivity).apply {
                            text = "Redo selection"
                            setOnClickListener { controller.redo(); refresh(); persist() }
                        })
                        panel.addView(Button(this@MainActivity).apply {
                            text = "7. Render full A/B preview"
                            setOnClickListener {
                                if (advancedBusy || separating || generation != importGeneration) return@setOnClickListener
                                closeBollywood()
                                playbackPanel?.let { it.close(); panel.removeView(it.view) }; playbackPanel = null
                                val frames = (files.values.first().length()-44)/4
                                val preview = com.musicstudiopro.replacement.FullMixPreview(session, frames*1000/44100)
                                val request = preview.request()
                                val choices = runCatching { request.tracks.mapNotNull { t ->
                                    t.instrument?.let { t.id to controller.resolve(it) }
                                }.toMap() }.getOrElse { status.text = it.message; return@setOnClickListener }
                                val bpm = estimatedBpm ?: 120.0
                                val key = estimatedKey
                                advancedBusy = true
                                lifecycleScope.launch {
                                    try {
                                        val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                                        val result = withContext(Dispatchers.IO) {
                                            runCatching {
                                                val midi = mutableMapOf<String, File>()
                                                val notes = mutableMapOf<String, Int>()
                                                for ((name, choice) in choices) {
                                                    val source = files.getValue(name)
                                                    if (choice.preset.bank == 128) {
                                                        notes[name] = com.musicstudiopro.replacement.PercussionTargets.choices(name).first().note
                                                    } else {
                                                        val existing = completedBatchMidi(files, name, bpm, key)
                                                        if (existing != null) {
                                                            midi[name] = existing
                                                            continue
                                                        }
                                                        val identity = listOf(name, source.absolutePath, source.length(), source.lastModified(), bpm, key, "v2").joinToString("|")
                                                        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
                                                        val dir = File(filesDir, "replacement-midi/"+hash)
                                                        check(dir.isDirectory || dir.mkdirs())
                                                        val dest = File(dir, "track.mid")
                                                        if (!MidiCacheValidation.complete(dest)) {
                                                            if (dest.exists()) check(dest.delete())
                                                            val transcription = BasicPitchEngine(this@MainActivity).transcribe(Uri.fromFile(source), {job?.isActive==false}, File(dir,"pitch-checkpoint")) {}
                                                            MidiWriter.write(transcription, dest, bpm, key)
                                                        }
                                                        midi[name] = dest
                                                    }
                                                }
                                                com.musicstudiopro.replacement.ReplacementPreviewRenderer(this@MainActivity).render(files, request, choices, midi, notes, {job?.isActive==false}) { p ->
                                                    runOnUiThread { if(generation == importGeneration) status.text = "Rendering preview: "+(p*100).toInt()+"%" }
                                                }
                                            }
                                        }
                                        if (generation != importGeneration || !panel.isAttachedToWindow) {
                                            result.getOrNull()?.let { it.original.delete(); it.modified.delete() }
                                            return@launch
                                        }
                                        result.onSuccess { audio ->
                                            runCatching {
                                                releasePlayback()
                                                val controls = com.musicstudiopro.replacement.FullMixPlaybackPanel(this@MainActivity, preview, request, audio, { persist() }, { file ->
                                                    exportConfirmedWav(file)
                                                }, { releasePlayback() }, { file ->
                                                    if (!advancedBusy && !separating && generation == importGeneration) {
                                                        closeBollywood()
                                                        val host = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                                                        bollywoodView = host
                                                        panel.addView(host)
                                                        val cancel = Button(this@MainActivity).apply {
                                                            text = "Cancel loading Bollywood sounds"
                                                            setOnClickListener { closeBollywood(); status.text = "Bollywood loading cancelled. Replacement is safe." }
                                                        }
                                                        host.addView(cancel)
                                                        bollywoodJob = lifecycleScope.launch {
                                                            try {
                                                                bollywoodSaveJob?.join()
                                                                val recoveryJob = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                                                                val entries = withContext(Dispatchers.IO) {
                                                                    val fonts = com.musicstudiopro.replacement.InstrumentSynthesis(this@MainActivity).soundFonts()
                                                                    com.musicstudiopro.bollywood.BollywoodSoundCatalog.discover(fonts) { recoveryJob?.isActive == false }
                                                                }
                                                                if (bollywoodView !== host || generation != importGeneration || !host.isAttachedToWindow) return@launch
                                                                val layerSession = com.musicstudiopro.bollywood.BollywoodLayerSession(audio.frames*1000/44100)
                                                                val store = com.musicstudiopro.bollywood.BollywoodHistoryStore(File(filesDir,"bollywood-history"))
                                                                com.musicstudiopro.replacement.PreviewFileOwnership.retain(file)
                                                                val recovery = try {
                                                                    withContext(Dispatchers.IO) {
                                                                        val md = java.security.MessageDigest.getInstance("SHA-256")
                                                                        file.inputStream().buffered().use { input ->
                                                                            val bytes = ByteArray(65536)
                                                                            while (true) {
                                                                                if (recoveryJob?.isActive == false) throw kotlinx.coroutines.CancellationException()
                                                                                val n = input.read(bytes)
                                                                                if (n < 0) break
                                                                                md.update(bytes,0,n)
                                                                            }
                                                                        }
                                                                        val key = md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                                                                        key to runCatching { store.load(key) }
                                                                    }
                                                                } finally { com.musicstudiopro.replacement.PreviewFileOwnership.release(file) }
                                                                if (bollywoodView !== host || generation != importGeneration || !host.isAttachedToWindow) return@launch
                                                                recovery.second.fold({ saved ->
                                                                    if (saved != null) runCatching { layerSession.restore(saved) }.onFailure {
                                                                        status.text = "Saved Bollywood settings invalid"
                                                                    }
                                                                }, { status.text = "Saved Bollywood settings unreadable" })
                                                                val editor = com.musicstudiopro.bollywood.BollywoodLayerPanel(this@MainActivity, layerSession, entries, estimatedBpm,
                                                                    {
                                                                        bollywoodRenderJob?.cancel()
                                                                        bollywoodPreview?.let { it.close(); host.removeView(it.view) }
                                                                        bollywoodPreview = null
                                                                        status.text = "Bollywood layers changed"
                                                                        val snapshot = layerSession.history()
                                                                        val previous = bollywoodSaveJob
                                                                        bollywoodSaveJob = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                                                            val saved = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                                                                previous?.join()
                                                                                runCatching { store.save(recovery.first,snapshot) }
                                                                            }
                                                                            if (bollywoodView === host && generation == importGeneration) {
                                                                                saved.onFailure { status.text = "Bollywood history save failed: " + it.message }
                                                                            }
                                                                        }
                                                                    },
                                                                    { revision, sounds ->
                                                                        if (!advancedBusy && !separating && bollywoodView === host && entries.isNotEmpty()) {
                                                                            bollywoodPreview?.let { it.close(); host.removeView(it.view) }
                                                                            bollywoodPreview = null
                                                                            advancedBusy = true
                                                                            cancel.text = "Cancel Bollywood render"
                                                                            cancel.isEnabled = true
                                                                            cancel.setOnClickListener { bollywoodRenderJob?.cancel(); cancel.isEnabled = false; status.text = "Cancelling Bollywood render..." }
                                                                            bollywoodRenderJob = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                                                                var accepted = false
                                                                                var owned = false
                                                                                var pending: File? = null
                                                                                try {
                                                                                    val dest = File.createTempFile("preview-", ".wav", cacheDir)
                                                                                    pending = dest
                                                                                    check(dest.delete()) { "Cannot prepare preview storage" }
                                                                                    com.musicstudiopro.replacement.PreviewFileOwnership.retain(file)
                                                                                    owned = true
                                                                                    val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                                                                                    status.text = "Rendering Bollywood mix..."
                                                                                    withContext(Dispatchers.IO) {
                                                                                        com.musicstudiopro.bollywood.BollywoodAudioRenderer().render(file, entries.first().file, sounds, dest) { job?.isActive == false }
                                                                                    }
                                                                                    if (bollywoodView === host && host.isAttachedToWindow && generation == importGeneration && layerSession.revision == revision) {
                                                                                        releasePlayback()
                                                                                        val controls = com.musicstudiopro.bollywood.BollywoodPreviewPanel(this@MainActivity, file, dest,
                                                                                            { bollywoodView === host && generation == importGeneration && layerSession.revision == revision },
                                                                                            { exportConfirmedWav(it) }, { releasePlayback() })
                                                                                        host.addView(controls.view)
                                                                                        bollywoodPreview = controls
                                                                                        accepted = true
                                                                                        status.text = "Bollywood A/B preview ready"
                                                                                    }
                                                                                } catch (e: kotlinx.coroutines.CancellationException) {
                                                                                    if (bollywoodView === host && generation == importGeneration) status.text = "Bollywood render cancelled. Settings retained."
                                                                                    throw e
                                                                                } catch (e: Exception) {
                                                                                    if (bollywoodView === host && generation == importGeneration) status.text = (e.message ?: "Bollywood render failed") + ". Edit settings and retry, or skip."
                                                                                } catch (e: OutOfMemoryError) {
                                                                                    if (bollywoodView === host && generation == importGeneration) status.text = "Not enough memory. Shorten layers or skip Bollywood sounds."
                                                                                } finally {
                                                                                    if (!accepted) pending?.delete()
                                                                                    if (owned) com.musicstudiopro.replacement.PreviewFileOwnership.release(file)
                                                                                    advancedBusy = false
                                                                                    cancel.isEnabled = false
                                                                                }
                                                                            }
                                                                        } else if (bollywoodView === host) {
                                                                            status.text = if (entries.isEmpty()) "Verified SSCANINDIA SoundFont unavailable. Import it or skip." else "Another operation is running. Retry when it finishes."
                                                                        }
                                                                    },
                                                                    { closeBollywood(); status.text = "Bollywood skipped. Export confirmed replacement." })
                                                                cancel.isEnabled = false
                                                                host.addView(editor.view)
                                                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                                            catch (e: Exception) {
                                                                if (bollywoodView === host && generation == importGeneration) {
                                                                    closeBollywood()
                                                                    status.text = (e.message ?: "Bollywood catalog failed") + ". Reopen the editor to retry or export replacement."
                                                                }
                                                            } catch (e: OutOfMemoryError) {
                                                                if (bollywoodView === host && generation == importGeneration) {
                                                                    closeBollywood()
                                                                    status.text = "Not enough memory to open Bollywood sounds. Replacement is safe."
                                                                }
                                                            }
                                                        }
                                                    }
                                                })
                                                playbackPanel = controls
                                                panel.addView(controls.view)
                                                status.text = "A/B preview ready"
                                            }.onFailure { audio.original.delete(); audio.modified.delete(); status.text = it.message ?: "Preview expired" }
                                        }.onFailure { status.text = it.message ?: "Rendering failed" }
                                    } finally { advancedBusy = false }
                                }
                            }
                        })
                        refresh()
                        status.text = if (catalog.entries.isEmpty()) "Import an SF2 sound pack first."
                            else "Replacement selection ready. Choose instruments and render Step 7."
                    }.onFailure { status.text = it.message ?: "Preset discovery failed" }
                } finally { open.isEnabled = true }
            }
        }
    }
    private fun addMidiConversion(files: Map<String, File>) {
        stems.addView(Button(this).apply {
            text = "5. Convert selected stems to MIDI"
            setOnClickListener {
                if (separating || advancedBusy || midiJob?.isActive == true) return@setOnClickListener
                val chosen = selectedStems.mapNotNull { name -> files[name]?.let { name to it } }
                if (chosen.isEmpty()) { status.text = "Select one or more instrument stems first."; return@setOnClickListener }
                startMidiBatch(chosen,estimatedBpm ?: 120.0,estimatedKey)
            }
        })
    }
    private fun showMidiCheckpointStorage() {
        if (advancedBusy || separating || midiJob?.isActive == true) {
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
            if (advancedBusy || separating || midiJob?.isActive == true ||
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
        if (separating || advancedBusy || midiJob?.isActive == true) return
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
            startMidiBatch(chosen,obj.getDouble("bpm"),obj.optString("key").takeIf{it.isNotEmpty()})
        } catch (e: Exception) { status.text=e.message ?: "Cannot recover MIDI session" }
    }
    // Match the exact legacy Step 5 batch identity for any subset of current stems.
    private fun completedBatchMidi(files: Map<String, File>, name: String, bpm: Double, key: String?): File? {
        val root = File(filesDir, "midi")
        val entries = files.toSortedMap().entries.toList()
        val target = entries.indexOfFirst { it.key == name }
        if (target < 0) return null
        val directories = root.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.toHashSet()
        if (directories.isEmpty()) return null
        val parts = entries.map { (n, f) -> "$n:${f.absolutePath}:${f.length()}:${f.lastModified()}" }
        fun lookup(indices: List<Int>): File? {
            val identity = indices.sorted().joinToString("|") { parts[it] } + "|$bpm|$key|v2"
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            if (digest !in directories) return null
            val candidate = File(root, "$digest/$name.mid")
            return candidate.takeIf { MidiCacheValidation.complete(it) }
        }
        lookup(listOf(target))?.let { return it }
        lookup(entries.indices.toList())?.let { return it }
        // Bound legacy subset search to avoid exponential work on unusually large sessions.
        if (entries.size > 12) return null
        val others = entries.indices.filter { it != target }
        for (mask in 1 until (1 shl others.size)) {
            val subset = listOf(target) + others.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            lookup(subset)?.let { return it }
        }
        return null
    }

    private fun startMidiBatch(chosen: List<Pair<String,File>>, bpm: Double, key: String?) {
                val generation = importGeneration
                val recovery = getSharedPreferences("midi-recovery",MODE_PRIVATE)
                val entries = org.json.JSONArray()
                for ((name,file) in chosen) {
                    entries.put(org.json.JSONObject().put("name",name).put("path",file.absolutePath)
                        .put("bytes",file.length()).put("modified",file.lastModified()))
                }
                val pending = org.json.JSONObject().put("stems",entries).put("bpm",bpm).put("key",key ?: "")
                if (!recovery.edit().putString("pending",pending.toString()).commit()) {
                    status.text="Could not save MIDI recovery session."
                    return
                }
                // Stable batch identity includes immutable session stem paths and metadata.
                val identity = chosen.sortedBy { it.first }.joinToString("|") {
                    it.first + ":" + it.second.absolutePath + ":" + it.second.length() + ":" + it.second.lastModified()
                } + "|$bpm|$key|v2"
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                val directory = File(filesDir,"midi/"+digest)
                val paused = java.util.concurrent.atomic.AtomicBoolean(false)
                advancedBusy = true
                val dialog = androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Offline audio to MIDI")
                    .setMessage("Converting selected stems. Audio stays on this device.")
                    .setCancelable(false).setNegativeButton("Pause",null).create()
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
                                    if (MidiCacheValidation.complete(destination)) continue
                                    if (destination.exists()) check(destination.delete())
                                    val notes = engine.transcribe(Uri.fromFile(file),{job?.isActive==false || paused.get()},File(directory,name+".pitch-checkpoint")) { samples ->
                                        runOnUiThread { if(importGeneration==generation) dialog.setMessage(
                                            "Instrument "+(index+1)+"/"+chosen.size+": "+name+" — "+(samples/BasicPitchEngine.RATE)+" seconds processed") }
                                    }
                                    if(job?.isActive==false) throw java.util.concurrent.CancellationException()
                                    MidiWriter.write(notes,destination,bpm,key)
                                    // Keep checkpoints until explicit cleanup; never remove original stems.
                                }
                                directory
                            }
                        }
                        if(result.isSuccess && !paused.get()) recovery.edit().remove("pending").commit()
                        if(importGeneration==generation) status.text = result.fold(
                            {if(paused.get()) "Paused. Tap Step 5 with the same selection to resume saved inference windows." else "MIDI conversion complete: "+chosen.size+" files. "+it.absolutePath},
                            {if(paused.get()) "Paused. Tap Step 5 with the same selection to resume saved inference windows." else it.message ?: "MIDI conversion failed"})
                    } finally {
                        dialog.dismiss()
                        advancedBusy = false
                    }
                }
    }
    private fun separateAudio() {
        val uri=selected ?: return
        if(separating || advancedBusy) return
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
                    val eligible = AdvancedStemPipeline.individualOther + AdvancedStemPipeline.groupOther
                    val targets = instrumentSelection.mapNotNull { targetFor(it, eligible) }.toSet()
                    val automatic = installed.filter { it.target in targets }.distinctBy { it.target }
                    // Explicitly enabled models remain enabled; selected instruments add compatible installed targets.
                    val models = installed.filter { it.sha in configured }.toMutableList()
                    require(models.size == configured.size) { "Selected model missing" }
                    for (candidate in automatic) {
                        if (models.any { it.target == candidate.target }) continue
                        if (runCatching { AdvancedStemPipeline.validateTargets(models.map { it.target } + candidate.target) }.isSuccess)
                            models.add(candidate)
                    }
                    val drumTargets = setOf("kick","snare","cymbals","toms")
                    val drumsRequested = configuredDrums || (manager.drumInstalled.isFile &&
                        instrumentSelection.any { targetFor(it, drumTargets) != null })
                    val requested = models.map { it.sha }.toSet()
                    val base = previousBase?.takeIf { it.generation == generation && it.six == six && validCached(it.output) }?.output
                        ?: StemSeparator(this@MainActivity).separate(uri, File(filesDir,"stems/"+java.util.UUID.randomUUID()),
                            cancelled={job?.isActive==false},progress={done,total ->
                                runOnUiThread { if(importGeneration==generation) status.text="Separating: "+(done*100/total)+"%" }
                            },optionalModel=model,sourceNames=if(six) ModelManager.sources else StemSeparator.names)
                    completedBase = BaseCache(generation,six,base)
                    val output = if(drumsRequested || requested.isNotEmpty()){
                        require(six){"Six-stem model required for advanced separation"}
                        val cached = previousRefined?.takeIf { it.generation == generation && it.six == six &&
                            it.drum == drumsRequested && it.models == requested && validCached(it.output) }
                        cached?.output ?: run {
                            val refined=AdvancedStemPipeline().refine(base.files,File(filesDir,"stems/refined-"+java.util.UUID.randomUUID()),
                                if(drumsRequested) manager.drumInstalled else null,models,cancelled={job?.isActive==false},
                                progress={name,done,total->runOnUiThread{if(importGeneration==generation) status.text="Refining $name: $done/$total"}})
                            StemSeparator.Output(base.frames,refined.active)
                        }
                    } else base
                    completedRefined = RefinedCache(generation,six,drumsRequested,requested,output)
                    output
                }
            }
            if(importGeneration==generation) {
                completedBase?.let { baseCache = it }
                completedRefined?.let { refinedCache = it }
                result.onSuccess { output ->
                    invalidateGroup()
                    if (playingStem) releasePlayback()
                    stems.removeAllViews()
                    selectedStems.clear()
                    val mapped = instrumentSelection.mapNotNull { targetFor(it, output.files.keys) }.toSet()
                    val missing = instrumentSelection.filter { targetFor(it, output.files.keys) == null }
                    selectedStems.addAll(mapped)
                    status.text = output.files.size.toString() + " stems ready. " + mapped.size + " selected from identification." +
                        (if (missing.isEmpty()) "" else "\nNo individual stem available: " + missing.joinToString())
                    addGroupPreview(output.files)
                    addMidiConversion(output.files)
                    addReplacementSelection(output.files)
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
            separating=false
            separate.isEnabled=selected!=null
        }
    }
    private fun identifyInstruments() {
        val uri=selected ?: return
        identify.isEnabled=false
        status.text="Analyzing instruments offline..."
        lifecycleScope.launch {
            val result=withContext(Dispatchers.IO) { runCatching { InstrumentDetector(this@MainActivity).detect(uri) } }
            if(selected==uri) {
                result.onSuccess { hits ->
                    instruments.removeAllViews()
                    status.text=if(hits.isEmpty()) "No confident instrument candidates." else "Select instrument candidates for future replacement. Scores are model estimates."
                    for ((label, evidence) in hits.groupBy { it.label }) {
                        instruments.addView(CheckBox(this@MainActivity).apply {
                            text=label+" — "+evidence.joinToString(" / ") { it.model.substringBefore(".onnx")+": "+(it.score*100).toInt()+"%" }
                            isChecked=label in selectedInstruments
                            setOnCheckedChangeListener { _, checked -> if(checked) selectedInstruments.add(label) else selectedInstruments.remove(label) }
                        })
                    }
                }.onFailure { status.text=it.message ?: "Instrument analysis failed" }
            }
            identify.isEnabled=selected!=null
        }
    }
    private fun preview() {
        val uri = selected ?: return
        try {
            invalidateGroup()
            if(playingStem) releasePlayback()
            val existing = player
            if (existing != null) {
                if (existing.isPlaying) existing.pause() else { com.musicstudiopro.replacement.PreviewPlayer.pauseActive(); existing.start() }
                return
            }
            val next = MediaPlayer()
            player = next
            next.setDataSource(this, uri)
            play.isEnabled = false
            next.setOnPreparedListener { if (player === it) { playbackReady = true; play.isEnabled = true; if (autoStart) { com.musicstudiopro.replacement.PreviewPlayer.pauseActive(); it.start() } } }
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
        inspect.isEnabled = false
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                runCatching {
                    val metadata = MediaMetadataRetriever()
                    val duration = try {
                        metadata.setDataSource(this@MainActivity, uri)
                        metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    } finally { metadata.release() }
                    val analysis = MusicAnalysis()
                    val decoded = AudioDecoder.decode(this@MainActivity, uri) { pcm, rate, channels -> analysis.accept(pcm, rate, channels) }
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
            if (selected == uri) {
                estimatedBpm = Regex("Estimated BPM: ([0-9]+(?:[.,][0-9]+)?)").find(report)?.groupValues?.get(1)?.replace(',','.')?.toDoubleOrNull()
                estimatedKey = Regex("Estimated key: ([^\\n]+)").find(report)?.groupValues?.get(1)?.takeUnless { it == "uncertain" }
                status.text = report
            }
            inspect.isEnabled = selected != null
        }
    }
    override fun onStart() {
        super.onStart()
        playbackHandler.removeCallbacks(playbackTick)
        playbackHandler.post(playbackTick)
    }
    override fun onStop() {
        com.musicstudiopro.replacement.PreviewPlayer.pauseActive()
        if (groupJob?.isActive == true) invalidateGroup()
        autoStart = false
        playbackHandler.removeCallbacks(playbackTick)
        runCatching { if (playbackReady && player?.isPlaying == true) player?.pause() }
        refreshStemControls()
        super.onStop()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        pendingWavExport?.let { outState.putString("pending-wav-export", it.name) }
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        if (isFinishing) pendingWavExport?.let { com.musicstudiopro.replacement.PreviewFileOwnership.release(it) }
        playbackHandler.removeCallbacks(playbackTick)
        invalidateGroup()
        releasePlayback()
        super.onDestroy()
    }
}
