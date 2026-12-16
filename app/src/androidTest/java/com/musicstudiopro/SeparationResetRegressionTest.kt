package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.replacement.FullTrackRenderer
import com.musicstudiopro.replacement.PcmMixRenderer
import com.musicstudiopro.replacement.ReplacementSession
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SeparationResetRegressionTest {
    @Test fun independentlyResetBothRefinementsAndPreserveFiles() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"reset-"+UUID.randomUUID()).apply{check(mkdirs())}
        try{
            val pcm=File(root,"sample.pcm").apply{writeBytes(ByteArray(4))}
            val wav=FullTrackRenderer(File(root,"mix")).render(listOf(PcmMixRenderer.Track(pcm)),44100,1)
            fun files(folder:String,ids:Collection<String>):Map<String,File>{
                val dir=File(root,folder).apply{check(mkdirs())}
                return ids.associateWith{wav.copyTo(File(dir,it+".wav"))}
            }
            val base=files("base",MultiRoformerEngine.swNames)
            val other=files("other",listOf("flute","violin"))
            val drums=files("drums",Mdx23cDrumEngine.names)
            val residuals=files("residuals",listOf("other_residual","drums_residual"))
            val active=base.filterKeys{it!="other" && it!="drums"}+other+drums+residuals
            val original=RoformerOnlyPipeline.Output(1,base,other,drums,active)
            assertTrue(original.valid())
            val resetDrums=original.resetRefinement("drums")
            assertTrue(resetDrums.valid())
            assertEquals(other,resetDrums.other)
            assertTrue(resetDrums.drums.isEmpty())
            assertEquals(base["drums"],resetDrums.active["drums"])
            assertEquals(residuals["other_residual"],resetDrums.active["other_residual"])
            assertTrue((drums.keys+"drums_residual").none{it in resetDrums.active})
            val resetOther=original.resetRefinement("other")
            assertTrue(resetOther.valid())
            assertEquals(drums,resetOther.drums)
            assertEquals(base["other"],resetOther.active["other"])
            assertTrue((other.keys+"other_residual").none{it in resetOther.active})
            assertEquals(base,resetOther.resetRefinement("drums").active)
            assertEquals(base,resetDrums.resetRefinement("other").active)
            assertTrue(runCatching{resetDrums.resetRefinement("drums")}.isFailure)
            assertTrue(runCatching{original.resetRefinement("bass")}.isFailure)
            assertTrue(active.values.all{it.isFile})
            assertTrue(original.valid())
            val fresh=files("rerun-drums",FiveStemDrumEngine.names)
            val rerunResidual=files("rerun-residual",listOf("drums_residual")).getValue("drums_residual")
            val rerun=resetDrums.copy(drums=fresh,active=StemRefinement.replace(resetDrums.active,"drums",fresh,rerunResidual).active)
            assertTrue(rerun.valid())
            assertTrue(fresh.all{(id,file)->file!=drums[id]})
            assertEquals(FiveStemDrumEngine.names.toSet(),rerun.drums.keys)
            assertFalse("ride" in rerun.active || "crash" in rerun.active)
        }finally{root.deleteRecursively()}
    }
    @Test fun retainedReplacementApprovalsDoNotRestoreRemovedTracks(){
        val old=ReplacementSession(listOf("bass","kick","violin"),true)
        val instrument=ReplacementSession.Instrument("font",0,1)
        old.select("bass",instrument)
        assertTrue(old.previewRendered(old.previewTicket("bass")))
        old.confirm("bass")
        old.select("violin",instrument)
        old.select("kick",instrument)
        val next=ReplacementSession(listOf("bass","drums","violin"),true)
        next.inheritUnchanged(old.snapshot().filter{it.id in setOf("bass","violin")})
        val tracks=next.snapshot().associateBy{it.id}
        assertEquals(instrument,tracks.getValue("bass").instrument)
        assertTrue(tracks.getValue("bass").confirmed)
        assertTrue(tracks.getValue("bass").previewed)
        assertFalse(tracks.getValue("violin").confirmed)
        assertNull(tracks.getValue("drums").instrument)
        assertTrue(tracks.getValue("drums").confirmed)
        assertFalse("kick" in tracks)
        assertFalse(next.undo())
        assertFalse(next.redo())
    }
}
