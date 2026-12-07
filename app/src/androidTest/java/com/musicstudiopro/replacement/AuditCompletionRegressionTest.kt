package com.musicstudiopro.replacement

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.AdvancedStemPipeline
import com.musicstudiopro.BasicPitchEngine
import com.musicstudiopro.DriveRoformerDownloads
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.math.*

@RunWith(AndroidJUnit4::class)
class AuditCompletionRegressionTest {
    @Test fun allCatalogTargetsHaveRoutesAndConflictsAreRejected() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val catalog=context.assets.open("private-model-catalog.json").bufferedReader().use { DriveRoformerDownloads.parseCatalog(it.readText()) }
        assertEquals(53,catalog.size)
        assertEquals(catalog.map { it.target }.toSet(),AdvancedStemPipeline.allTargets)
        val parents=setOf("other","guitar","bass","vocals","drums","piano")
        assertTrue(catalog.all { AdvancedStemPipeline.parentFor(it.target) in parents })
        assertEquals("vocals",AdvancedStemPipeline.parentFor("lead-vocal"))
        assertEquals("drums",AdvancedStemPipeline.parentFor("hh"))
        assertEquals("guitar_refined",AdvancedStemPipeline.outputName("guitar"))
        assertTrue(runCatching { AdvancedStemPipeline.validateTargets(listOf("vocal","back-vocal")) }.isFailure)
        assertTrue(runCatching { AdvancedStemPipeline.validateTargets(listOf("snare"),true) }.isFailure)
        assertTrue(runCatching { AdvancedStemPipeline.validateTargets(listOf("acoustic-guitar","electric-guitar","lead-vocal")) }.isSuccess)
    }

    @Test fun resamplingAcrossModelRatesRetainsDurationAndRejectsAliasing() {
        for (target in listOf(16000,22050,32000,44100)) {
            val output=ArrayList<Float>()
            val rate=48000
            val resampler=BasicPitchEngine.Resampler(rate,target) { output.add(it) }
            repeat(rate) { i -> resampler.accept((0.5*sin(2*PI*440*i/rate)).toFloat()) }
            resampler.finish()
            assertEquals(target,output.size)
            var error=0.0
            var energy=0.0
            for(i in 100 until output.size-100) {
                val expected=0.5*sin(2*PI*440*i/target)
                error+=(output[i]-expected).pow(2)
                energy+=expected.pow(2)
            }
            assertTrue("Tone error at $target",error/energy<0.001)
        }
        val output=ArrayList<Float>()
        val down=BasicPitchEngine.Resampler(48000,16000) { output.add(it) }
        repeat(48000) { i -> down.accept(sin(2*PI*18000*i/48000).toFloat()) }
        down.finish()
        assertEquals(16000,output.size)
        assertTrue(output.subList(100,15900).map { it.toDouble().pow(2) }.average()<0.001)
    }

    @Test fun cleanupProtectsPendingExportAndOnlyDeletesKnownGeneratedMixes() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"audit-cleanup-"+UUID.randomUUID())
        check(root.mkdirs())
        try {
            val dir=File(root,"replacement-full-mixes").apply { mkdir() }
            val now=System.currentTimeMillis()
            val old=now-8L*24*60*60*1000
            val pending=File(dir,"a".repeat(64)+".wav").apply { writeBytes(byteArrayOf(1));check(setLastModified(old)) }
            val stale=File(dir,"b".repeat(64)+".wav").apply { writeBytes(byteArrayOf(2));check(setLastModified(old)) }
            val manual=File(dir,"user.wav").apply { writeBytes(byteArrayOf(3));check(setLastModified(old)) }
            assertEquals(1,TemporaryWorkspaces.cleanup(root,now,pending))
            assertTrue(pending.exists())
            assertFalse(stale.exists())
            assertTrue(manual.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun corruptedBundledCacheIsRepairedFromPackagedAsset() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"audit-asset-"+UUID.randomUUID()).apply { mkdir() }
        try {
            val file=File(dir,"labels.txt").apply { writeText("corrupt") }
            val asset="models/yamnet-labels.txt"
            val expected=context.assets.open(asset).use { it.readBytes() }
            com.musicstudiopro.BundledAssetCache.get(context,asset,file)
            assertArrayEquals(expected,file.readBytes())
            file.writeBytes(ByteArray(expected.size))
            com.musicstudiopro.BundledAssetCache.get(context,asset,file)
            assertArrayEquals(expected,file.readBytes())
        } finally { dir.deleteRecursively() }
    }

    @Test fun multipleReplacementTracksPreserveUnselectedPcm() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"audit-multi-mix-"+UUID.randomUUID()).apply { mkdir() }
        try {
            fun pcm(name:String,left:Int,right:Int):File=File(root,name).apply {
                writeBytes(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putShort(left.toShort()).putShort(right.toShort()).putShort(left.toShort()).putShort(right.toShort()).array())
            }
            val first=pcm("replacement-a.pcm",1000,-500)
            val second=pcm("replacement-b.pcm",2000,1000)
            val original=pcm("unselected.pcm",500,-250)
            val originalBytes=original.readBytes()
            val output=FullTrackRenderer(File(root,"mix")).render(
                listOf(first,second,original).map { PcmMixRenderer.Track(it) },44100,2)
            assertTrue(AlignedWav.valid(output,44100,2))
            val data=java.nio.ByteBuffer.wrap(output.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            assertEquals(3500,data.getShort(44).toInt())
            assertEquals(250,data.getShort(46).toInt())
            assertEquals(3500,data.getShort(48).toInt())
            assertEquals(250,data.getShort(50).toInt())
            assertArrayEquals(originalBytes,original.readBytes())
        } finally { root.deleteRecursively() }
    }

    @Test fun sameLengthMixCorruptionIsRebuilt() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"audit-mix-hash-"+UUID.randomUUID()).apply { mkdir() }
        try {
            val pcm=File(root,"track.pcm").apply { writeBytes(byteArrayOf(1,0,1,0)) }
            val renderer=FullTrackRenderer(File(root,"mixes"))
            val tracks=listOf(PcmMixRenderer.Track(pcm))
            val mix=renderer.render(tracks,44100,1)
            val expected=mix.readBytes()
            java.io.RandomAccessFile(mix,"rw").use { it.seek(44);it.writeByte(99) }
            assertTrue(AlignedWav.valid(mix,44100,1))
            assertEquals(mix,renderer.render(tracks,44100,1))
            assertArrayEquals(expected,mix.readBytes())
        } finally { root.deleteRecursively() }
    }

    @Test fun approvedExportJournalSurvivesNewRecoveryInstance() {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val scratch=File(target.cacheDir,"audit-export-journal-"+UUID.randomUUID())
        check(scratch.mkdirs())
        val prefix="audit-export-"+UUID.randomUUID()+"-"
        val context=object : android.content.ContextWrapper(target) {
            override fun getCacheDir(): File = scratch
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                target.getSharedPreferences(prefix+name,mode)
        }
        val journal=ExportRecovery(context)
        try {
            val root=File(context.cacheDir,"replacement-full-mixes")
            val pcm=File(context.cacheDir,"track.pcm").apply { writeBytes(byteArrayOf(2,0,2,0)) }
            val rendered=FullTrackRenderer(root).render(listOf(PcmMixRenderer.Track(pcm)),44100,1)
            journal.save(rendered,"content://example/original")
            val recovered=requireNotNull(ExportRecovery(context).load())
            assertEquals(rendered.canonicalFile,recovered.file.canonicalFile)
            assertEquals("content://example/original",recovered.sourceUri)
            assertEquals(FullTrackRenderer.sha256(rendered),recovered.sha256)
            journal.clear()
            assertNull(ExportRecovery(context).load())
        } finally {
            target.deleteSharedPreferences(prefix+"wav-export-recovery")
            scratch.deleteRecursively()
        }
    }

    @Test fun pendingExportRecoveryRejectsChangedAndOutOfScopeFiles() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"audit-export-"+UUID.randomUUID())
        check(root.mkdirs())
        try {
            val pcm=File(root,"track.pcm").apply { writeBytes(byteArrayOf(1,0,1,0)) }
            val mix=FullTrackRenderer(File(root,"replacement-full-mixes")).render(listOf(PcmMixRenderer.Track(pcm)),44100,1)
            val size=mix.length()
            val modified=mix.lastModified()
            assertEquals(mix,ExportSafety.recover(root,mix.path,size,modified))
            assertTrue(runCatching { ExportSafety.recover(root,pcm.path,pcm.length(),pcm.lastModified()) }.isFailure)
            mix.appendBytes(byteArrayOf(0))
            assertTrue(runCatching { ExportSafety.recover(root,mix.path,size,modified) }.isFailure)
        } finally { root.deleteRecursively() }
    }
}
