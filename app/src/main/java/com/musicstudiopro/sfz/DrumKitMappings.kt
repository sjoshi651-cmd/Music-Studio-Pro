package com.musicstudiopro.sfz

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** Keep the cached SMF on the model's GM drum notes. Map only the render events.
 * Known non-GM factory definitions are identified by exact SFZ bytes, never by
 * a pack's user-editable name. An unsupported hit requires an explicit choice. */
internal object DrumKitMappings {
    data class Voice(val note:Int,val name:String)
    val voices=listOf(Voice(36,"Kick"),Voice(38,"Snare"),Voice(48,"Tom"),
        Voice(42,"Closed hi-hat"),Voice(51,"Ride"),Voice(53,"Ride bell"),
        Voice(49,"Crash"),Voice(75,"Claves / percussion"))
    private const val ROCK="410e17d984b52ab9323b103324ea99e8021cc7631469d81b772ff6d1c4c0f93b"
    private const val EDM="4128b1ba608227afcdfc5e1f9c5e965c1e419d929fa6b0977b12cddb30cc40f5"
    private val vintage=setOf("8de31710b7aa9592ed7aef9d164332e1a850fce0ef728687dc734225570befe6",
        "0fa36f41eb597fe93231424b9d60578ffbb586b8d13bd26a6334d5b88e876618")
    data class Mapping(val title:String,val keys:Map<Int,Int?>){
        init{require(keys.keys==DrumKitMappings.voices.map{it.note}.toSet() && keys.values.all{it==null||it in 0..127})}
        fun render(events:List<DrumMidi.Event>):List<DrumMidi.Event>{
            val missing=events.filter{it.on}.map{it.note}.distinct().filter{keys[it]==null}
            require(missing.isEmpty()){
                "Kit mapping missing: "+missing.joinToString{n->DrumKitMappings.voices.firstOrNull{it.note==n}?.name?:"MIDI "+n}+
                    ". Use MIDI Note Mapping to assign a compatible sound, or choose another kit. No hits are discarded."
            }
            return events.map{e->e.copy(note=requireNotNull(keys[e.note]))}
        }
    }
    private fun mapping(title:String,vararg notes:Int?):Mapping=
        Mapping(title,voices.map{it.note}.zip(notes.toList()).toMap())
    internal fun defaultsForDigest(sha:String):Mapping=when(sha){
        ROCK->mapping("Muldjord Rock — reviewed native layout",48,50,61,52,54,55,58,null)
        EDM->mapping("Synthesizer EDM — reviewed native layout; shared ride/cymbal articulation",48,50,59,52,55,55,56,66)
        in vintage->mapping("Gogodze Vintage — no ride, crash or claves samples",36,38,45,46,null,null,null,null)
        else->mapping("General MIDI (edit for non-GM kits)",*voices.map{it.note}.toTypedArray())
    }
    private fun digest(file:File):String {
        require(file.isFile && file.length() in 1..4L*1024*1024){"Invalid SFZ mapping definition"}
        val md=MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use{input->
            val buffer=ByteArray(32768)
            while(true){val n=input.read(buffer);if(n<0)break;md.update(buffer,0,n)}
        }
        return md.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    private fun prefs(context:Context)=context.getSharedPreferences("sfz-drum-note-map-v1",Context.MODE_PRIVATE)
    fun defaults(file:File)=defaultsForDigest(digest(file))
    fun resolve(context:Context,file:File):Mapping{
        val sha=digest(file)
        val custom=prefs(context).getString(sha,null)?:return defaultsForDigest(sha)
        val values=custom.split(",")
        require(values.size==voices.size){"Invalid custom mapping"}
        return mapping("Custom MIDI note mapping",*values.map{if(it=="-")null else it.toInt()}.toTypedArray())
    }
    fun save(context:Context,file:File,keys:Map<Int,Int?>):Mapping{
        val m=Mapping("Custom MIDI note mapping",keys)
        val encoded=voices.joinToString(","){m.keys[it.note]?.toString()?:"-"}
        check(prefs(context).edit().putString(digest(file),encoded).commit()){"Could not save MIDI note mapping"}
        return m
    }
    fun reset(context:Context,file:File){
        check(prefs(context).edit().remove(digest(file)).commit()){"Could not reset MIDI note mapping"}
    }
}
