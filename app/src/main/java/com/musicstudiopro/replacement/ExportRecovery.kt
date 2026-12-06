package com.musicstudiopro.replacement

import android.content.Context
import java.io.File
import org.json.JSONObject

/** Persist only an explicitly approved rendered mix, not a writable destination.
 * After failure/restart the user selects a fresh document; never overwrite a partial file.
 */
class ExportRecovery(private val context: Context) {
    private val prefs=context.getSharedPreferences("wav-export-recovery",Context.MODE_PRIVATE)
    data class Saved(val file: File, val sourceUri: String?, val sha256: String)
    fun save(file: File, sourceUri: String?) {
        ExportSafety.recover(context.cacheDir,file.absolutePath,file.length(),file.lastModified())
        val hash=approvedHash(file)
        val record=JSONObject().put("path",file.canonicalPath).put("bytes",file.length()).put("sha256",hash)
            .put("modified",file.lastModified()).put("source",sourceUri.orEmpty())
        check(prefs.edit().putString("pending",record.toString()).commit()) { "Could not save export recovery" }
    }
    fun load(): Saved? {
        val raw=prefs.getString("pending",null) ?: return null
        val record=JSONObject(raw)
        val file=ExportSafety.recover(context.cacheDir,record.getString("path"),
            record.getLong("bytes"),record.getLong("modified"))
        val hash=record.getString("sha256")
        require(hash==approvedHash(file)) { "Saved mix checksum changed" }
        return Saved(file,record.optString("source").takeIf { it.isNotBlank() },hash)
    }
    private fun approvedHash(file: File): String {
        val sidecar=File(file.parentFile,file.name+".sha256")
        require(sidecar.isFile && sidecar.length()==64L) { "Render and approve the mix again" }
        return sidecar.readText().also { require(it.matches(Regex("[0-9a-f]{64}"))) }
    }
    fun clear() {
        check(prefs.edit().remove("pending").commit()) { "Could not clear export recovery" }
    }
}
