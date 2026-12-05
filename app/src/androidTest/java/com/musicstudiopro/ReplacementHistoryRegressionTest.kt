package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.replacement.ReplacementSession
import com.musicstudiopro.replacement.ReplacementHistoryStore
import com.musicstudiopro.replacement.FullMixPreview
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ReplacementHistoryRegressionTest {
    private val a = ReplacementSession.Instrument("font.sf2", 0, 1)
    private val b = ReplacementSession.Instrument("font.sf2", 0, 2)

    @Test fun historyRoundTripPreservesUndoRedo() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "history-test-"+java.util.UUID.randomUUID())
        try {
            val store = ReplacementHistoryStore(dir)
            val key = "a".repeat(64)
            val session = ReplacementSession(listOf("bass"))
            session.select("bass", a)
            session.select("bass", b)
            assertTrue(session.undo())
            store.save(key, session.history())
            val restored = ReplacementSession(listOf("bass"))
            restored.restoreHistory(requireNotNull(store.load(key)))
            assertEquals(a, restored.snapshot().single().instrument)
            assertTrue(restored.redo())
            assertEquals(b, restored.snapshot().single().instrument)
            assertTrue(restored.undo())
            assertEquals(a, restored.snapshot().single().instrument)
            assertNull(store.load("b".repeat(64)))
        } finally { dir.deleteRecursively() }
    }

    @Test fun changedSelectionInvalidatesRenderedPreview() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("preview-test-", ".wav", context.cacheDir)
        try {
            file.writeBytes(byteArrayOf(1))
            val session = ReplacementSession(listOf("bass"))
            session.select("bass", a)
            val preview = FullMixPreview(session, 1000)
            val request = preview.request()
            assertTrue(preview.accept(FullMixPreview.Result(request, file, 1000)))
            assertTrue(preview.playbackHeard(request.generation))
            preview.confirm("bass")
            assertTrue(preview.readyForExport())
            session.select("bass", b)
            assertNull(preview.playable())
            assertFalse(preview.readyForExport())
            assertFalse(preview.playbackHeard(request.generation))
        } finally { file.delete() }
    }

    @Test fun confirmationPreservesRedoAndUndo() {
        val session = ReplacementSession(listOf("bass"))
        session.select("bass", a)
        session.select("bass", b)
        assertTrue(session.undo())
        assertTrue(session.previewCompleted(session.previewTicket("bass")))
        session.confirm("bass")
        assertTrue(session.readyForFinalMix())
        assertTrue(session.redo())
        assertEquals(b, session.snapshot().single().instrument)
        assertFalse(session.readyForFinalMix())
        assertTrue(session.undo())
        assertEquals(a, session.snapshot().single().instrument)
        assertFalse(session.readyForFinalMix())
    }

    @Test fun restoredReplacementRequiresNewPreview() {
        val session = ReplacementSession(listOf("bass"))
        session.select("bass", a)
        val ticket = session.previewTicket("bass")
        assertTrue(session.previewCompleted(ticket))
        session.confirm("bass")
        val history = session.history()
        session.restoreHistory(history)
        assertFalse(session.readyForFinalMix())
        assertFalse(session.previewCompleted(ticket))
    }
}
