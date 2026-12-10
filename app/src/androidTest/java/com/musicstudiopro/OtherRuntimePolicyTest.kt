package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OtherRuntimePolicyTest {
    @Test fun memoryThermalAndTuningLimits() {
        val mib=1024L*1024
        check(OtherRuntime.cap(8,4096*mib,800*mib,false,false)==1)
        check(OtherRuntime.cap(8,4096*mib,1500*mib,false,false)==2)
        check(OtherRuntime.cap(8,6144*mib,2100*mib,false,false)==4)
        check(OtherRuntime.cap(8,8192*mib,3000*mib,false,true)==1)
        check(OtherRuntime.cap(8,8192*mib,3000*mib,true,false)==1)
        val times=mutableMapOf<Int,Long>()
        check(OtherRuntime.choose(4){times[it]}==4);times[4]=100
        check(OtherRuntime.choose(4){times[it]}==1);times[1]=120
        check(OtherRuntime.choose(4){times[it]}==2);times[2]=90
        check(OtherRuntime.choose(4){times[it]}==3);times[3]=110
        check(OtherRuntime.choose(4){times[it]}==2)
    }
    @Test fun providerGateAndModelIdentity() {
        check(OtherRuntime.acceptProvider(100,80,0.0001,0.0001))
        check(!OtherRuntime.acceptProvider(100,95,0.0,0.0))
        check(!OtherRuntime.acceptProvider(100,80,0.0,0.002))
        check(!OtherRuntime.acceptProvider(100,80,Double.NaN,0.0))
        check(!OtherRuntime.eligible(null))
        val spec=RoformerSpectral.Spec(4096)
        val model=RoformerEngine.Model(File("/tmp/model.onnx"),"wind","a".repeat(64),spec,false)
        check(OtherRuntime.key(model,1,false)!=OtherRuntime.key(model,2,false))
        check(OtherRuntime.key(model,1,false)!=OtherRuntime.key(model,1,true))
        check(OtherRuntime.key(model,1,false)!=OtherRuntime.key(model.copy(sha="b".repeat(64)),1,false))
    }
}
