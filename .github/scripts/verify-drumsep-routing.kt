import com.musicstudiopro.sfz.*
import com.musicstudiopro.replacement.AlignedWav
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun audio(file:File,frames:Int,hits:List<Pair<Int,Int>>){
    val b=ByteBuffer.allocate(44+4*frames).order(ByteOrder.LITTLE_ENDIAN)
    fun tag(s:String){b.put(s.toByteArray(Charsets.US_ASCII))}
    tag("RIFF");b.putInt(36+4*frames);tag("WAVEfmt ");b.putInt(16)
    b.putShort(1);b.putShort(2);b.putInt(44100);b.putInt(176400)
    b.putShort(4);b.putShort(16);tag("data");b.putInt(4*frames)
    val samples=ShortArray(frames)
    for((at,value) in hits)for(i in 0 until 320){
        if(at+i<frames)samples[at+i]=(value*kotlin.math.cos(i*.33)*kotlin.math.exp(-i/65.0)).toInt().toShort()
    }
    for(s in samples){b.putShort(s);b.putShort(s)}
    file.writeBytes(b.array())
}
fun main(args:Array<String>){
    val dir=File(args.single());check(dir.mkdirs())
    val parent=File(dir,"parent.wav")
    val children=listOf("kick","snare","toms","hh","cymbals","drums_residual").associateWith{File(dir,it+".wav")}
    val route=DrumStemRouting(children,parent)
    val whole=File(dir,"whole-sfz.wav")
    val kick=File(dir,"rock.wav");val snare=File(dir,"studio.wav")
    val overrides=mapOf("drums" to whole,"kick" to kick,"snare" to snare)
    check(route.route(true,setOf("drums"),overrides)==mapOf("drums" to whole))
    check(route.route(false,children.keys,overrides)["kick"]==kick)
    check(route.route(false,children.keys,overrides)["snare"]==snare)
    check("drums" !in route.route(false,children.keys,overrides))
    check(runCatching{route.route(true,setOf("drums","kick"),overrides)}.isFailure)
    check(runCatching{route.route(false,setOf("drums","kick"),overrides)}.isFailure)
    check(route.persistedIncluded(true,setOf("kick"))==children.keys)
    check(DrumStemPolicy.notes("hh")==setOf(42)&&DrumStemPolicy.notes("cymbals")==setOf(51,53,49))
    val frames=44100*4
    val src=File(dir,"residual.wav");val sibling=File(dir,"sibling.wav")
    val one=22050;val overlap=66150;val unknown=110250
    audio(src,frames,listOf(one to 18000,overlap to 17000,unknown to 12000))
    audio(sibling,frames,listOf(overlap to 22000))
    val events=listOf(DrumMidi.Event(one.toLong(),38,90,true),DrumMidi.Event(overlap.toLong(),36,90,true))
    val plan=DrumResidualReplacement.plan(src,DrumRhythmAlignment.analyze(src),events,
        listOf(DrumRhythmAlignment.analyze(sibling)))
    check(plan.windows.size==1&&plan.windows.single().hit.frame==one.toLong())
    val raw=File(dir,"samples.wav");val out=File(dir,"result.wav")
    audio(raw,frames,listOf(one to 25000,overlap to 24000,unknown to 23000))
    val source=src.readBytes()
    DrumResidualReplacement.compose(src,raw,out,plan)
    check(AlignedWav.valid(out,44100,frames.toLong()))
    val result=out.readBytes()
    val start=(44+plan.windows.single().start*4).toInt()
    val end=(44+plan.windows.single().end*4).toInt()
    check(source.copyOfRange(0,start).contentEquals(result.copyOfRange(0,start)))
    check(source.copyOfRange(end,source.size).contentEquals(result.copyOfRange(end,result.size)))
    check(!source.copyOfRange(start,end).contentEquals(result.copyOfRange(start,end)))
    check(source.contentEquals(src.readBytes()))
    check(runCatching{
        DrumResidualReplacement.plan(src,DrumRhythmAlignment.analyze(src),events.drop(1),listOf(DrumRhythmAlignment.analyze(sibling)))
    }.isFailure)
    println("DRUMSEP_EXCLUSIVE_ROUTING_AND_RESIDUAL PASS")
    val irregular=longArrayOf(5000,19000,20900,38900,79000)
    val rhythm=DrumRhythmAlignment.Profile(100000,irregular,emptyList(),floatArrayOf(.8f,.4f,.3f,.7f,.6f))
    val detected=listOf(DrumMidi.Event(5400,38,100,true),DrumMidi.Event(19200,38,63,true),DrumMidi.Event(79300,38,86,true))
    val snapped=DrumHitTiming.prepare(rhythm,detected,"snare").lock()
    check(snapped.hits.map{it.frame}.toLongArray().contentEquals(irregular))
    check(snapped.hits.count{it.recovered}==2&&snapped.hits.first().velocity==100)
    check(snapped.events().filter{it.on}.map{it.frame}.toLongArray().contentEquals(irregular))
    val moved=snapped.move(snapped.hits.first().id,irregular.first()+2500)
    check(moved.hits.first().frame==7500L&&moved.lock().hits.first().frame==5000L)
    check(!DrumHitTiming.allAnchorsAudible(irregular,irregular.drop(1).toLongArray()))
    check(DrumHitTiming.allAnchorsAudible(irregular,irregular))
    check(!DrumHitTiming.allAnchorsAudible(irregular,irregular.map{it+1000}.toLongArray()))
    val wholePlan=DrumHitTiming.prepare(rhythm,detected,"drums").lock()
    check(wholePlan.missing==2&&wholePlan.hits.none{it.recovered})
    check(wholePlan.add(irregular[2],42,75).missing==1)
    val residualEditor=DrumHitTiming.prepare(DrumRhythmAlignment.analyze(src),plan.events(),"drums_residual",residual=plan).lock()
    val clamped=residualEditor.move(residualEditor.hits.single().id,frames.toLong()+100)
    check(clamped.hits.single().frame<plan.windows.single().end)
    check(residualEditor.remove(residualEditor.hits.single().id).hits.size==1)
    val musical=File(dir,"musical.wav")
    audio(musical,100000,irregular.map{it.toInt() to 18000})
    val independentlyMeasured=DrumRhythmAlignment.analyze(musical,"snare")
    check(independentlyMeasured.onsets.size==irregular.size){"Instrument detector fixture: "+independentlyMeasured.onsets.joinToString()}
    check(independentlyMeasured.onsets.toList().zip(irregular.toList()).all{(a,b)->kotlin.math.abs(a-b)<441})
    println("DRUM_HIT_TIMELINE_EXACT_INTERVALS PASS")
}
