package com.musicstudiopro.soundpacks

import android.os.Bundle
import android.net.Uri
import android.provider.DocumentsContract
import androidx.appcompat.app.AlertDialog
import java.io.File
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SoundStoreActivity : AppCompatActivity() {
    private lateinit var manager: SoundPackManager
    private lateinit var status: TextView
    private lateinit var listing: TextView
    private lateinit var progressText: TextView
    private lateinit var root: LinearLayout
    private var busy = false
    private val sfzStore by lazy {com.musicstudiopro.sfz.SfzPackStore(applicationContext)}
    private var sfzPlayer:android.media.MediaPlayer?=null
    private var sfzPreview:File?=null
    private fun stopSfzPreview(){
        runCatching{sfzPlayer?.release()};sfzPlayer=null
        sfzPreview?.delete();sfzPreview=null
    }
    private val sfzFolderPicker=registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {uri->
        if(uri!=null) {
            val document=DocumentsContract.buildDocumentUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri))
            renamePrompt("Name SFZ sample package",documentName(document).ifBlank{"SFZ Kit"}){name->
                work("Install SFZ folder") {"Installed "+sfzStore.importFolder(uri,name)+" SFZ definitions. Samples kept with their relative paths."}
            }
        }
    }
    private val sfzZipPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null){
            val original=documentName(uri)
            if(!original.endsWith(".zip",true)){status.text="Choose an SFZ ZIP or extract your 7z and use Install SFZ folder.";return@registerForActivityResult}
            renamePrompt("Name SFZ sample package",original.dropLast(4)){name->
                work("Install SFZ package"){
                    val input=contentResolver.openInputStream(uri)?:error("Cannot open SFZ archive")
                    input.use{"Installed "+sfzStore.importZip(it,name)+" SFZ definitions. Samples kept with their relative paths."}
                }
            }
        }
    }
    private fun browseSfz(){
        if(busy)return
        val entries=sfzStore.installed()
        if(entries.isEmpty()){status.text="No SFZ installed. Choose the extracted folder or ZIP including samples.";return}
        AlertDialog.Builder(this).setTitle("SFZ instrument presets")
            .setItems(entries.map{it.name}.toTypedArray()){_,i->
                val preset=entries[i]
                stopSfzPreview()
                busy=true;status.text="Checking SFZ and preparing preview..."
                lifecycleScope.launch {
                    try {
                        val wav=withContext(Dispatchers.IO){
                            val job=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                            sfzStore.withValidated(preset,{job?.isActive==false}){sfz->
                            com.musicstudiopro.sfz.SfizzEngine.inspect(sfz)
                            val frames=44100L*2
                            var rendered:File?=null
                            val mapped=com.musicstudiopro.sfz.DrumKitMappings.resolve(applicationContext,preset.file).keys
                            for(key in (listOf(36,38,42,48).mapNotNull{mapped[it]}+listOf(60,36,38,42,48)).distinct()){
                                val events=listOf(com.musicstudiopro.sfz.DrumMidi.Event(0,key,92,true),
                                    com.musicstudiopro.sfz.DrumMidi.Event(22050,key,0,false))
                                val file=File(cacheDir,"sfz-preview-"+java.util.UUID.randomUUID()+".wav")
                                try{
                                    rendered=com.musicstudiopro.sfz.SfizzEngine.render(sfz,events,frames,file){job?.isActive==false}
                                    break
                                }catch(e:java.util.concurrent.CancellationException){throw e}
                                catch(e:IllegalStateException){file.delete()}
                            }
                            rendered?:error("No playable preview note found. Check the SFZ sample mapping.")
                            }
                        }
                        sfzPreview=wav
                        val player=android.media.MediaPlayer()
                        sfzPlayer=player
                        player.setDataSource(wav.absolutePath)
                        player.setOnCompletionListener{stopSfzPreview()}
                        player.setOnErrorListener{_,_,_->stopSfzPreview();status.text="SFZ audio playback failed";true}
                        player.setOnPreparedListener{if(sfzPlayer===it)it.start()}
                        player.prepareAsync()
                        status.text="Preview: "+preset.name
                    }catch(e:Exception){stopSfzPreview();status.text=e.message?:"SFZ preview failed"}
                    finally{busy=false}
                }
            }.setNegativeButton("Close",null).show()
    }
    override fun onDestroy(){stopSfzPreview();super.onDestroy()}

    private fun documentName(uri:Uri):String = runCatching {
        contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use { c ->
            if(c.moveToFirst())c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment.orEmpty().substringAfterLast('/').substringAfterLast(':')
    private fun renamePrompt(title:String,original:String,action:(String)->Unit) {
        if(busy)return
        val field=EditText(this).apply {setSingleLine(true);setText(original);selectAll()}
        AlertDialog.Builder(this).setTitle(title).setView(field)
            .setMessage("Only the installed copy will use this name. Original source is unchanged.")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Install") {_,_->action(field.text.toString().trim())}.show()
    }
    private val picker=registerForActivityResult(ActivityResultContracts.OpenDocument()) {uri->
        if(uri!=null) {
            val original=documentName(uri)
            if(!original.endsWith(".sf2",true)){status.text="Select an SF2 file.";return@registerForActivityResult}
            renamePrompt("Rename as file name",original){name->
                work("Install SoundFont") {"Installed: "+install(uri,original,name).name}
            }
        }
    }
    private val folderPicker=registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {uri->
        if(uri!=null) {
            val document=DocumentsContract.buildDocumentUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri))
            renamePrompt("Rename as folder name",documentName(document).ifBlank {"SoundFonts"}) {name->
                work("Install SoundFont folder") {importFolder(uri,name)}
            }
        }
    }
    private fun install(uri:Uri,originalName:String,requestedName:String,folder:File?=null):File {
        val size=runCatching {
            contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.SIZE),null,null,null)?.use {c->
                if(c.moveToFirst()&&!c.isNull(0))c.getLong(0) else null
            }
        }.getOrNull()
        SoundPackManager.requireImportSize(size)
        val input=contentResolver.openInputStream(uri) ?: error("Cannot open $originalName")
        return input.use {manager.importNamed(it,originalName,requestedName,folder)}
    }

    private data class FolderEntry(val id: String, val name: String, val mime: String)

    /** SAF tree access only; recursively imports SF2 copies, never modifies source files. */
    private fun importFolder(tree: Uri,requestedName:String): String {
        val folder=manager.createImportFolder(requestedName)
        val queue = java.util.ArrayDeque<Pair<String,File>>()
        val visited = hashSetOf<String>()
        val imported = hashSetOf<String>()
        queue.add(DocumentsContract.getTreeDocumentId(tree) to folder)
        var installed = 0
        var failed = 0
        val errors = mutableListOf<String>()
        fun record(name: String, error: Throwable) {
            if (error is java.util.concurrent.CancellationException) throw error
            failed++
            if (errors.size < 5) errors.add("$name: ${error.message ?: "Cannot read or install"}")
        }
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        while (queue.isNotEmpty()) {
            val (parent,destination) = queue.removeFirst()
            if (!visited.add(parent)) continue
            val children = runCatching {
                val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
                val cursor = contentResolver.query(uri, columns, null, null, null)
                    ?: error("Folder is not readable")
                cursor.use {
                    val entries = mutableListOf<FolderEntry>()
                    while (it.moveToNext()) {
                        val id = it.getString(0) ?: continue
                        entries.add(FolderEntry(id, it.getString(1).orEmpty(), it.getString(2).orEmpty()))
                    }
                    entries
                }
            }
            if (children.isFailure) { record(parent, children.exceptionOrNull()!!); continue }
            for (entry in children.getOrThrow()) {
                if (entry.mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (entry.id !in visited) runCatching { manager.createImportSubfolder(destination,entry.name) }.onSuccess { queue.add(entry.id to it) }.onFailure {record(entry.name,it)}
                } else if (entry.name.endsWith(".sf2", true) && imported.add(entry.id)) {
                    runCatching {
                        install(DocumentsContract.buildDocumentUriUsingTree(tree, entry.id), entry.name,entry.name,destination)
                    }.onSuccess { installed++ }.onFailure { record(entry.name, it) }
                }
            }
        }
        return buildString {
            append("Folder "+folder.name+": $installed installed, $failed failed.")
            if (installed == 0 && failed == 0) append(" No SF2 files found.")
            if (errors.isNotEmpty()) append("\n" + errors.joinToString("\n"))
        }
    }

    private fun chooseInstalled(title: String, action: (File) -> Unit) {
        if (busy) return
        val packs = manager.installed()
        if (packs.isEmpty()) { status.text = "No installed SoundFonts"; return }
        AlertDialog.Builder(this).setTitle(title)
            .setItems(packs.map { manager.displayName(it) + if (it.absolutePath.startsWith(filesDir.absolutePath + "/")) " — Internal" else " — SD card" }.toTypedArray()) { _, index ->
                if (!busy) action(packs[index])
            }.setNegativeButton("Cancel", null).show()
    }
    private fun chooseUninstall() {
        if(busy)return
        val packs=manager.installed()
        if(packs.isEmpty()) { status.text="No installed SoundFonts";return }
        val checked=BooleanArray(packs.size)
        val labels=packs.map { manager.displayName(it) + if(it.absolutePath.startsWith(filesDir.absolutePath+"/")) " — Internal" else " — SD card" }
        val dialog=AlertDialog.Builder(this).setTitle("Uninstall SoundFont")
            .setMultiChoiceItems(labels.toTypedArray(),checked) { d,index,value ->
                checked[index]=value
                (d as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                    text="Uninstall selected ("+checked.count { it }+")"
                    isEnabled=checked.any { it }
                }
                (d as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL)?.text=if(checked.all { it }) "Clear all" else "Select all"
            }
            .setNeutralButton("Select all",null)
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Uninstall selected (0)") { _,_ ->
                val selected=packs.filterIndexed { index,_->checked[index] }
                if(selected.isNotEmpty() && !busy) {
                    AlertDialog.Builder(this).setTitle("Uninstall ${selected.size} selected SoundFonts?")
                        .setMessage("Only the selected installed copies will be removed. Original imported files are retained. Projects using these SoundFonts may need a new selection.")
                        .setNegativeButton("Cancel",null)
                        .setPositiveButton("Uninstall") { _,_ ->
                            work("Uninstall selected SoundFonts") {
                                val result=manager.uninstallSelected(selected)
                                buildString {
                                    append("Uninstalled: ${result.removed.size}/${selected.size}")
                                    if(result.removed.isNotEmpty()) append("\n"+result.removed.joinToString("\n"))
                                    if(result.failed.isNotEmpty()) append("\nFailed:\n"+result.failed.joinToString("\n"))
                                }
                            }
                        }.show()
                }
            }.create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled=false
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val value=!checked.all { it }
            for(i in checked.indices) { checked[i]=value;dialog.listView.setItemChecked(i,value) }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                text="Uninstall selected ("+checked.count { it }+")";isEnabled=checked.any { it }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).text=if(value) "Clear all" else "Select all"
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = SoundPackManager(applicationContext)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,64,32,32) }
        root.addView(TextView(this).apply { text = "Instrument Library — SF2 / SFZ"; textSize = 24f })
        root.addView(Button(this).apply {
            text = "Install SoundFont (.sf2) from device or Drive — max 1.5 GB"
            setOnClickListener { if (!busy) picker.launch(arrayOf("*/*")) }
        })
        root.addView(Button(this).apply {
            text = "Install SF2 folder (including subfolders)"
            setOnClickListener { if (!busy) folderPicker.launch(null) }
        })
        root.addView(Button(this).apply {
            text="Install SFZ folder (.sfz + samples)"
            setOnClickListener{if(!busy)sfzFolderPicker.launch(null)}
        })
        root.addView(Button(this).apply{
            text="Install SFZ ZIP package"
            setOnClickListener{if(!busy)sfzZipPicker.launch(arrayOf("*/*"))}
        })
        root.addView(Button(this).apply{
            text="Browse / Preview SFZ instruments"
            setOnClickListener{browseSfz()}
        })
        root.addView(Button(this).apply{
            text="Stop SFZ preview"
            setOnClickListener{stopSfzPreview()}
        })
        root.addView(Button(this).apply {
            text = "Rename installed SoundFont"
            setOnClickListener {
                chooseInstalled("Rename SoundFont") { file ->
                    val name = EditText(this@SoundStoreActivity).apply {
                        setSingleLine(true); setText(file.nameWithoutExtension); selectAll()
                    }
                    AlertDialog.Builder(this@SoundStoreActivity)
                        .setTitle("New SoundFont name")
                        .setMessage("Saved replacement choices referring to the old file name may need to be selected again. Reserved SoundFont identity is preserved.")
                        .setView(name).setNegativeButton("Cancel", null)
                        .setPositiveButton("Rename") { _, _ ->
                            val requested = name.text.toString()
                            work("Rename SoundFont") { "Renamed: " + manager.rename(file, requested).name }
                        }.show()
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Uninstall SoundFont"
            setOnClickListener { chooseUninstall() }
        })
        root.addView(Button(this).apply {
            text = "SoundFont storage location"
            setOnClickListener {
                if (!busy) {
                    val store=com.musicstudiopro.RoformerModelStore(this@SoundStoreActivity)
                    androidx.appcompat.app.AlertDialog.Builder(this@SoundStoreActivity)
                        .setTitle("Download / import storage")
                        .setSingleChoiceItems(arrayOf("Internal storage","SD card"+if(store.sdAvailable()) "" else " (unavailable)"),if(store.preferSd()) 1 else 0){dialog,index->
                            runCatching { store.setPreferSd(index==1) }
                                .onSuccess { status.text="Storage preference saved for optional AI models and SF2";dialog.dismiss();refresh() }
                                .onFailure { status.text=it.message ?: "Storage unavailable" }
                        }.setNegativeButton("Close",null).show()
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Copy installed SoundFont to selected storage"
            setOnClickListener {
                if (!busy) {
                    val packs=manager.installed()
                    if(packs.isEmpty()) status.text="No installed SoundFonts"
                    else androidx.appcompat.app.AlertDialog.Builder(this@SoundStoreActivity)
                        .setTitle("Select SoundFont to copy (original retained)")
                        .setItems(packs.map { manager.displayName(it) + if(it.absolutePath.startsWith(filesDir.absolutePath+"/")) " — Internal" else " — SD card" }.toTypedArray()){_,index->
                            work("Copy SoundFont") { "Copied: " + manager.copyToSelectedStorage(packs[index]).name }
                        }.setNegativeButton("Cancel",null).show()
                }
            }
        })
        val id = field("Pack ID")
        val version = field("Version number")
        val url = field("Direct HTTPS download URL")
        val hash = field("Trusted SHA-256 checksum")
        val bytes = field("Expected file size in bytes")
        val license = field("License / permission reference")
        root.addView(Button(this).apply {
            text = "Download verified sound pack"
            setOnClickListener {
                if (!busy) {
                    val pack = runCatching {
                        SoundPackManager.Pack(id.text.toString().trim(), version.text.toString().toInt(),
                            url.text.toString().trim(), hash.text.toString().trim(),
                            bytes.text.toString().toLong(), license.text.toString().trim())
                    }.getOrElse { status.text = "Enter valid pack details."; return@setOnClickListener }
                    work("Download SoundFont") { "Installed: " + manager.download(pack).name }
                }
            }
        })
        status = TextView(this)
        listing = TextView(this)
        root.addView(status)
        progressText=TextView(this).apply { textSize=15f }
        root.addView(progressText)
        root.addView(listing)
        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }
    private fun field(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        root.addView(this)
    }
    private fun refresh() {
        listing.text = "Installed SF2 sound packs:\n" + manager.installed().joinToString("\n") { manager.displayName(it) + if(it.absolutePath.startsWith(filesDir.absolutePath+"/")) " — Internal" else " — SD card" } + "\n\nInstalled SFZ presets:\n"+sfzStore.installed().joinToString("\n"){it.name}
    }
    private fun work(label: String, action: () -> String) {
        if (busy) return
        busy = true
        status.text = "$label..."
        com.musicstudiopro.ProcessingProgress.launch(this,lifecycleScope,label,{progressText.text=it}) {
            try {
                val result = withContext(Dispatchers.IO) { runCatching { action() } }
                status.text = result.fold({ it }, { it.message ?: "Failed" })
                refresh()
            } finally { busy = false }
        }
    }
}
