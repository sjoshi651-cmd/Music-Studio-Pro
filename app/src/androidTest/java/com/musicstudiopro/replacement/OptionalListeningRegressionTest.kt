package com.musicstudiopro.replacement

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OptionalListeningRegressionTest {
    @Test fun midiGroupIncludesAllStatusesWithoutChangingConfirmation() {
        val session = ReplacementSession(listOf("original","confirmed","pending","excluded"), true)
        val confirmed = ReplacementSession.Instrument("bank",0,1)
        val pending = ReplacementSession.Instrument("bank",0,2)
        session.select("confirmed",confirmed)
        assertTrue(session.previewRendered(session.previewTicket("confirmed")))
        session.confirm("confirmed")
        session.select("pending",pending)
        val before = session.snapshot()
        assertEquals(mapOf("original" to null, "confirmed" to confirmed, "pending" to pending),
            session.groupSelection(setOf("original","confirmed","pending")))
        assertEquals(before,session.snapshot())
        assertFalse(session.readyForFinalMix())
        assertTrue(runCatching { session.finalSelection() }.isFailure)
        assertTrue(runCatching { session.groupSelection(setOf("missing")) }.isFailure)
    }

    @Test fun confirmationNeedsCurrentRenderNotPlayback() {
        val session = ReplacementSession(listOf("piano","vocals"), true)
        session.select("piano", ReplacementSession.Instrument("bank",0,1))
        val stale = session.previewTicket("piano")
        session.select("piano", ReplacementSession.Instrument("bank",0,2))
        assertFalse(session.previewRendered(stale))
        assertTrue(runCatching { session.confirm("piano") }.isFailure)
        assertTrue(session.previewRendered(session.previewTicket("piano")))
        session.confirm("piano")
        assertTrue(session.readyForFinalMix())
        assertNull(session.finalSelection()["vocals"])
        session.select("piano", ReplacementSession.Instrument("bank",0,3))
        assertFalse(session.readyForFinalMix())
    }

    @Test fun renderedMixCanExportWithoutPlaybackButStaleMixCannot() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "optional-listening-"+UUID.randomUUID())
        check(root.mkdirs())
        try {
            val pcm = File(root,"source.pcm").apply { writeBytes(ByteArray(44100*4)) }
            val wav = FullTrackRenderer(File(root,"mix")).render(listOf(PcmMixRenderer.Track(pcm)),44100,44100)
            val session = ReplacementSession(listOf("piano"), true)
            session.select("piano", ReplacementSession.Instrument("bank",0,1))
            val preview = FullMixPreview(session,1000)
            val request = preview.request()
            assertFalse(preview.readyForExport())
            assertTrue(preview.accept(FullMixPreview.Result(request,wav,1000)))
            assertFalse(preview.readyForExport())
            preview.confirm("piano")
            assertTrue(preview.readyForExport())
            assertEquals(wav,preview.exportSource())
            session.select("piano", ReplacementSession.Instrument("bank",0,2))
            assertFalse(preview.readyForExport())
            assertTrue(runCatching { preview.exportSource() }.isFailure)
        } finally { root.deleteRecursively() }
    }
}
