package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstrumentPreviewTargetTest {
    @Test fun exactTargetResolutionAndNoMixedFallback() {
        assertEquals("acoustic-guitar", InstrumentPreviewTarget.resolve("Acoustic guitar"))
        assertEquals("violin", InstrumentPreviewTarget.resolve("Fiddle"))
        assertEquals("kick", InstrumentPreviewTarget.resolve("Bass drum"))
        assertEquals("hh", InstrumentPreviewTarget.resolve("Hi-hat"))
        assertEquals("ride", InstrumentPreviewTarget.resolve("Ride cymbal"))
        assertEquals("crash", InstrumentPreviewTarget.resolve("Crash cymbal"))
        assertEquals("ride", InstrumentPreviewTarget.existingName("ride",setOf("ride","hh","crash")))
        assertEquals("cymbals", InstrumentPreviewTarget.resolve("Cymbal"))
        assertEquals("cymbals", InstrumentPreviewTarget.existingName("ride",setOf("cymbals","hh")))
        assertEquals("cymbals", InstrumentPreviewTarget.existingName("crash",setOf("cymbals","hh")))
        assertEquals("bowed_strings", InstrumentPreviewTarget.resolve("Bowed strings"))
        assertNull(InstrumentPreviewTarget.resolve("Musical instrument"))
        assertNull(InstrumentPreviewTarget.resolve("Tabla"))
        assertNull(InstrumentPreviewTarget.existingName("acoustic-guitar", setOf("guitar","other")))
        assertNull(InstrumentPreviewTarget.existingName("violin", setOf("other","strings")))
        assertNull(InstrumentPreviewTarget.existingName("hh", setOf("cymbals","drums")))
        assertEquals("guitar_refined", InstrumentPreviewTarget.existingName("guitar",setOf("guitar","guitar_refined")))
        assertEquals("vocals", InstrumentPreviewTarget.existingName("vocal", setOf("vocals")))
        assertEquals("cymbals", InstrumentPreviewTarget.existingName("cymbals", setOf("cymbals")))
    }
}
