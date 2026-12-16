package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.replacement.FullTrackRenderer
import com.musicstudiopro.replacement.PcmMixRenderer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RoformerOnlyPipelineTest {
    @Test fun parentTracksAreReplacedAndOutputsStayAligned() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"roformer-route-test-"+UUID.randomUUID())
        check(root.mkdirs())
        try {
            val pcm=File(root,"sample.pcm").apply { writeBytes(ByteArray(4)) }
            val wav=FullTrackRenderer(File(root,"mix")).render(listOf(PcmMixRenderer.Track(pcm)),44100,1)
            fun files(folder:String,names:Collection<String>):Map<String,File> {
                val dir=File(root,folder).apply { mkdir() }
                return names.associateWith { name -> wav.copyTo(File(dir,name+".wav")) }
            }
            val base=files("base",MultiRoformerEngine.swNames)
            val other=files("other",listOf("violin","flute"))
            val drums=files("drum",FiveStemDrumEngine.names)
            val residuals=files("residual",listOf("other_residual","drums_residual"))
            val active=base.filterKeys { it!="other" && it!="drums" }+other+drums+residuals
            assertTrue(RoformerOnlyPipeline.Output(1,base,emptyMap(),emptyMap(),base).valid())
            val otherOnly=base.filterKeys { it!="other" }+other+residuals.filterKeys { it=="other_residual" }
            val drumsOnly=base.filterKeys { it!="drums" }+drums+residuals.filterKeys { it=="drums_residual" }
            assertTrue(RoformerOnlyPipeline.Output(1,base,other,emptyMap(),otherOnly).valid())
            assertTrue(RoformerOnlyPipeline.Output(1,base,emptyMap(),drums,drumsOnly).valid())
            assertFalse(RoformerOnlyPipeline.Output(1,base,emptyMap(),emptyMap(),base-"other").valid())
            val result=RoformerOnlyPipeline.Output(1,base,other,drums,active)
            assertTrue(result.valid())
            assertEquals(13,active.size)
            assertFalse("other" in active)
            assertFalse("drums" in active)
            assertFalse(result.copy(active=active+("drums" to base.getValue("drums"))).valid())
            assertFalse(result.copy(active=active+("other" to base.getValue("other"))).valid())
            for((index,legacyNames) in listOf(DrumSepEngine.names,Mdx23cDrumEngine.names).withIndex()){
                val legacy=files("legacy-"+index,legacyNames)
                val old=RoformerOnlyPipeline.Output(1,base,other,legacy,
                    base.filterKeys{it!="other" && it!="drums"}+other+legacy+residuals)
                assertTrue(old.valid())
                val reset=old.resetRefinement("drums")
                assertTrue(reset.valid())
                assertEquals(base["drums"],reset.active["drums"])
                assertEquals(other,reset.other)
                assertTrue(legacy.values.all{it.isFile})
            }
            drums.getValue("kick").delete()
            assertFalse(result.valid())
        } finally { root.deleteRecursively() }
    }

    @Test fun overlappingGroupsAndDrumTargetsAreRejected() {
        val invalid=listOf(listOf("strings","violin"),listOf("wind","woodwind"),
            listOf("wind","trumpet"),listOf("strings","bowed_strings"),
            listOf("percussion","tambourine"),listOf("kick"),listOf("guitar"),
            listOf("flute","flute"))
        for(targets in invalid) assertTrue(targets.toString(),
            runCatching { RoformerOnlyPipeline.validateOtherTargets(targets) }.isFailure)
        RoformerOnlyPipeline.validateOtherTargets(listOf("violin","flute","tambourine"))
        assertEquals(setOf("violin","flute"),
            RoformerOnlyPipeline.selectTargets(emptySet(),setOf("violin","strings","flute","wind","kick")))
        assertEquals(setOf("strings","flute"),
            RoformerOnlyPipeline.selectTargets(setOf("strings"),setOf("violin","flute")))
        assertEquals(53,AdvancedStemPipeline.allTargets.size)
    }

    @Test fun missingOrUnapprovedModelsCannotRun() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"roformer-unapproved-"+UUID.randomUUID())
        check(root.mkdirs())
        try {
            assertTrue(runCatching {
                MultiRoformerEngine().readVerified(root,"sw","0".repeat(64))
            }.isFailure)
            val rejected=runCatching { MultiRoformerEngine().readVerified(root,"mega","0".repeat(64)) }.exceptionOrNull()
            assertTrue(rejected is IllegalArgumentException)
            assertEquals("Only the six-stem SW checkpoint is supported",rejected?.message)
        } finally { root.deleteRecursively() }
    }
}
