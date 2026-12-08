package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProcessingProgressTest {
    @Test fun phaseEtaUsesMeasuredRateAndResetsBetweenPhases() {
        val estimate=ProcessingProgress.Estimate(0)
        estimate.update("SW",0,100,0)
        check(estimate.snapshot(1000).contains("calculating"))
        estimate.update("SW",20,100,10000)
        check(estimate.snapshot(10000).contains("40s"))
        estimate.update("SW",100,100,50000)
        check(estimate.snapshot(50000).contains("finalizing"))
        estimate.update("Drums",70,100,51000)
        check(estimate.snapshot(51000).contains("calculating"))
        estimate.update("Drums",80,100,56000)
        check(estimate.snapshot(56000).contains("10s"))
        estimate.update("Verification",0,0,57000)
        check(estimate.snapshot(57000).contains("calculating"))
        check(!estimate.snapshot(57000).contains("%"))
    }
}
