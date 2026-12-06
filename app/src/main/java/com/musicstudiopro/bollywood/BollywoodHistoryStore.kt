package com.musicstudiopro.bollywood

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class BollywoodHistoryStore(private val root: File) {
    private fun file(key: String): AtomicFile {
        require(key.matches(Regex("[0-9a-f]{64}")))
        check(root.isDirectory || root.mkdirs())
        return AtomicFile(File(root,"$key.json"))
    }
    private fun encode(layers: List<BollywoodLayerSession.Layer>) = JSONArray().apply {
        layers.forEach { l -> put(JSONObject().apply {
            put("id",l.id); put("bank",l.bank); put("program",l.program)
            put("start",l.startMs); put("end",l.endMs); put("volume",l.volume)
            put("pan",l.pan); put("transpose",l.transpose); put("repeat",l.repeat)
            put("target",l.targetBpm ?: JSONObject.NULL); put("source",l.sourceBpm ?: JSONObject.NULL)
            put("note",l.note); put("cycle",l.cycleMs); put("velocity",l.velocity)
        }) }
    }
    private fun decode(a: JSONArray): List<BollywoodLayerSession.Layer> = (0 until a.length()).map { i ->
        val o=a.getJSONObject(i)
        BollywoodLayerSession.Layer(id=o.getString("id"),bank=o.getInt("bank"),program=o.getInt("program"),
            startMs=o.getLong("start"),endMs=o.getLong("end"),volume=o.getDouble("volume"),
            pan=o.getDouble("pan"),transpose=o.getInt("transpose"),repeat=o.getBoolean("repeat"),
            targetBpm=if(o.isNull("target")) null else o.getDouble("target"),
            sourceBpm=if(o.isNull("source")) null else o.getDouble("source"),
            note=o.getInt("note"),cycleMs=o.getLong("cycle"),velocity=o.getInt("velocity"))
    }
    @Synchronized fun save(key:String, history:BollywoodLayerSession.History) {
        val data=JSONObject().put("version",1).put("current",encode(history.current))
            .put("undo",JSONArray().apply { history.undo.forEach { put(encode(it)) } })
            .put("redo",JSONArray().apply { history.redo.forEach { put(encode(it)) } })
        val f=file(key); val out=f.startWrite()
        try { out.write(data.toString().toByteArray(Charsets.UTF_8)); f.finishWrite(out) }
        catch(e:Throwable) { f.failWrite(out); throw e }
    }
    @Synchronized fun load(key:String): BollywoodLayerSession.History? {
        val data=try { file(key).readFully() } catch(e:java.io.FileNotFoundException) { return null }
        val o=JSONObject(String(data,Charsets.UTF_8)); require(o.getInt("version")==1)
        fun stack(name:String):List<List<BollywoodLayerSession.Layer>> {
            val a=o.getJSONArray(name)
            return (0 until a.length()).map { decode(a.getJSONArray(it)) }
        }
        return BollywoodLayerSession.History(decode(o.getJSONArray("current")),stack("undo"),stack("redo"))
    }
}
