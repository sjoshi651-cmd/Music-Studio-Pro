package com.musicstudiopro

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*

@RunWith(AndroidJUnit4::class)
class ModelManagerRuntimeTest {
    @Test fun rejectInvalidModelImport() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(runCatching { ModelManager(context).installDrum("not an ONNX model".byteInputStream()) }.isFailure)
    }
    @Test fun rejectInvalidDigest() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File.createTempFile("invalid-model",".onnx",context.cacheDir)
        try {
            file.writeText("not a model")
            assertTrue(runCatching { ModelManager.verifyDigest(file,FiveStemDrumEngine.SHA) }.isFailure)
        } finally { file.delete() }
    }
}
