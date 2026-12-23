package com.musicstudiopro.sfz

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToLong

/** Zoomable sample-frame timeline. Original/midi/measured audio are distinct
 * tracks. A drag changes the MIDI trigger, never the original audio. */
internal class DrumHitTimelineView(context:Context,initial:DrumHitTiming.Plan,
    private val onMove:(Int,Long,Long?)->Unit,
    private val onSelection:(Long?,Int?)->Unit):View(context){
    private val density=resources.displayMetrics.density
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private var plan=initial
    private var actual=LongArray(0)
    private var actualReady=false
    private var missingAudio=LongArray(0)
    private var starts=0L
    private var span=minOf(plan.frames,88200L)
    private var selectedId:Int?=null
    private var sourceSelected:Long?=null
    private var drag:Int?=null
    private var dragStart=0L
    private var dragObserved=0L
    private var dragTo=0L
    private var moved=false
    private var downX=0f
    private var dragActual=false
    private fun dp(v:Float)=v*density
    private val plotLeft get()=dp(13f)
    private val plotRight get()=(width-dp(13f)).coerceAtLeast(plotLeft+1)
    fun setTimeline(newPlan:DrumHitTiming.Plan,measured:LongArray?=null){
        plan=newPlan;actual=measured?:LongArray(0);actualReady=measured!=null
        missingAudio=if(measured!=null)DrumHitTiming.differences(plan.anchors,actual).missing else LongArray(0)
        if(selectedId!=null&&plan.hits.none{it.id==selectedId})selectedId=null
        invalidate()
    }
    fun setWindow(start:Long,frames:Long){
        span=frames.coerceIn(1L,plan.frames)
        starts=start.coerceIn(0L,(plan.frames-span).coerceAtLeast(0))
        invalidate()
    }
    fun selectHit(id:Int?){selectedId=id;sourceSelected=plan.hits.firstOrNull{it.id==id}?.original;invalidate()}
    fun focus(frame:Long?,id:Int?){sourceSelected=frame;selectedId=id;invalidate()}
    private fun x(frame:Long)=plotLeft+(frame-starts).toDouble().div(span).toFloat()*(plotRight-plotLeft)
    private fun frame(x:Float)=(starts+((x-plotLeft)/(plotRight-plotLeft)*span).roundToLong()).coerceIn(0,plan.frames-1)
    private fun visible(f:Long)=f>=starts&&f<=starts+span
    private fun drawText(c:Canvas,t:String,x:Float,y:Float,color:Int=Color.WHITE){
        paint.color=color;paint.textSize=dp(11f);paint.strokeWidth=dp(1f);c.drawText(t,x,dp(y),paint)
    }
    private fun line(c:Canvas,a:Float,b:Float,y:Float,color:Int){
        paint.color=color;paint.strokeWidth=dp(1f);c.drawLine(a,dp(y),b,dp(y),paint)
    }
    private fun marker(c:Canvas,f:Long,y:Float,color:Int,selected:Boolean=false){
        if(!visible(f))return
        val x=x(f)
        paint.color=color;paint.strokeWidth=dp(if(selected)3.5f else 2f)
        c.drawLine(x,dp(y-11),x,dp(y+11),paint)
        c.drawCircle(x,dp(y),dp(if(selected)5f else 3f),paint)
    }
    override fun onDraw(c:Canvas){
        super.onDraw(c)
        c.drawColor(Color.rgb(23,27,32))
        val green=Color.rgb(95,224,158);val blue=Color.rgb(103,175,255);val gold=Color.rgb(249,188,93)
        drawText(c,"Original detected hits",plotLeft,15f,green)
        drawText(c,"SFZ triggers • drag",plotLeft,63f,blue)
        drawText(c,if(actualReady)"Measured SFZ audio • drag matched hit" else "Measured SFZ audio • preview first",plotLeft,111f,gold)
        for(y in listOf(35f,83f,131f))line(c,plotLeft,plotRight,y,Color.rgb(89,99,109))
        c.save();c.clipRect(plotLeft,dp(20f),plotRight,dp(148f))
        // Binary-search visible ranges rather than drawing every hit in a song.
        fun range(xs:LongArray,action:(Long)->Unit){
            var i=xs.binarySearch(starts).let{if(it>=0)it else -it-1}
            while(i<xs.size&&xs[i]<=starts+span){action(xs[i]);i++}
        }
        range(plan.anchors){f->
            paint.color=Color.rgb(52,65,66);paint.strokeWidth=dp(1f)
            c.drawLine(x(f),dp(23f),x(f),dp(143f),paint)
            marker(c,f,35f,green,f==sourceSelected)
        }
        var lo=0;var hi=plan.hits.size
        while(lo<hi){val m=(lo+hi)/2;if(plan.hits[m].frame<starts)lo=m+1 else hi=m}
        var i=lo
        while(i<plan.hits.size&&plan.hits[i].frame<=starts+span){
            val h=plan.hits[i++]
            if(h.id!=drag)marker(c,h.frame,83f,if(h.original==null)Color.rgb(242,113,113) else blue,h.id==selectedId)
        }
        range(actual){f->marker(c,f,131f,gold)}
        // Red crosses below the audio lane denote missing verification, not
        // synthetic audio onsets. Makes Next mismatch visible at any zoom.
        range(missingAudio){f->
            val px=x(f);paint.color=Color.rgb(242,113,113);paint.strokeWidth=dp(2f)
            c.drawLine(px-dp(3f),dp(139f),px+dp(3f),dp(145f),paint)
            c.drawLine(px+dp(3f),dp(139f),px-dp(3f),dp(145f),paint)
        }
        if(drag!=null)marker(c,dragTo,if(dragActual)131f else 83f,Color.WHITE,true)
        c.restore()
        for(j in 0..4){
            val f=starts+span*j/4
            val label=String.format(java.util.Locale.US,"%.2fs",f/44100.0)
            val px=(x(f)-dp(12f)).coerceIn(plotLeft,(plotRight-dp(34f)).coerceAtLeast(plotLeft))
            drawText(c,label,px,161f,Color.LTGRAY)
        }
    }
    override fun onTouchEvent(e:MotionEvent):Boolean{
        if(!isEnabled)return false
        val f=frame(e.x)
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN->{
                downX=e.x;moved=false
                if(e.y in dp(20f)..dp(49f)){
                    val i=DrumHitTiming.nearest(plan.anchors,f)?:return false
                    val at=plan.anchors[i]
                    if(!visible(at)||abs(x(at)-e.x)>dp(17f))return false
                    sourceSelected=at;selectedId=null;onSelection(at,null);invalidate()
                    performClick();return true
                }
                val measured=e.y in dp(115f)..dp(147f)
                if(!measured&&e.y !in dp(67f)..dp(100f))return false
                val observed=if(measured){
                    val i=DrumHitTiming.nearest(actual,f)?:return false
                    actual[i].takeIf{visible(it)&&abs(x(it)-e.x)<=dp(17f)}?:return false
                }else f
                // Use deterministic nearest trigger; display the note in the
                // inspector. Repeated taps at simultaneous notes cycle voices.
                val candidates=plan.hits.filter{visible(it.frame)&&
                    (if(measured)abs(it.frame-observed)<=1764L else abs(x(it.frame)-e.x)<=dp(17f))}
                val closest=candidates.minOfOrNull{abs(it.frame-observed)}?:return false
                val tied=candidates.filter{abs(it.frame-observed)==closest}
                val hit=tied.getOrNull(tied.indexOfFirst{it.id==selectedId}.let{if(it<0)0 else (it+1)%tied.size})?:return false
                drag=hit.id;selectedId=hit.id;sourceSelected=hit.original
                dragStart=hit.frame;dragObserved=if(measured)observed else hit.frame;dragTo=dragObserved;dragActual=measured
                parent?.requestDisallowInterceptTouchEvent(true)
                onSelection(sourceSelected,selectedId);invalidate();return true
            }
            MotionEvent.ACTION_MOVE->{
                if(drag==null)return false
                moved=moved||abs(e.x-downX)>dp(2f)
                dragTo=f;invalidate();return true
            }
            MotionEvent.ACTION_UP->{
                val id=drag
                if(id!=null){
                    if(moved||abs(e.x-downX)>dp(2f)){
                        val near=DrumHitTiming.nearest(plan.anchors,f)?.let{plan.anchors[it]}
                            ?.takeIf{abs(it-f)<=882L}
                        val target=near?:f
                        val schedule=if(dragActual)dragStart+target-dragObserved else target
                        onMove(id,schedule,near)
                    }else performClick()
                    drag=null;parent?.requestDisallowInterceptTouchEvent(false);invalidate();return true
                }
                return true
            }
            MotionEvent.ACTION_CANCEL->{drag=null;parent?.requestDisallowInterceptTouchEvent(false);invalidate();return true}
        }
        return true
    }
    override fun performClick():Boolean{super.performClick();return true}
}
