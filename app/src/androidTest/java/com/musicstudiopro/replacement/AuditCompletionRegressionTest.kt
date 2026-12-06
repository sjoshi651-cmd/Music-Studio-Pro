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
