package com.musicstudiopro.bollywood

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToLong
import kotlin.math.abs

/** Time placement view; bars represent audible duration, not measured waveforms. */
class BollywoodTimelineView(context: Context, private val durationMs: Long,
    private val edit: (BollywoodLayerSession.Layer) -> Unit,
    private val move: (BollywoodLayerSession.Layer) -> Unit): View(context) {
    private var layers = emptyList<BollywoodLayerSession.Layer>()
    private var names = emptyList<String>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val colors = intArrayOf(0xff0d9488.toInt(),0xff2563eb.toInt(),0xff9333ea.toInt(),0xffb45309.toInt())
    private var active: BollywoodLayerSession.Layer? = null
    private var draft: BollywoodLayerSession.Layer? = null
    private var downX = 0f
    private var mode = 0
    private var dragged = false
    private fun dp(v: Float) = v*density
    private val left get() = minOf(dp(115f),width*0.35f)
    private val span get() = (width-left-dp(8f)).coerceAtLeast(1f)
    private fun x(ms: Long) = left+span*(ms.toDouble()/durationMs).toFloat()
    private fun audibleEnd(layer: BollywoodLayerSession.Layer): Long {
        val cycle = if (layer.targetBpm != null && layer.sourceBpm != null)
            layer.cycleMs*layer.sourceBpm/layer.targetBpm else layer.cycleMs.toDouble()
        return if (layer.repeat) layer.endMs else minOf(layer.endMs,layer.startMs+cycle.roundToLong())
    }
    fun setLayers(items: List<BollywoodLayerSession.Layer>, labels: List<String>) {
        layers=items.toList(); names=labels.toList()
        contentDescription="Sound timeline. "+items.mapIndexed { i,l -> "${labels.getOrElse(i){ "Sound" }} ${l.startMs} to ${l.endMs} milliseconds" }.joinToString("; ")
        requestLayout(); invalidate()
    }
    override fun onMeasure(w: Int,h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w),resolveSize(dp(32f+44f*(layers.size+1)).toInt(),h))
    }
    private fun time(ms: Long): String {
        val sec=ms/1000
        return "%d:%02d".format(java.util.Locale.ROOT,sec/60,sec%60)
    }
    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        paint.color=Color.rgb(248,250,252)
        c.drawRect(0f,0f,width.toFloat(),height.toFloat(),paint)
        paint.textSize=dp(10f)
        for(i in 0..4) {
            val px=left+span*i/4
            paint.color=0xffcbd5e1.toInt()
            c.drawLine(px,dp(22f),px,height.toFloat(),paint)
            paint.color=0xff334155.toInt()
            paint.textAlign=if(i==0) Paint.Align.LEFT else if(i==4) Paint.Align.RIGHT else Paint.Align.CENTER
            c.drawText(time(durationMs*i/4),px,dp(15f),paint)
        }
        paint.textAlign=Paint.Align.LEFT
        fun row(index: Int,name: String,start: Long,end: Long,color: Int,audible: Long) {
            val top=dp(29f+44f*index)
            paint.color=0xff334155.toInt(); paint.textSize=dp(11f)
            val fitted=android.text.TextUtils.ellipsize(name,android.text.TextPaint(paint), (left-dp(8f)).coerceAtLeast(1f),android.text.TextUtils.TruncateAt.END)
            c.drawText(fitted.toString(),dp(4f),top+dp(19f),paint)
            paint.color=0xffe2e8f0.toInt()
            c.drawRoundRect(left,top,left+span,top+dp(30f),dp(4f),dp(4f),paint)
            paint.color=color
            c.drawRoundRect(x(start),top,x(end),top+dp(30f),dp(4f),dp(4f),paint)
            if(audible<end) {
                paint.color=0x99ffffff.toInt()
                c.drawRect(x(audible),top,x(end),top+dp(30f),paint)
            }
            if(index>0) {
                paint.color=Color.WHITE
                c.drawLine(x(start)+dp(2f),top+dp(7f),x(start)+dp(2f),top+dp(23f),paint)
                c.drawLine(x(end)-dp(2f),top+dp(7f),x(end)-dp(2f),top+dp(23f),paint)
            }
        }
        row(0,"Replaced song",0,durationMs,0xff64748b.toInt(),durationMs)
        layers.forEachIndexed { i,l ->
            val v=draft?.takeIf{it.id==l.id} ?: l
            row(i+1,names.getOrElse(i){"Sound"},v.startMs,v.endMs,colors[i%colors.size],audibleEnd(v))
        }
    }
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when(e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val i=((e.y-dp(29f))/dp(44f)).toInt()-1
                val l=layers.getOrNull(i) ?: return false
                if(e.x<x(l.startMs)-dp(12f) || e.x>x(l.endMs)+dp(12f)) return false
                active=l; draft=l; downX=e.x; dragged=false
                mode=when {
                    abs(e.x-x(l.startMs))<dp(10f) && abs(e.x-x(l.startMs))<=abs(e.x-x(l.endMs)) -> -1
                    abs(e.x-x(l.endMs))<dp(10f) -> 1
                    else -> 0
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val l=active ?: return false
                val delta=((e.x-downX)/span*durationMs).roundToLong()
                if(abs(e.x-downX)>dp(5f)) dragged=true
                if(dragged) {
                    draft=when(mode) {
                        -1 -> l.copy(startMs=(l.startMs+delta).coerceIn(0,l.endMs-1))
                        1 -> l.copy(endMs=(l.endMs+delta).coerceIn(l.startMs+1,durationMs))
                        else -> {
                            val start=(l.startMs+delta).coerceIn(0,durationMs-(l.endMs-l.startMs))
                            l.copy(startMs=start,endMs=start+l.endMs-l.startMs)
                        }
                    }
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val l=active ?: return false
                val next=draft ?: l
                active=null; draft=null
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                if(dragged) { if(next!=l) move(next) } else { performClick(); edit(l) }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                active=null; draft=null; parent?.requestDisallowInterceptTouchEvent(false); invalidate()
                return true
            }
        }
        return active!=null
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}
