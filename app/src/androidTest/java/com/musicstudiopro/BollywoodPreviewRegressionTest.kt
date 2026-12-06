package com.musicstudiopro

import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.bollywood.BollywoodPreviewPanel
import com.musicstudiopro.replacement.PreviewFileOwnership
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.DataOutputStream

class BollywoodPreviewRegressionTest {
    private fun wav(file: File, frames: Int) {
        DataOutputStream(file.outputStream().buffered()).use { out ->
            fun int(v:Int) = out.writeInt(Integer.reverseBytes(v))
            fun short(v:Int) = out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
            out.writeBytes("RIFF"); int(36+frames*4); out.writeBytes("WAVEfmt ")
            int(16); short(1); short(2); int(44100); int(176400); short(4); short(16)
            out.writeBytes("data"); int(frames*4)
            val block=ByteArray(4096*4)
            var remaining=frames
            while(remaining>0) {
                val n=minOf(remaining,4096)
                out.write(block,0,n*4); remaining-=n
            }
        }
    }

    @Test fun unconfirmedAndStalePreviewCannotExport() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=File(ins.targetContext.cacheDir,"preview-test-"+java.util.UUID.randomUUID())
        check(root.mkdirs())
        try {
            val a=File(root,"a.wav"); val b=File(root,"b.wav")
            wav(a,44100); wav(b,44100)
            ins.runOnMainSync {
                var current=true
                var exports=0
                val panel=BollywoodPreviewPanel(ins.targetContext,a,b,{current},{exports++})
                try {
                    val buttons=(0 until panel.view.childCount).mapNotNull { panel.view.getChildAt(it) as? Button }
                    val confirm=buttons.first { it.text=="Confirm Bollywood mix" }
                    val save=buttons.first { it.text=="Export final WAV" }
                    assertFalse(confirm.isEnabled)
                    assertFalse(save.isEnabled)
                    confirm.performClick(); save.performClick()
                    assertEquals(0,exports)
                    current=false
                    buttons.first { it.text.toString().startsWith("B —") }.performClick()
                    assertFalse(confirm.isEnabled)
                    assertFalse(save.isEnabled)
                    assertEquals(0,exports)
                    PreviewFileOwnership.retain(b)
                    try {
                        panel.close()
                        assertTrue(b.isFile)
                        assertTrue(a.isFile)
                        save.performClick()
                        assertEquals(0,exports)
                    } finally { PreviewFileOwnership.release(b) }
                    assertFalse(b.exists())
                } finally { panel.close() }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun mismatchedDurationRejected() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=File(ins.targetContext.cacheDir,"preview-test-"+java.util.UUID.randomUUID())
        check(root.mkdirs())
        try {
            val a=File(root,"a.wav"); val b=File(root,"b.wav")
            wav(a,44100); wav(b,22050)
            ins.runOnMainSync {
                try {
                    BollywoodPreviewPanel(ins.targetContext,a,b,{true},{ fail("Unexpected export") }).close()
                    fail("Expected duration rejection")
                } catch (_: IllegalArgumentException) {
                    assertTrue(a.isFile)
                    assertTrue(b.isFile)
                }
            }
        } finally { root.deleteRecursively() }
    }
}
