package com.musicstudiopro.soundpacks

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SoundFontManagerRegressionTest {
    @Test fun bulkUninstallOnlySelectedCopiesAndLimit() {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val prefix="sf-bulk-"+UUID.randomUUID()
        val dir=File(target.cacheDir,prefix).apply { check(mkdirs()) }
        val context=object:ContextWrapper(target) {
            override fun getFilesDir():File=dir
            override fun getExternalFilesDirs(type:String?):Array<File> = emptyArray()
            override fun getSharedPreferences(name:String,mode:Int)=target.getSharedPreferences("$prefix-$name",mode)
        }
        try {
            val manager=SoundPackManager(context)
            val header=byteArrayOf(82,73,70,70,4,0,0,0,115,102,98,107)
            val source=File(dir,"original.sf2").apply { writeBytes(header) }
            val a=source.inputStream().use { manager.importLocal(it,"a","a.sf2") }
            val b=manager.importLocal(header.inputStream(),"b","b.sf2")
            val keep=manager.importLocal(header.inputStream(),"keep","keep.sf2")
            val result=manager.uninstallSelected(listOf(a,b,a,source))
            assertEquals(2,result.removed.size);assertEquals(1,result.failed.size)
            assertFalse(a.exists());assertFalse(b.exists());assertTrue(keep.exists())
            assertArrayEquals(header,source.readBytes())
            assertEquals(1_500_000_000L,SoundPackManager.MAX_BYTES)
            SoundPackManager.requireImportSize(null)
            SoundPackManager.requireImportSize(SoundPackManager.MAX_BYTES)
            assertTrue(runCatching { SoundPackManager.requireImportSize(SoundPackManager.MAX_BYTES+1) }.isFailure)
        } finally {
            dir.deleteRecursively()
            target.deleteSharedPreferences("$prefix-model-storage")
            target.deleteSharedPreferences("$prefix-reserved-soundfont-identities")
        }
    }
    @Test fun renameUninstallAndReservedIdentity() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "sf-manager-" + UUID.randomUUID()
        val dir = File(target.cacheDir, prefix).apply { check(mkdirs()) }
        val context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = dir
            override fun getExternalFilesDirs(type: String?): Array<File> = emptyArray()
            override fun getSharedPreferences(name: String, mode: Int) =
                target.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val manager = SoundPackManager(context)
            val header = byteArrayOf(82,73,70,70,4,0,0,0,115,102,98,107)
            val bank = manager.importLocal(header.inputStream(), "piano", "piano.sf2")
            val renamed = manager.rename(bank, "Grand Piano.sf2")
            assertEquals("Grand Piano.sf2", renamed.name)
            assertArrayEquals(header, renamed.readBytes())
            assertFalse(bank.exists())
            assertTrue(runCatching { manager.rename(renamed, "../escape") }.isFailure)
            val other = manager.importLocal(header.inputStream(), "other", "other.sf2")
            assertTrue(runCatching { manager.rename(other, "Grand Piano") }.isFailure)
            val reservedBytes = header + byteArrayOf(1,2,3)
            val reserved = manager.importLocal(reservedBytes.inputStream(), "indian", "SSCANINDIA.sf2")
            val reservedRenamed = manager.rename(reserved, "Indian bank")
            assertTrue(SoundFontPresets.isReservedName(reservedRenamed.name))
            assertFalse(ReservedSoundFonts(context).allows(reservedRenamed))
            assertArrayEquals(reservedBytes, reservedRenamed.readBytes())
            assertEquals(renamed.name, manager.uninstall(renamed))
            assertFalse(renamed.exists())
            assertTrue(other.exists())
            val outside = File(dir, "outside.sf2").apply { writeBytes(header) }
            assertTrue(runCatching { manager.uninstall(outside) }.isFailure)
            assertTrue(outside.exists())
        } finally {
            dir.deleteRecursively()
            target.deleteSharedPreferences("$prefix-model-storage")
            target.deleteSharedPreferences("$prefix-reserved-soundfont-identities")
        }
    }
}
