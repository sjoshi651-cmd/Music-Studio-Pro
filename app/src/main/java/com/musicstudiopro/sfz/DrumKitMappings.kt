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
    /** The larger upstream packs use external keymap includes. Accept their
     * reviewed mapping only when BOTH actual installed definitions match. */
    private fun factory(file:File,sha:String):Mapping{
        fun matches(relative:String,expected:String)=runCatching{
            digest(File(requireNotNull(file.parentFile),relative))==expected
        }.getOrDefault(false)
        return when {
            sha=="14634014dcea45235de643d854d77197334ac702f06c68a9a2cd7f8f97828a48" &&
                matches("../Data/keymap.txt","c97ab5cf43e2a5f639efe1f6c666cd9cfd21ede30c79f7002c7c968e5d49809b")->
                mapping("DRSKit Studio — factory keymap; no claves",36,38,47,42,51,53,49,null)
            sha=="1df78f3d9c63102a8a8ee8d70958915945831f1a8d7a0cc6166ccc0ab83ee732" &&
                matches("Naked Drums GM keymap.txt","228f82c66522ffc8ceab3689dce104b059944ab92c290892df22061982cf76c6")->
                mapping("Naked Drums — GM factory keymap; no claves",36,38,48,42,51,53,49,null)
            sha=="09bd1519eb2a5a560bb420f2a47caf229cb57616c0af4512082002728efd2d2a" &&
                matches("../Data/keymap.txt","3acfdc371c8226999a58591b74052d3d03e0f1bdaa6239421e9ee55d80712a5b")->
                mapping("Naked Drums — default factory keymap; no claves",36,38,48,42,51,53,55,null)
            sha=="a04683d87ad820bcb6045b8accf199fbcf69cb7b151674a7fd6c3df5ec526906" &&
                matches("keymaps/keymap_basic.sfz","e0141c67d9943b33525a2b96d669f677f94241c1c5a7e39b47937a7bea1900fc")->
                mapping("Virtuosity Jazz Basic — GM factory keymap",36,38,48,42,51,53,49,75)
            sha=="805034d3b0f9352bfaeb1dd49d6ab15c313289d2b83f64fe1cd5a695ecd0a732" &&
                matches("keymaps/keymap.sfz","07047e2e4b94d46b09da5f9eb9f6fd07e7dcca6cb41a73fef95af4c757cc2a5a")->
                mapping("Virtuosity Jazz Full — pedal-controlled hats; choose Basic for closed hi-hat",36,38,48,null,51,53,49,75)
            else->defaultsForDigest(sha)
        }
    }
    fun defaults(file:File)=factory(file,digest(file))
    fun resolve(context:Context,file:File):Mapping{
        val sha=digest(file)
        val custom=prefs(context).getString(sha,null)?:return factory(file,sha)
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
