package com.musicstudiopro

import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.bollywood.BollywoodHistoryStore
import com.musicstudiopro.bollywood.BollywoodLayerSession
import org.junit.Test
import org.junit.Assert.*
import java.io.File

class BollywoodHistoryRegressionTest {
    @Test fun restoresSettingsAndBothHistoryStacks() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "history-test-"+java.util.UUID.randomUUID())
        try {
            val key = "a".repeat(64)
            val session = BollywoodLayerSession(120000)
            val first = BollywoodLayerSession.Layer(bank=0,program=4,startMs=1234,endMs=60000,
                volume=0.75,pan=-0.3,transpose=2,repeat=true,targetBpm=120.0,
                note=60,cycleMs=2400,sourceBpm=100.0,velocity=90)
            session.add(first)
            session.update(first.copy(startMs=5000,volume=1.2))
            assertTrue(session.undo())
            BollywoodHistoryStore(root).save(key,session.history())
            val restored = BollywoodLayerSession(120000)
            restored.restore(requireNotNull(BollywoodHistoryStore(root).load(key)))
            assertEquals(session.history(),restored.history())
            assertTrue(restored.redo())
            assertEquals(5000L,restored.snapshot().single().startMs)
            assertTrue(restored.undo())
            assertEquals(first,restored.snapshot().single())
            assertTrue(restored.undo())
            assertTrue(restored.snapshot().isEmpty())
            assertNull(BollywoodHistoryStore(root).load("b".repeat(64)))
            restored.redo()
            restored.skip()
            BollywoodHistoryStore(root).save(key,restored.history())
            val skipped = BollywoodLayerSession(120000)
            skipped.restore(requireNotNull(BollywoodHistoryStore(root).load(key)))
            assertTrue(skipped.snapshot().isEmpty())
            assertTrue(skipped.undo())
            assertEquals(first,skipped.snapshot().single())
        } finally { root.deleteRecursively() }
    }

    @Test fun invalidHistoryDoesNotModifyCurrentSession() {
        val session = BollywoodLayerSession(10000)
        val layer = BollywoodLayerSession.Layer(bank=0,program=0,startMs=0,endMs=1000)
        session.add(layer)
        val before = session.history()
        val revision = session.revision
        try {
            session.restore(before.copy(redo=listOf(listOf(layer.copy(endMs=11000)))))
            fail("Invalid history must be rejected")
        } catch (_: IllegalArgumentException) {
            assertEquals(before,session.history())
            assertEquals(revision,session.revision)
        }
    }

    @Test fun corruptHistoryIsReportedWithoutDeletingIt() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "history-test-"+java.util.UUID.randomUUID())
        check(root.mkdirs())
        try {
            val key = "c".repeat(64)
            val file = File(root,"$key.json")
            file.writeText("{invalid")
            try {
                BollywoodHistoryStore(root).load(key)
                fail("Corrupt history must not be silently accepted")
            } catch (_: org.json.JSONException) {
                assertEquals("{invalid",file.readText())
            }
        } finally { root.deleteRecursively() }
    }
}
