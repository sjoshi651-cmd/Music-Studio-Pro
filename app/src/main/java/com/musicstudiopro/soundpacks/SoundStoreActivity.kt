package com.musicstudiopro.soundpacks

import android.os.Bundle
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
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work {
            val input = contentResolver.openInputStream(uri) ?: error("Cannot open file")
            val originalName = runCatching {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment.orEmpty()
            input.use { manager.importLocal(it, java.util.UUID.randomUUID().toString(), originalName) }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = SoundPackManager(applicationContext)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,64,32,32) }
        root.addView(TextView(this).apply { text = "Instrument Library"; textSize = 24f })
        root.addView(Button(this).apply {
            text = "Import SF2 from device or Drive"
            setOnClickListener { if (!busy) picker.launch(arrayOf("*/*")) }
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
                        .setItems(packs.map { it.name + if(it.absolutePath.startsWith(filesDir.absolutePath+"/")) " — Internal" else " — SD card" }.toTypedArray()){_,index->
                            work { manager.copyToSelectedStorage(packs[index]) }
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
                    work { manager.download(pack) }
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
        listing.text = "Installed sound packs:\n" + manager.installed().joinToString("\n") { it.name + if(it.absolutePath.startsWith(filesDir.absolutePath+"/")) " — Internal" else " — SD card" }
    }
    private fun work(action: () -> java.io.File) {
        if (busy) return
        busy = true
        status.text = "Importing / downloading..."
        com.musicstudiopro.ProcessingProgress.launch(this,lifecycleScope,"Download / import SoundFont",{progressText.text=it}) {
            try {
                val result = withContext(Dispatchers.IO) { runCatching { action() } }
                status.text = result.fold({ "Installed: " + it.name }, { it.message ?: "Failed" })
                refresh()
            } finally { busy = false }
        }
    }
}
