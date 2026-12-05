package com.musicstudiopro

import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.replacement.ReplacementPresetCatalog
import com.musicstudiopro.soundpacks.SoundFontPresets
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class RenamedSoundFontRegressionTest {
    private fun sandbox(block: (File) -> Unit) {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "sf-regression-" + java.util.UUID.randomUUID())
        check(dir.mkdirs())
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    // Minimal RIFF fixture accepted by the preset reader; not a playable SoundFont.
    private fun fixture(file: File, name: String = "Test Piano") {
        val b = ByteBuffer.allocate(108).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(s: String) { b.put(s.toByteArray(Charsets.US_ASCII)) }
        fun preset(s: String) {
            b.put(s.toByteArray(Charsets.US_ASCII).copyOf(20))
            b.putShort(0); b.putShort(0); b.put(ByteArray(14))
        }
        tag("RIFF"); b.putInt(100); tag("sfbk")
        tag("LIST"); b.putInt(88); tag("pdta")
        tag("phdr"); b.putInt(76); preset(name); preset("EOP")
        file.writeBytes(b.array())
        assertEquals(name, SoundFontPresets.read(file).single().name)
    }

    @Test fun reservedNamesExcluded() = sandbox { dir ->
        val files = listOf("SSCANINDIA.sf2", "local-sscanindia.sf2", "SSCANINDIA-2.sf2")
            .map { File(dir, it).also { f -> fixture(f) } }
        assertTrue(ReplacementPresetCatalog.discover(files).entries.isEmpty())
    }

    @Test fun renamedDuplicateExcludedButSameSizeDifferentContentAllowed() = sandbox { dir ->
        val original = File(dir, "SSCANINDIA.sf2").also { fixture(it) }
        val renamed = original.copyTo(File(dir, "random-id.sf2"))
        val other = File(dir, "standard.sf2").also { fixture(it, "Other Piano") }
        assertEquals(original.length(), other.length())
        val result = ReplacementPresetCatalog.discover(listOf(renamed, other, original))
        assertEquals(listOf(other), result.entries.map { it.file })
    }

    @Test fun ordinarySoundFontRemainsSelectable() = sandbox { dir ->
        val file = File(dir, "standard.sf2").also { fixture(it) }
        val result = ReplacementPresetCatalog.discover(listOf(file))
        assertEquals(file, ReplacementPresetCatalog.choices(result, false).single().file)
    }

    @Test fun realRenamedBinaryWithoutOriginalWhenProvided() = sandbox { dir ->
        val path = InstrumentationRegistry.getArguments().getString("sscanindiaFixture")
        org.junit.Assume.assumeTrue("Supply real SF2 via sscanindiaFixture", !path.isNullOrBlank())
        val source = File(requireNotNull(path))
        assertEquals(256616602L, source.length())
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        assertEquals("50297f0182d4b67f27069ef477986b4fbc9c35a44ed4a358216512ff7e96d42d",
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
        val renamed = source.copyTo(File(dir, "random-import.sf2"))
        assertTrue(SoundFontPresets.read(renamed).isNotEmpty())
        val result = ReplacementPresetCatalog.discover(listOf(renamed))
        assertTrue(result.entries.isEmpty())
        assertTrue(result.rejected.isEmpty())
    }
}
