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
    @Test fun independentOutputsStayNamespacedAndAligned() {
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
            val result=RoformerOnlyPipeline.Output(1,
                files("base",MultiRoformerEngine.swNames),
                files("other",AdvancedStemPipeline.allTargets),
                files("drum",DrumSepEngine.names))
            assertTrue(result.valid())
            assertEquals(63,result.audition.size)
            assertEquals(6,result.base.size)
            assertNotEquals(result.audition["drums"],result.audition["other__drums"])
            assertNotEquals(result.audition["other__kick"],result.audition["drum__kick"])
            result.drums.getValue("kick").delete()
            assertFalse(result.valid())
        } finally { root.deleteRecursively() }
    }

    @Test fun missingOrUnapprovedModelsCannotRun() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"roformer-unapproved-"+UUID.randomUUID())
        check(root.mkdirs())
        try {
            assertTrue(runCatching {
                MultiRoformerEngine().readVerified(root,"sw","0".repeat(64))
            }.isFailure)
        } finally { root.deleteRecursively() }
    }
}
