package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SwRuntimePolicyTest {
    @Test fun tuningExploresThenUsesFastestMeasuredThreads() {
        val times=mutableMapOf<Int,Long>()
        check(SwRuntimePolicy.choose(4){times[it]}==4)
        times[4]=100
        check(SwRuntimePolicy.choose(4){times[it]}==2)
        times[2]=120
        check(SwRuntimePolicy.choose(4){times[it]}==3)
        times[3]=90
        check(SwRuntimePolicy.choose(4){times[it]}==3)
        check(SwRuntimePolicy.choose(1){null}==1)
        check(SwRuntimePolicy.choose(2){null}==2)
    }
    @Test fun providerProbeRejectsNonFiniteAndWrongShape() {
        check(SwHardwareProbe.relativeL2(floatArrayOf(1f,2f),floatArrayOf(1f,2f))==0.0)
        check(SwHardwareProbe.relativeL2(floatArrayOf(1f),floatArrayOf(2f))>0.001)
        check(SwHardwareProbe.relativeL2(floatArrayOf(1f),floatArrayOf(Float.NaN)).isInfinite())
        check(SwHardwareProbe.relativeL2(floatArrayOf(1f),floatArrayOf()).isInfinite())
        check(!SwHardwareProbe.eligible(null))
    }
}
