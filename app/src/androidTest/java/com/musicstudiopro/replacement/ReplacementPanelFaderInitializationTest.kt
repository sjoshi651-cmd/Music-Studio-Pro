package com.musicstudiopro.replacement

import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.musicstudiopro.MainActivity
import com.musicstudiopro.portable.VolumeFader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ReplacementPanelFaderInitializationTest {
    @Test fun panelRefreshSupportsProjectsWithAndWithoutSavedVolumeAndReplacementState() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val source = File(activity.cacheDir, "fader-init-guitar.wav")
                val midi = File(activity.cacheDir, "fader-init-guitar.mid")
                val parent = LinearLayout(activity)
                val panel = ReplacementPanel(
                    activity = activity,
                    parent = parent,
                    originals = mapOf("guitar" to source),
                    midi = mapOf("guitar" to midi),
                    frames = 44100L,
                    canStart = { true },
                    busyChanged = {},
                    status = {},
                    stopPlayback = {},
                    play = { _, _, _ -> },
                    export = {},
                    volumesChanged = {},
                    liveVolumesChanged = {},
                    playLive = { _, _, _ -> }
                )
                try {
                    // Fresh/legacy project: no saved fader or replacement data.
                    panel.restoreVolumes(emptyMap())
                    assertTrue(panel.volumeSnapshot().isEmpty())
                    assertTrue(findSeekBars(parent).isNotEmpty())

                    // Newer project: an explicit non-unity fader value is restored.
                    val savedGain = VolumeFader.at(
                        VolumeFader.UNITY_PROGRESS + 6 * VolumeFader.STEPS_PER_DB
                    )
                    panel.restoreVolumes(mapOf("guitar" to savedGain))
                    assertEquals(savedGain, panel.volumeSnapshot()["guitar"])
                    assertEquals(
                        VolumeFader.progress(savedGain),
                        findSeekBars(parent).first().progress
                    )

                    // Group selection state remains independent of individual fader state.
                    panel.restoreGroup(setOf("guitar"))
                    assertEquals(setOf("guitar"), panel.groupSnapshot())
                    assertEquals(savedGain, panel.volumeSnapshot()["guitar"])
                } finally {
                    panel.dispose()
                }
            }
        } finally {
            scenario.close()
        }
    }

    private fun findSeekBars(root: android.view.ViewGroup): List<SeekBar> {
        val found = mutableListOf<SeekBar>()
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child is SeekBar) found += child
            if (child is android.view.ViewGroup) found += findSeekBars(child)
        }
        return found
    }
}
