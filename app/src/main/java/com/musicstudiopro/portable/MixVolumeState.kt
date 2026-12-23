package com.musicstudiopro.portable

import org.json.JSONObject

/** Integer percent, unity=100. Store only non-default faders; absent=100%.
 * Portable v1 has a closed schema shared with already installed Mac builds.
 * Append a bounded, labelled, human-readable Android mixer note to its existing
 * inspection report instead of adding an incompatible new manifest key. */
object MixVolumeState {
    private const val MARK=" | Android mixer volumes (%) v1: "
    fun allowed(active:Set<String>,hasParent:Boolean):Set<String> =
        if(hasParent)active+"drums" else active
    fun encode(volumes:Map<String,Int>):JSONObject=JSONObject().apply{
        require(volumes.size<=128&&volumes.values.all{it in 0..200})
        for((id,v) in volumes.toSortedMap()){
            require(id.matches(Regex("[a-zA-Z0-9_-]{1,80}")))
            if(v!=100)put(id,v)
        }
    }
    fun decode(json:JSONObject?,allowed:Set<String>):Map<String,Int>{
        if(json==null)return emptyMap()
        require(json.length()<=128)
        return json.keys().asSequence().associateWith{id->
            require(id in allowed){"Unknown saved mixer track: "+id}
            val raw=json.get(id)
            require(raw is Number&&raw.toDouble().isFinite()&&raw.toDouble()%1.0==0.0&&raw.toDouble() in 0.0..200.0){"Invalid saved mixer volume"}
            raw.toInt()
        }.filterValues{it!=100}
    }
    data class Report(val inspection:String,val volumes:Map<String,Int>)
    fun readReport(report:String,allowed:Set<String>):Report{
        val at=report.lastIndexOf(MARK)
        if(at<0)return Report(report,emptyMap())
        // An old or malformed inspection note must not prevent a restore.
        return runCatching{
            val raw=report.substring(at+MARK.length)
            require(raw.startsWith("{")&&raw.endsWith("}"))
            val volumes=decode(JSONObject(raw),allowed)
            Report(report.substring(0,at),volumes)
        }.getOrElse{Report(report,emptyMap())}
    }
    fun withReport(inspection:String,volumes:Map<String,Int>,allowed:Set<String>):String{
        var base=readReport(inspection,allowed).inspection.replace(Regex("[\\p{Cc}]")," ").take(1000)
        val validated=decode(encode(volumes),allowed)
        val suffix=if(validated.isEmpty())"" else MARK+encode(validated).toString()
        val available=4096-suffix.toByteArray(Charsets.UTF_8).size
        require(available>=0){"Mixer note exceeds portable project limit"}
        while(base.toByteArray(Charsets.UTF_8).size>available)base=base.dropLast(1)
        if(base.lastOrNull()?.isHighSurrogate()==true)base=base.dropLast(1)
        return base+suffix
    }
}
