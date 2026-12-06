package com.musicstudiopro

import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.bollywood.BollywoodLayerSession
import com.musicstudiopro.bollywood.BollywoodTimelineView
import android.view.MotionEvent
import android.view.View
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test

class BollywoodTimelineRegressionTest {
    @Test fun dragTrimCancelAndUndo() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val density = context.resources.displayMetrics.density
            val session = BollywoodLayerSession(120000)
            val first = BollywoodLayerSession.Layer(bank=0,program=0,startMs=30000,endMs=60000)
            session.add(first)
            var tapped: String? = null
            val view = BollywoodTimelineView(context,session.durationMs,{ tapped=it.id },{ session.update(it) })
            val width = (400*density).toInt()
            view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            view.layout(0,0,width,view.measuredHeight)
            val left = minOf(115*density,width*0.35f)
            val span = width-left-8*density
            fun x(ms: Long) = left+span*(ms.toDouble()/session.durationMs).toFloat()
            val y = 85*density
            fun refresh() { view.setLayers(session.snapshot(),listOf("Test sound")) }
            fun gesture(start: Long,end: Long,cancel:Boolean=false) {
                val now=SystemClock.uptimeMillis()
                fun send(action:Int, at:Long) {
                    val event=MotionEvent.obtain(now,SystemClock.uptimeMillis(),action,x(at),y,0)
                    try { assertTrue(view.onTouchEvent(event)) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN,start)
                if(start!=end) send(MotionEvent.ACTION_MOVE,end)
                send(if(cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP,end)
                refresh()
            }
            refresh()
            gesture(45000,45000)
            assertEquals(first.id,tapped)
            val before = session.revision
            gesture(45000,60000,true)
            assertEquals(before,session.revision)
            assertEquals(first,session.snapshot().single())
            gesture(45000,60000)
            val moved = session.snapshot().single()
            assertEquals(45000.0,moved.startMs.toDouble(),5.0)
            assertEquals(30000L,moved.endMs-moved.startMs)
            gesture(moved.endMs,moved.endMs+10000)
            val trimmed = session.snapshot().single()
            assertEquals(moved.startMs,trimmed.startMs)
            assertEquals((moved.endMs+10000).toDouble(),trimmed.endMs.toDouble(),5.0)
            assertTrue(session.undo())
            assertEquals(moved,session.snapshot().single())
            assertTrue(session.undo())
            assertEquals(first,session.snapshot().single())
            assertTrue(session.redo())
            assertEquals(moved,session.snapshot().single())
        }
    }
}
