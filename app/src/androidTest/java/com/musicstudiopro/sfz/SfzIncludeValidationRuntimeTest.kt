package com.musicstudiopro.sfz

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SfzIncludeValidationRuntimeTest {
    @Test fun missingIncludeHasDistinctDiagnostic() {
        val root=fixture()
        try {
            val main=File(root,"kit.sfz").apply { writeText("#include \"includes/snarekey_more.sfz\"\n<region> key=38 sample=snare.wav") }
            File(root,"snare.wav").writeBytes(byteArrayOf(1))
            val error=runCatching { SfzDefinitionCompiler.compile(root,main) }.exceptionOrNull()
            assertNotNull(error)
            assertTrue(error!!.message.orEmpty().contains("Missing SFZ include: snarekey_more.sfz"))
        } finally { root.deleteRecursively() }
    }

    @Test fun oversizedIncludeReportsNameActualSizeAndLimit() {
        val root=fixture()
        try {
            val include=File(root,"includes/large.sfz").apply {
                parentFile!!.mkdirs()
                RandomAccessFile(this,"rw").use { it.setLength(32L*1024*1024+1) }
            }
            val main=File(root,"kit.sfz").apply { writeText("#include \"includes/large.sfz\"") }
            val error=runCatching { SfzDefinitionCompiler.compile(root,main) }.exceptionOrNull()
            assertNotNull(error)
            val message=error?.message.orEmpty()
            assertTrue(message.contains("Oversized SFZ include: large.sfz"))
            assertTrue(message.contains("33554433 bytes"))
            assertTrue(include.length()>32L*1024*1024)
        } finally { root.deleteRecursively() }
    }

    @Test fun nestedRelativeIncludesAreResolvedAndTraversalIsRejected() {
        val root=fixture()
        try {
            File(root,"includes/parts").mkdirs()
            File(root,"includes/parts/snare.sfz").writeText("<region> key=38 sample=snare.wav")
            File(root,"snare.wav").writeBytes(byteArrayOf(1))
            val main=File(root,"kit.sfz").apply { writeText("#include \"includes/parts/snare.sfz\"") }
            assertTrue(SfzDefinitionCompiler.compile(root,main).contains("key=38"))
            main.writeText("#include \"../outside.sfz\"")
            val error=runCatching { SfzDefinitionCompiler.compile(root,main) }.exceptionOrNull()
            assertNotNull(error)
            assertTrue(error!!.message.orEmpty().contains("escapes its package"))
        } finally { root.deleteRecursively() }
    }

    private fun fixture():File {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.cacheDir,"sfz-includes-"+UUID.randomUUID()).apply { check(mkdirs()) }
    }
}
