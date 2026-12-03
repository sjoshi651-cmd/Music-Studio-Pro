package com.musicstudiopro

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
    private val drumPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) lifecycleScope.launch {
            status.text="Verifying DrumSep model..."
            val result=withContext(Dispatchers.IO) { runCatching { ModelManager(this@MainActivity).importDrum(uri) } }
            status.text=result.fold({"DrumSep installed; experimental offline processing."},{it.message ?: "DrumSep installation failed"})
        }
    }
    private val modelPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) lifecycleScope.launch {
            status.text="Verifying optional AI model..."
            val result=withContext(Dispatchers.IO) { runCatching { ModelManager(this@MainActivity).importModel(uri) } }
            status.text=result.fold({ "Six-stem model installed. Processing remains offline." },{ it.message ?: "Model installation failed" })
        }
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            player?.release()
            player = null
            selected = uri
            selectedStems.clear()
            stems.removeAllViews()
            separate.isEnabled = !separating
            selectedInstruments.clear()
            instruments.removeAllViews()
            identify.isEnabled = true
            play.isEnabled = true
            inspect.isEnabled = true
            status.text = "Audio selected. Inspect or preview."
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 64, 32, 32)
        }
        root.addView(TextView(this).apply { text = "Music Studio Pro"; textSize = 28f })
        root.addView(Button(this).apply {
            text = "Import audio"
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
            text = "Inspect audio and model assets"
            isEnabled = false
            setOnClickListener { inspectAudio() }
        }
        root.addView(inspect)
        identify = Button(this).apply {
            text = "Identify instruments offline"
            isEnabled = false
            setOnClickListener { identifyInstruments() }
        }
        root.addView(identify)
        instruments = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(instruments)
        separate = Button(this).apply {
            text = "Separate stems offline (best installed model)"
            isEnabled = false
            setOnClickListener { separateAudio() }
        }
        root.addView(separate)
        root.addView(Button(this).apply {
            text="AI Model Manager"
            setOnClickListener {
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
        stems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(stems)
        root.addView(Button(this).apply {
            text = "Instrument Library"
            setOnClickListener { startActivity(android.content.Intent(this@MainActivity, com.musicstudiopro.soundpacks.SoundStoreActivity::class.java)) }
        })
        root.addView(TextView(this).apply {
            text = "Development build: instrument identification is experimental; stem separation is experimental; replacement is not yet enabled."
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }
    private fun separateAudio() {
        val uri=selected ?: return
        if(separating) return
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
                    val base=StemSeparator(this@MainActivity).separate(uri,java.io.File(filesDir,"stems/"+java.util.UUID.randomUUID()),
                        cancelled={job?.isActive==false},progress={done,total ->
                            runOnUiThread { if(selected==uri) status.text="Separating: "+(done*100/total)+"%" }
                        },optionalModel=model,sourceNames=if(model!=null) ModelManager.sources else StemSeparator.names)
                    base
                }
            }
            if(selected==uri) {
                result.onSuccess { output ->
                    stems.removeAllViews()
                    selectedStems.clear()
                    status.text=output.files.size.toString()+" stems ready. Select stems for future processing."
                    for((name,file) in output.files) {
                        stems.addView(CheckBox(this@MainActivity).apply {
                            text=name
                            setOnCheckedChangeListener { _,checked -> if(checked) selectedStems.add(name) else selectedStems.remove(name) }
                        })
                        stems.addView(Button(this@MainActivity).apply {
                            text="Preview "+name
                            setOnClickListener {
                                runCatching {
                                    player?.release(); player=null
                                    val next=MediaPlayer()
                                    player=next
                                    playingStem=true
                                    next.setDataSource(file.absolutePath)
                                    next.setOnPreparedListener { if(player===it) it.start() }
                                    next.prepareAsync()
                                }.onFailure { status.text=it.message ?: "Stem preview failed" }
                            }
                        })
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
            if(playingStem) { player?.release(); player=null; playingStem=false }
            val existing = player
            if (existing != null) {
                if (existing.isPlaying) existing.pause() else existing.start()
                return
            }
            val next = MediaPlayer()
            player = next
            next.setDataSource(this, uri)
            play.isEnabled = false
            next.setOnPreparedListener { if (player === it) { play.isEnabled = true; it.start() } }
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
            if (selected == uri) status.text = report
            inspect.isEnabled = selected != null
        }
    }
    override fun onStop() {
        runCatching { if (player?.isPlaying == true) player?.pause() }
        super.onStop()
    }
    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }
}
