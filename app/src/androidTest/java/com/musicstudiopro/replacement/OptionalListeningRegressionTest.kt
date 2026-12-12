package com.musicstudiopro.replacement

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import android.media.MediaPlayer
import android.os.SystemClock
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @Test fun alignedGroupMixSeeksForwardBackwardAndWhilePaused() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.cacheDir, "midi-group-seek-" + UUID.randomUUID())
        check(root.mkdirs())
        val rate = 44100
        val frames = rate * 6L
        var player: MediaPlayer? = null
        try {
            // Separate, time-marked stereo sources: every output sample must include
            // all selected tracks and none of the excluded track.
            fun pcm(name: String, value: Int): File = File(root, "$name.pcm").apply {
                val bytes = ByteArray((frames * 4).toInt())
                for (frame in 0 until frames.toInt()) {
                    val sample = value * (1 + frame / (rate * 2))
                    for (channel in 0..1) {
                        val offset = frame * 4 + channel * 2
                        bytes[offset] = sample.toByte()
                        bytes[offset + 1] = (sample shr 8).toByte()
                    }
                }
                writeBytes(bytes)
            }
            val sources = mapOf("original" to pcm("original",100),
                "confirmed" to pcm("confirmed",200), "pending" to pcm("pending",400),
                "excluded" to pcm("excluded",8000))
            val session = ReplacementSession(sources.keys.toList(), true)
            session.select("confirmed", ReplacementSession.Instrument("fixture",0,1))
            assertTrue(session.previewRendered(session.previewTicket("confirmed")))
            session.confirm("confirmed")
            session.select("pending", ReplacementSession.Instrument("fixture",0,2))
            val before = session.snapshot()
            val selected = session.groupSelection(setOf("original","confirmed","pending"))
            val wav = FullTrackRenderer(File(root,"mix")).render(
                selected.keys.map { PcmMixRenderer.Track(sources.getValue(it)) }, rate, frames)
            assertTrue(AlignedWav.valid(wav,rate,frames))
            RandomAccessFile(wav,"r").use { audio ->
                for ((seconds, expected) in listOf(0 to 700,2 to 1400,4 to 2100)) {
                    audio.seek(44L + seconds.toLong() * rate * 4)
                    repeat(2) {
                        val sample = audio.readUnsignedByte() or (audio.readUnsignedByte() shl 8)
                        assertEquals(expected, sample)
                    }
                }
            }
            // A single MediaPlayer clock seeks the entire rendered group, not separate players.
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            lateinit var p: MediaPlayer
            instrumentation.runOnMainSync {
                p = MediaPlayer()
                player = p
                p.setDataSource(wav.absolutePath)
                p.prepare()
                p.setVolume(0f,0f)
            }
            assertEquals(6000, p.duration)
            fun seek(ms: Int, playing: Boolean) {
                val completed = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    p.setOnSeekCompleteListener { completed.countDown() }
                    p.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST)
                }
                assertTrue("Seek callback at $ms", completed.await(8, TimeUnit.SECONDS))
                instrumentation.runOnMainSync {
                    assertTrue("Seek position ${p.currentPosition}, target $ms",
                        kotlin.math.abs(p.currentPosition - ms) <= 300)
                    assertEquals(playing,p.isPlaying)
                }
            }
            seek(4200,false)
            seek(600,false)
            instrumentation.runOnMainSync { p.start() }
            SystemClock.sleep(120)
            seek(3000,true)
            seek(1000,true)
            instrumentation.runOnMainSync { p.pause() }
            seek(4000,false)
            instrumentation.runOnMainSync { p.start() }
            instrumentation.runOnMainSync { p.pause(); p.seekTo(0L,MediaPlayer.SEEK_CLOSEST) }
            assertEquals(before, session.snapshot())
            assertFalse(session.readyForFinalMix())
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { player?.release() }
            root.deleteRecursively()
        }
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
