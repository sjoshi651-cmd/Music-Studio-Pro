package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SwRuntimePolicyTest {
    @Test fun fourThreadsUnderNormalConditions() {
        val mib=1024L*1024
        check(SwRuntimePolicy.threadLimit(8,6144*mib,3000*mib,false,false)==4)
        check(SwRuntimePolicy.threadLimit(4,6144*mib,1800*mib,false,false)==4)
        check(SwRuntimePolicy.threadLimit(8,6144*mib,1799*mib,false,false)==2)
        check(SwRuntimePolicy.threadLimit(8,6144*mib,3000*mib,true,false)==2)
        check(SwRuntimePolicy.threadLimit(8,6144*mib,3000*mib,false,true)==2)
        check(SwRuntimePolicy.threadLimit(8,4096*mib,3000*mib,false,false)==2)
        check(SwRuntimePolicy.threadLimit(3,6144*mib,3000*mib,false,false)==3)
        check(SwRuntimePolicy.threadLimit(1,6144*mib,3000*mib,false,false)==1)
        check(CpuThreadTuning.choose(4){if(it==1)1L else 100L}==4)
        check(CpuThreadTuning.choose(2){null}==2)
        check(CpuThreadTuning.choose(2){if(it==2)100L else null}==1)
        check(CpuThreadTuning.choose(2){if(it==2)100L else 50L}==1)
        check(CpuThreadTuning.choose(3){if(it==2)30L else 100L}==2)
        check(SwRuntimePolicy.tuningAllowed(6144*mib,1500*mib,false,false,2))
        check(!SwRuntimePolicy.tuningAllowed(6144*mib,1500*mib,false,true,2))
        check(!SwRuntimePolicy.tuningAllowed(4096*mib,1500*mib,false,false,2))
    }
    @Test fun providerProbeRejectsNonFiniteAndWrongShape() {
        check(SwHardwareProbe.relativeL2(floatArrayOf(1f,2f),floatArrayOf(1f,2f))==0.0)
        check(SwHardwareProbe.relativeL2(floatArrayOf(1f),floatArrayOf(2f))>0.001)
        check(SwHardwareProbe.relativeL2(floatArrayOf(1f),floatArrayOf(Float.NaN)).isInfinite())
        check(SwHardwareProbe.relativeL2(floatArrayOf(1f),floatArrayOf()).isInfinite())
        check(!SwHardwareProbe.eligible(null))
    }
}
