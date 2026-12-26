package com.musicstudiopro.replacement

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Prepared immutable sources; only synthesized temporary PCM is owned here. */
internal class LiveMixSource(val plan:FaderMixPlan,private val scratch:File?=null):AutoCloseable {
    override fun close(){scratch?.deleteRecursively()}
}

/** One stereo AudioTrack, one sample clock, independent gain per input.
 * No MediaPlayer synchronization drift; fader updates do not seek or flush.
 * All audio IO is on a dedicated thread; the UI only sends commands.
 */
internal class LiveMixPlayer(private val sources:List<LiveMixSource>,initialGains:Map<String,Int>,
    private val onError:(String)->Unit):AutoCloseable {
    private val frames=sources.first().plan.frames
    private val rate=44100
    private data class Jump(val frame:Long,val variant:Int)
    private val nextJump=AtomicReference<Jump?>(null)
    private val gains=AtomicReference(initialGains.toMap())
    @Volatile private var variant=0
    @Volatile private var closed=false
    @Volatile private var requestedPlaying=true
    @Volatile private var positionFrames=0L
    @Volatile private var loop:LongRange?=null
    val duration:Int get()=(frames*1000/rate).toInt()
    val currentPosition:Int get()=(positionFrames*1000/rate).toInt()
    val isPlaying:Boolean get()=requestedPlaying&&!closed
    init{require(sources.isNotEmpty()&&sources.all{it.plan.frames==frames})}
    private val thread=Thread({runAudio()},"MusicStudio-live-mixer").apply{isDaemon=true;start()}
    fun setGains(values:Map<String,Int>){gains.set(values.toMap())}
    fun pause(){requestedPlaying=false}
    fun start(){if(positionFrames>=frames)seekTo(0);requestedPlaying=true}
    fun seekTo(ms:Int){
        val frame=(ms.coerceIn(0,duration).toLong()*rate/1000).coerceIn(0,frames)
        nextJump.set(Jump(frame,variant));positionFrames=frame
    }
    fun selectVariant(index:Int){
        require(index in sources.indices)
        variant=index;nextJump.set(Jump(positionFrames.coerceAtMost(frames-1),index))
    }
    fun setLoop(bounds:IntRange?){
        loop=bounds?.let{val a=(it.first.toLong()*rate/1000).coerceIn(0,frames-1)
            val b=(it.last.toLong()*rate/1000).coerceIn(a+1,frames);a..b}
    }
    override fun close(){closed=true;requestedPlaying=false}
    private fun runAudio(){
        var output:AudioTrack?=null
        var reader:FaderMixPlan.Reader?=null
        try{
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val mask=AudioFormat.CHANNEL_OUT_STEREO
            val min=AudioTrack.getMinBufferSize(rate,mask,AudioFormat.ENCODING_PCM_16BIT)
            check(min>0){"Audio output unavailable"}
            val track=AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build())
                .setBufferSizeInBytes(maxOf(min,4096)).setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            output=track;check(track.state==AudioTrack.STATE_INITIALIZED){"Live audio initialization failed"}
            reader=sources[0].plan.reader()
            val block=ShortArray(FaderMixPlan.BLOCK*2)
            var base=0L;var written=0L;var cursor=0L;var headBase=0L
            var blockSize=0;var blockOffset=0;var started=false
            fun head()=track.playbackHeadPosition.toLong() and 0xffffffffL
            fun audible()=(base+(head()-headBase).coerceAtLeast(0)).coerceIn(base,written)
            fun jump(at:Long,index:Int){
                if(started){track.pause();started=false}
                track.flush()
                reader?.close();reader=sources[index].plan.reader()
                base=at;written=at;cursor=at;headBase=head();blockSize=0;blockOffset=0
                positionFrames=at
            }
            while(!closed){
                nextJump.getAndSet(null)?.let{jump(it.frame,it.variant)}
                positionFrames=audible()
                if(!requestedPlaying){
                    if(started){track.pause();started=false}
                    Thread.sleep(8);continue
                }
                val end=loop?.last?:frames
                if(cursor>=end&&blockOffset>=blockSize){
                    if(!started&&written>positionFrames){track.play();started=true}
                    if(positionFrames>=written){
                        val bounds=loop
                        if(bounds!=null){jump(bounds.first,variant);continue}
                        if(started){track.pause();started=false}
                        requestedPlaying=false;positionFrames=frames
                    }else Thread.sleep(4)
                    continue
                }
                if(blockOffset>=blockSize){
                    val n=minOf(FaderMixPlan.BLOCK.toLong(),end-cursor).toInt()
                    if(n<=0){Thread.sleep(4);continue}
                    requireNotNull(reader).read(cursor,n,gains.get(),block)
                    blockSize=n*2;blockOffset=0;cursor+=n
                }
                val n=track.write(block,blockOffset,blockSize-blockOffset,AudioTrack.WRITE_NON_BLOCKING)
                check(n>=0){"Live audio output failed ($n)"}
                check(n%2==0){"Stereo audio frame was split"}
                blockOffset+=n;written+=n/2
                if(!started&&written>positionFrames){track.play();started=true}
                if(n==0)Thread.sleep(3)
            }
        }catch(e:Throwable){if(!closed){requestedPlaying=false;onError(e.message?:"Live playback failed")}}
        finally{
            closed=true;requestedPlaying=false
            runCatching{reader?.close()}
            runCatching{output?.pause()};runCatching{output?.flush()};runCatching{output?.release()}
            sources.forEach{runCatching{it.close()}}
        }
    }
}
