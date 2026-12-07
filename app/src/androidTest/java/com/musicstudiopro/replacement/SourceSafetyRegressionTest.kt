package com.musicstudiopro.replacement

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.MidiWriter
import com.musicstudiopro.soundpacks.SoundFontPresets
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SourceSafetyRegressionTest {
    private fun scratch(action: (File) -> Unit) {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "source-safety-test-" + UUID.randomUUID())
        check(dir.mkdirs())
        try { action(dir) } finally { dir.deleteRecursively() }
    }

    private fun le32(n: Int) = ByteArray(4) { (n ushr (8 * it)).toByte() }
    private fun chunk(tag: String, bytes: ByteArray): ByteArray =
        tag.toByteArray(Charsets.US_ASCII) + le32(bytes.size) + bytes +
            if (bytes.size % 2 == 0) ByteArray(0) else byteArrayOf(0)
    private fun sf2(name: String): ByteArray {
        val info = "INFO".toByteArray(Charsets.US_ASCII) +
            chunk("INAM", (name + "\u0000").toByteArray(Charsets.US_ASCII))
        return chunk("RIFF", "sfbk".toByteArray(Charsets.US_ASCII) + chunk("LIST",info))
    }

    @Test fun reservedSoundFontIsExcludedEvenAfterUuidRename() = scratch { dir ->
        val renamed = File(dir,"local-" + UUID.randomUUID() + ".sf2")
        renamed.writeBytes(sf2("SSCANINDIA"))
        assertFalse(SoundFontPresets.allowedForStandardReplacement(renamed))
        val marked = File(dir,"local-sscanindia-" + UUID.randomUUID() + ".sf2")
        marked.writeBytes(sf2("Other title"))
        assertFalse(SoundFontPresets.allowedForStandardReplacement(marked))
        val standard = File(dir,"normal.sf2")
        standard.writeBytes(sf2("Standard bank"))
        assertTrue(SoundFontPresets.allowedForStandardReplacement(standard))
        standard.writeBytes(byteArrayOf(0,1,2))
        assertFalse(SoundFontPresets.allowedForStandardReplacement(standard))
    }

    @Test fun originalReservedBankIdentityDoesNotDependOnLocalPreferences() {
        val pinned = "50297f0182d4b67f27069ef477986b4fbc9c35a44ed4a358216512ff7e96d42d"
        val registry = com.musicstudiopro.soundpacks.ReservedSoundFonts
        assertEquals(pinned,registry.SSCANINDIA_SHA256)
        assertEquals(256616602L,registry.SSCANINDIA_BYTES)
        assertTrue(registry.isReservedDigest(pinned))
        assertTrue(registry.isReservedDigest(pinned.uppercase(java.util.Locale.ROOT)))
        assertFalse(registry.isReservedDigest("0".repeat(64)))
    }

    @Test fun namedReservedBankDigestExcludesByteIdenticalRenamedCopy() = scratch { dir ->
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val prefix="audit-reserved-"+UUID.randomUUID()+"-"
        val context=object : android.content.ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                target.getSharedPreferences(prefix+name,mode)
        }
        try {
            val registry=com.musicstudiopro.soundpacks.ReservedSoundFonts(context)
            val original=File(dir,"SSCANINDIA.sf2").apply { writeBytes(sf2("Unique title "+UUID.randomUUID())) }
            val renamed=File(dir,"renamed.sf2")
            original.copyTo(renamed)
            assertTrue(SoundFontPresets.allowedForStandardReplacement(renamed))
            registry.rememberNamed(original.name,registry.digest(original))
            assertFalse(com.musicstudiopro.soundpacks.ReservedSoundFonts(context).allows(renamed))
            val different=File(dir,"different.sf2").apply { writeBytes(sf2("Other "+UUID.randomUUID())) }
            assertTrue(registry.allows(different))
        } finally {
            target.deleteSharedPreferences(prefix+"reserved-soundfont-identities")
        }
    }

    @Test fun generatedMidiMustHaveCompleteHeaderTrackAndEndMarker() = scratch { dir ->
        val file = File(dir,"notes.mid")
        MidiWriter.write(emptyList(),file)
        assertTrue(MidiWriter.isComplete(file))
        val valid = file.readBytes()
        file.writeBytes(valid.copyOf(valid.size-1))
        assertFalse(MidiWriter.isComplete(file))
        file.writeBytes(valid.copyOf().apply { this[lastIndex] = 1 })
        assertFalse(MidiWriter.isComplete(file))
    }

    @Test fun originalDefaultsDoNotCreateUndoHistoryAndStalePreviewCannotConfirm() {
        val session = ReplacementSession(listOf("piano","vocals"), originalsConfirmed = true)
        assertTrue(session.readyForFinalMix())
        assertFalse(session.undo())
        val first = ReplacementSession.Instrument("bank1",0,1)
        val second = ReplacementSession.Instrument("bank2",0,2)
        session.select("piano",first)
        val oldTicket = session.previewTicket("piano")
        session.select("piano",second)
        assertFalse(session.previewRendered(oldTicket))
        assertFalse(session.readyForFinalMix())
        assertTrue(runCatching { session.confirm("piano") }.isFailure)
        assertTrue(session.previewRendered(session.previewTicket("piano")))
        session.confirm("piano")
        assertTrue(session.readyForFinalMix())
        assertNull(session.finalSelection().getValue("vocals"))
        assertTrue(session.undo())
        assertFalse(session.readyForFinalMix())
    }

    @Test fun orphanCleanupOnlyRemovesOldKnownScratchPaths() = scratch { dir ->
        val now = System.currentTimeMillis()
        val old = now - 48L*60*60*1000
        val abandoned = File(dir,"replacement-work-" + UUID.randomUUID()).apply { mkdir() }
        File(abandoned,"track-0.pcm").writeBytes(byteArrayOf(1,2))
        check(abandoned.setLastModified(old))
        val active = File(dir,"group-pcm-" + UUID.randomUUID()).apply { mkdir() }
        val unrelated = File(dir,"stems").apply { mkdir() }
        val audio = File(unrelated,"original.wav").apply { writeBytes(byteArrayOf(1,2,3)) }
        check(unrelated.setLastModified(old))
        val mixes = File(dir,"replacement-full-mixes").apply { mkdir() }
        val partial = File(mixes,"mix-123.part").apply { writeBytes(byteArrayOf(1)); check(setLastModified(old)) }
        val complete = File(mixes,"final.wav").apply { writeBytes(byteArrayOf(1)); check(setLastModified(old)) }
        assertEquals(2,TemporaryWorkspaces.cleanup(dir,now))
        assertFalse(abandoned.exists())
        assertFalse(partial.exists())
        assertTrue(active.isDirectory)
        assertTrue(audio.isFile)
        assertTrue(complete.isFile)
    }
}
