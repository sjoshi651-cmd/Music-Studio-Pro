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
            status.text = "Audio selected. Next: Step 2 (Inspect), then Step 3 (Identify)."
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs=getSharedPreferences("advanced-models",MODE_PRIVATE)
        useDrum=prefs.getBoolean("drums",false)
        chosenRoformer.addAll(prefs.getStringSet("models",emptySet()).orEmpty())
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 64, 32, 32)
        }
        root.addView(TextView(this).apply { text = "Music Studio Pro"; textSize = 28f })
        root.addView(TextView(this).apply {
            text = "Start here / यहाँ से शुरू करें\n1. Import audio — गाना चुनें।\n2. Inspect — BPM और key देखें।\n3. Identify — instruments पहचानें।\n4. Separate — अलग tracks बनाएं।"
            textSize = 16f
            setPadding(0,16,0,16)
        })
        root.addView(Button(this).apply {
            text = "Step-by-step help / उपयोग कैसे करें"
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
            text = "Instrument Library"
            setOnClickListener { startActivity(android.content.Intent(this@MainActivity, com.musicstudiopro.soundpacks.SoundStoreActivity::class.java)) }
        })
        root.addView(TextView(this).apply {
            text = "Development build: instrument identification is experimental; stem separation is experimental; replacement is not yet enabled."
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }
    private fun showUsageGuide(){
        val guide=TextView(this).apply{
            textSize=16f
            setPadding(24,16,24,24)
            text=listOf(
                "पहली बार / First use",
                "1. Import audio: फोन से गाना चुनें। Play / pause original से सुनें।",
                "2. Inspect audio: BPM और key की जानकारी देखें।",
                "3. Identify instruments: पहचान पूरी होने दें। दिखाई गई confidence scores अनुमान हैं।",
                "4. Separate stems: अलग tracks बनाएं। चार stems वाला model पहले से उपलब्ध है। नीचे बने tracks को अलग सुन सकते हैं।",
                "Advanced separation (optional)",
                "5. Download AI models खोलें। Model storage से Internal storage या SD card चुनें।",
                "6. HTDemucs 6-stem डाउनलोड करें। Drums को अलग-अलग करने के लिए DrumSep भी डाउनलोड करें।",
                "7. BS-RoFormer के लिए Download AI models > Google Drive > Authorize / refresh चुनें। अनुमति मिलने के बाद फिर Google Drive > Browse / download models खोलें।",
                "8. जरूरी models चुनकर Download selected दबाएं। Download all missing से सभी बाकी models डाउनलोड होंगे। Pause के बाद Resume करें; वही storage रखें।",
                "9. Advanced Model Manager में installed models चुनें और Apply दबाएं। DrumSep केवल drums पर और BS-RoFormer केवल other stem पर चलता है। Group और individual overlap से बचें।",
                "10. फिर Step 4 दबाएं और processing पूरी होने दें।",
                "Instrument Library: SF2 soundpacks import या download करने के लिए।",
                "Internet केवल optional model/soundpack downloads के लिए है। Audio processing offline है।",
                "इस development build में instrument replacement और final export अभी उपलब्ध नहीं हैं।"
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
    private fun separateAudio() {
        val uri=selected ?: return
        if(separating || advancedBusy) return
        val requested=chosenRoformer.toSet()
        val drumsRequested=useDrum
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
                    if(drumsRequested || requested.isNotEmpty()){
                        require(model!=null){"Six-stem model required"}
                        val models=RoformerModelStore(this@MainActivity).installed().filter{it.sha in requested}
                        require(models.size==requested.size){"Selected model missing"}
                        val refined=AdvancedStemPipeline().refine(base.files,java.io.File(filesDir,"stems/refined-"+java.util.UUID.randomUUID()),if(drumsRequested) manager.drumInstalled else null,models,cancelled={job?.isActive==false},progress={name,done,total->runOnUiThread{if(selected==uri) status.text="Refining $name: $done/$total"}})
                        StemSeparator.Output(base.frames,refined.active)
                    }else base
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
