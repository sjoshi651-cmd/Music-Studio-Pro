package com.musicstudiopro.replacement

import android.content.Context
import java.io.File
import org.json.JSONObject

/** Persist only an explicitly approved rendered mix, not a writable destination.
 * After failure/restart the user selects a fresh document; never overwrite a partial file.
 */
class ExportRecovery(private val context: Context) {
    private val prefs=context.getSharedPreferences("wav-export-recovery",Context.MODE_PRIVATE)
    data class Saved(val file: File, val sourceUri: String?)
    fun save(file: File, sourceUri: String?) {
        ExportSafety.recover(context.cacheDir,file.absolutePath,file.length(),file.lastModified())
        val record=JSONObject().put("path",file.canonicalPath).put("bytes",file.length())
            .put("modified",file.lastModified()).put("source",sourceUri.orEmpty())
        check(prefs.edit().putString("pending",record.toString()).commit()) { "Could not save export recovery" }
    }
    fun load(): Saved? {
        val raw=prefs.getString("pending",null) ?: return null
        val record=JSONObject(raw)
        val file=ExportSafety.recover(context.cacheDir,record.getString("path"),
            record.getLong("bytes"),record.getLong("modified"))
        return Saved(file,record.optString("source").takeIf { it.isNotBlank() })
    }
    fun clear() {
        check(prefs.edit().remove("pending").commit()) { "Could not clear export recovery" }
    }
}
