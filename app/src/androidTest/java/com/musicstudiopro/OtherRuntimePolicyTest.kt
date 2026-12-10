package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OtherRuntimePolicyTest {
    @Test fun sixGbPerformanceTuningAndSafety() {
        val mib=1024L*1024
        check(OtherRuntime.cap(8,4096*mib,800*mib,false,false)==1)
        check(OtherRuntime.cap(8,4096*mib,1500*mib,false,false)==1)
        check(OtherRuntime.cap(8,6144*mib,1500*mib,false,false)==2)
        check(OtherRuntime.cap(8,6144*mib,2100*mib,false,false)==4)
        check(OtherRuntime.cap(8,8192*mib,3000*mib,false,true)==1)
        check(OtherRuntime.cap(8,8192*mib,3000*mib,true,false)==1)
        check(OtherRuntime.cap(4,6144*mib,1800*mib,false,false)==4)
        check(OtherRuntime.cap(8,6144*mib,1799*mib,false,false)==2)
        check(OtherRuntime.cap(8,6144*mib,899*mib,false,false)==1)
        check(OtherRuntime.cap(8,6144*mib,3000*mib,false,true)==1)
        check(OtherRuntime.cap(8,6144*mib,3000*mib,true,false)==1)
        check(OtherRuntime.cap(2,6144*mib,3000*mib,false,false)==2)
        check(OtherRuntime.cap(1,6144*mib,3000*mib,false,false)==1)
        check(OtherRuntime.cap(8,8192*mib,3000*mib,false,false)==1)
        check(OtherRuntime.threads(null,"test")==1)
        check(OtherRuntime.choose(4){if(it==1)1L else 100L}==4)
        check(OtherRuntime.choose(4){null}==4)
        val times=mutableMapOf<Int,Long>()
        check(OtherRuntime.choose(2){times[it]}==2);times[2]=100
        check(OtherRuntime.choose(2){times[it]}==1);times[1]=80
        check(OtherRuntime.choose(2){times[it]}==1)
        check(OtherRuntime.choose(3){if(it==2)50L else 100L}==2)
        check(OtherRuntime.choose(1){null}==1)
        check(OtherRuntime.tuningAllowed(6144*mib,1500*mib,false,false,2))
        check(!OtherRuntime.tuningAllowed(6144*mib,1500*mib,false,true,2))
        check(!OtherRuntime.tuningAllowed(6144*mib,899*mib,false,false,2))
        check(!OtherRuntime.tuningAllowed(4096*mib,1500*mib,false,false,2))
    }
    @Test fun sixGbOnlyRoutingAndCache() {
        val mib=1024L*1024
        check(!OtherRuntime.sixGbClass(4096*mib))
        check(OtherRuntime.sixGbClass(5500*mib))
        check(OtherRuntime.sixGbClass(6144*mib))
        check(!OtherRuntime.sixGbClass(8192*mib))
        check(!OtherRuntime.advancedAllowed(4096*mib,3000*mib,false))
        check(OtherRuntime.advancedAllowed(6144*mib,1800*mib,false))
        check(!OtherRuntime.advancedAllowed(6144*mib,899*mib,false))
        check(!OtherRuntime.advancedAllowed(6144*mib,3000*mib,true))
        check(!OtherRuntime.advancedAllowed(8192*mib,4000*mib,false))
        check(OtherRuntime.cacheAllowed(6144*mib,2600*mib,false,false))
        check(!OtherRuntime.cacheAllowed(6144*mib,2499*mib,false,false))
        check(!OtherRuntime.cacheAllowed(6144*mib,2600*mib,false,true))
        check(!OtherRuntime.cacheAllowed(8192*mib,4000*mib,false,false))
        check(!OtherRuntime.advancedAllowed(null))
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
