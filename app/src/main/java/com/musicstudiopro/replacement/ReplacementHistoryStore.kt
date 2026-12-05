package com.musicstudiopro.replacement

import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Call from a serialized worker with an immutable history snapshot. */
class ReplacementHistoryStore(private val directory: File) {
    private fun file(songHash: String): AtomicFile {
        require(songHash.matches(Regex("[a-f0-9]{64}")))
        check(directory.isDirectory || directory.mkdirs())
        return AtomicFile(File(directory, "$songHash.json"))
    }
    private fun encode(tracks: List<ReplacementSession.Track>): JSONArray = JSONArray().apply {
        tracks.forEach { track ->
            put(JSONObject().apply {
                put("id", track.id)
                put("confirmed", track.confirmed && track.instrument == null)
                put("instrument", track.instrument?.let {
                    JSONObject().put("font", it.soundFontId).put("bank", it.bank).put("program", it.program)
                } ?: JSONObject.NULL)
            })
        }
    }
    private fun decode(array: JSONArray): List<ReplacementSession.Track> =
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val instrument = item.optJSONObject("instrument")?.let {
                ReplacementSession.Instrument(it.getString("font"), it.getInt("bank"), it.getInt("program"))
            }
            ReplacementSession.Track(item.getString("id"), instrument,
                confirmed = instrument == null && item.optBoolean("confirmed"))
        }
    @Synchronized fun save(songHash: String, history: ReplacementSession.History) {
        val json = JSONObject().put("version", 1).put("current", encode(history.current))
            .put("undo", JSONArray().apply { history.undo.forEach { put(encode(it)) } })
            .put("redo", JSONArray().apply { history.redo.forEach { put(encode(it)) } })
        val target = file(songHash)
        val stream = target.startWrite()
        try {
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            target.finishWrite(stream)
        } catch (e: Throwable) {
            target.failWrite(stream)
            throw e
        }
    }
    @Synchronized fun load(songHash: String): ReplacementSession.History? {
        val target = file(songHash)
        val bytes = try { target.readFully() } catch (e: java.io.FileNotFoundException) { return null }
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        require(json.getInt("version") == 1)
        fun states(name: String): List<List<ReplacementSession.Track>> {
            val array = json.getJSONArray(name)
            return (0 until array.length()).map { decode(array.getJSONArray(it)) }
        }
        return ReplacementSession.History(decode(json.getJSONArray("current")), states("undo"), states("redo"))
    }
}
