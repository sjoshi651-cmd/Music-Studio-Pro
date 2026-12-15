package com.musicstudiopro.soundpacks

import java.io.File
import java.util.Locale

/** Display-only instrument identity; never change model routing or MIDI IDs. */
object InstrumentLabels {
    private data class Family(val name:String,val icon:String,val terms:List<String>)
    private val families = listOf(
        Triple("Harmonium","🎹","harmonium|reed organ"), Triple("Harpsichord","🎹","harpsichord"),
        Triple("Accordion","🪗","accordion|bandoneon|concertina"), Triple("Harmonica","🎵","harmonica|mouth organ"),
        Triple("Piano","🎹","piano|pianoforte|grand|rhodes|wurlitzer|clavinet|clavi|honky tonk"),
        Triple("Organ","🎹","organ"), Triple("Synth","🎹","synth|pad|lead|sawtooth|square wave"),
        Triple("Keyboard","🎹","keyboard|keys|celesta"),
        Triple("Sitar","🎸","sitar"), Triple("Sarod","🎸","sarod"), Triple("Veena","🎸","veena|vina"),
        Triple("Tanpura","🎸","tanpura|tambura|tampura"), Triple("Mandolin","🎸","mandolin"),
        Triple("Ukulele","🎸","ukulele|uke"), Triple("Banjo","🪕","banjo"),
        Triple("Dobro","🎸","dobro|resonator"), Triple("Bass","🎸","bass guitar|electric bass|acoustic bass|fretless bass|slap bass|bass"),
        Triple("Double Bass","🎻","double bass|contrabass|upright bass"),
        Triple("Guitar","🎸","guitar|nylon guitar|steel guitar|strat|telecaster"),
        Triple("Violin","🎻","violin|fiddle"), Triple("Viola","🎻","viola"), Triple("Cello","🎻","cello|violoncello"),
        Triple("Sarangi","🎻","sarangi"), Triple("Esraj","🎻","esraj|dilruba"),
        Triple("Strings","🎻","strings|string ensemble|bowed strings|pizzicato|orchestra"),
        Triple("Harp","🪉","harp|koto|guzheng"), Triple("Santoor","🎵","santoor|santur|dulcimer"),
        Triple("Flute","🪈","flute|bansuri|piccolo|recorder|shakuhachi|ocarina|pan flute|whistle"),
        Triple("Clarinet","🎵","clarinet"), Triple("Oboe","🎵","oboe|english horn"),
        Triple("Bassoon","🎵","bassoon"), Triple("Shehnai","🎵","shehnai|shahnai|nadaswaram"),
        Triple("Saxophone","🎷","saxophone|sax"), Triple("Trumpet","🎺","trumpet|cornet|flugelhorn"),
        Triple("Trombone","🎺","trombone"), Triple("French Horn","🎺","french horn|horn"),
        Triple("Tuba","🎺","tuba|euphonium"), Triple("Brass","🎺","brass"),
        Triple("Woodwind","🪈","woodwind|wind"), Triple("Bagpipe","🎵","bagpipe|bagpipes"),
        Triple("Didgeridoo","🎵","didgeridoo"), Triple("Tabla","🪘","tabla|dayan|bayan"),
        Triple("Dholak","🪘","dholak|dholki"), Triple("Dhol","🪘","dhol"),
        Triple("Mridangam","🪘","mridangam|pakhawaj"), Triple("Ghatam","🪘","ghatam"),
        Triple("Congas","🪘","conga|congas|bongo|bongos"), Triple("Timpani","🥁","timpani"),
        Triple("Snare","🥁","snare"), Triple("Kick","🥁","kick|bass drum"),
        Triple("Tom","🥁","tom|toms"), Triple("Hi-hat","🥁","hi hat|hihat|hh"),
        Triple("Ride","🥁","ride|ride cymbal"), Triple("Crash","🥁","crash|crash cymbal"),
        Triple("Cymbals","🥁","cymbal|cymbals"),
        Triple("Drums","🥁","drum|drums|drum kit|kit|drumsep"),
        Triple("Tambourine","🪘","tambourine"), Triple("Triangle","🎵","triangle"),
        Triple("Maracas","🪇","maracas|shaker|cabasa"), Triple("Marimba","🎵","marimba"),
        Triple("Xylophone","🎵","xylophone"), Triple("Glockenspiel","🎵","glockenspiel"),
        Triple("Vibraphone","🎵","vibraphone|vibes"), Triple("Bells","🔔","bell|bells|chime|chimes|wind chimes"),
        Triple("Gong","🎵","gong|tam tam"), Triple("Percussion","🪇","percussion|castanet|claves|woodblock|agogo"),
        Triple("Vocals","🎤","vocal|vocals|voice|choir|singing|aah|ooh"),
        Triple("Sound Effects","🎵","effect|effects|noise|fx|soundscape")
    ).map { Family(it.first,it.second,it.third.split("|")) }
    fun normalize(value:String)=value.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+")," ").trim()
    private fun matched(value:String):List<Family> {
        val v=" "+normalize(value)+" "
        return families.filter { f -> f.terms.any { v.contains(" "+normalize(it)+" ") } }
    }
    // General MIDI program fallback is valid only in bank zero.
    private val gm = listOf("Piano","Percussion","Organ","Guitar","Bass","Strings","Strings","Brass",
        "Woodwind","Flute","Synth","Synth","Sound Effects","Strings","Percussion","Sound Effects")
    fun category(name:String,bank:Int=-1,program:Int=-1):String {
        val matches=matched(name)
        if(matches.isNotEmpty()) return matches.maxByOrNull { f -> f.terms.filter { (" "+normalize(name)+" ").contains(" "+normalize(it)+" ") }.maxOfOrNull { it.length } ?: 0 }!!.name
        if(bank==128)return "Drums"
        if(bank==0 && program in 0..127) {
            val specific=when(program) {
                6->"Harpsichord"; 8->"Keyboard";9->"Glockenspiel";10->"Bells";11->"Vibraphone";12->"Marimba";13->"Xylophone";14->"Bells";15->"Santoor"
                21,23->"Accordion";22->"Harmonica";40->"Violin";41->"Viola";42->"Cello";43->"Double Bass";46->"Harp";47->"Timpani"
                52,53,54->"Vocals";56,59->"Trumpet";57->"Trombone";58->"Tuba";60->"French Horn"
                in 64..67->"Saxophone";68,69->"Oboe";70->"Bassoon";71->"Clarinet";104->"Sitar";105->"Banjo";106->"Harp";107->"Strings";108->"Harmonium";109->"Bagpipe";110->"Violin";111->"Shehnai";112->"Bells";113,114,115,116,117,118->"Percussion";119->"Cymbals"
                else->null
            }
            return specific ?: gm[program/8]
        }
        // Unknown/custom instruments remain browsable rather than being dropped.
        return name.trim().ifBlank { "Other instruments" }
    }
    const val FALLBACK_ICON="🎵"
    fun iconForCategory(category:String):String =
        families.firstOrNull { it.name==category }?.icon ?: FALLBACK_ICON
    fun icon(name:String,bank:Int=-1,program:Int=-1):String =
        iconForCategory(category(name,bank,program))
    fun label(name:String)=icon(name)+" "+when(name.lowercase(Locale.ROOT)){"hh"->"Hi-Hat";"ride"->"Ride";"crash"->"Crash";else->name}
    fun knownCategories():List<String> = families.map { it.name }
}

object PresetBrowserCatalog {
    data class Entry(val file:File,val preset:SoundFontPresets.Preset,val bytes:Long,val modified:Long,val displayPath:String=file.name) {
        val category=InstrumentLabels.category(preset.name,preset.bank,preset.program)
        val identity=Triple(file.absolutePath,preset.bank,preset.program)
        val icon=InstrumentLabels.iconForCategory(category)
        val label=icon+" "+preset.name
        val searchable=InstrumentLabels.normalize(preset.name+" "+category)
    }
    enum class Sort(val label:String) { NAME_ASC("Name (A–Z)"), NAME_DESC("Name (Z–A)"), DATE_DESC("Date (newest first)"), DATE_ASC("Date (oldest first)"), SIZE_ASC("Size (smallest first)"), SIZE_DESC("Size (largest first)") }
    fun entries(fonts:List<Pair<File,List<SoundFontPresets.Preset>>>,displayName:(File)->String={it.name}):List<Entry> = fonts.flatMap { (file,presets) ->
        val bytes=file.length(); val modified=file.lastModified()
        val path=displayName(file)
        presets.map { Entry(file,it,bytes,modified,path) }
    }
    fun categories(entries:List<Entry>):List<String> =
        (InstrumentLabels.knownCategories()+com.musicstudiopro.AdvancedStemPipeline.allTargets.map { InstrumentLabels.category(it) }+entries.map { it.category }).distinct().sortedWith(compareBy<String>({InstrumentLabels.iconForCategory(it)==InstrumentLabels.FALLBACK_ICON},{it.lowercase(Locale.ROOT)},{it}))
    const val BATCH_SIZE=30
    /** The UI virtualizes rows and extends the exposed range near its end. */
    fun nextVisibleCount(total:Int,shown:Int,lastVisible:Int):Int {
        require(total>=0 && shown in 0..total)
        if(shown==0 || (shown<total && lastVisible>=shown-5)) return minOf(total,shown+BATCH_SIZE)
        return shown
    }
    fun filter(entries:List<Entry>,query:String,category:String?=null,file:File?=null,sort:Sort=Sort.NAME_ASC):List<Entry> {
        val words=InstrumentLabels.normalize(query).split(" ").filter { it.isNotEmpty() }
        val found=entries.filter { e ->
            (file==null || e.file==file) && (category==null || e.category==category) &&
                words.all { e.searchable.contains(it) }
        }
        val byName=compareBy<Entry>({it.preset.name.lowercase(Locale.ROOT)},{it.file.name.lowercase(Locale.ROOT)},{it.file.absolutePath},{it.preset.bank},{it.preset.program})
        val comparator=when(sort) {
            Sort.NAME_ASC->byName;Sort.NAME_DESC->byName.reversed()
            Sort.DATE_DESC->compareByDescending<Entry>{it.modified}.then(byName)
            Sort.DATE_ASC->compareBy<Entry>{it.modified}.then(byName)
            Sort.SIZE_ASC->compareBy<Entry>{it.bytes}.then(byName)
            Sort.SIZE_DESC->compareByDescending<Entry>{it.bytes}.then(byName)
        }
        return found.sortedWith(compareBy<Entry>{it.icon==InstrumentLabels.FALLBACK_ICON}.then(comparator))
    }
}
