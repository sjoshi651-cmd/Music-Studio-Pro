package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import kotlin.math.*

@RunWith(AndroidJUnit4::class)
class RoformerSpectralRuntimeTest {
    @Test fun stereoRoundTrip() {
        for(normalized in listOf(false,true)){
            val s=RoformerSpectral.Spec(44100,normalized=normalized,zeroDc=false)
            val x=FloatArray(s.samples*2){p->
                val c=p/s.samples
                (0.2*sin(2*PI*(if(c==0)440 else 731)*(p%s.samples)/44100)).toFloat()
            }
            val z=RoformerSpectral.encode(x,s)
            assertEquals(87*4100,z.size)
            val mask=FloatArray(z.size){if(it%2==0)1f else 0f}
            val y=RoformerSpectral.reconstruct(z,mask,s)
            var err=0.0;var power=0.0
            for(p in x.indices){err+=(x[p]-y[p]).toDouble().pow(2);power+=x[p].toDouble().pow(2)}
            assertTrue(sqrt(err/power)<1e-5)
        }
    }
    @Test fun channelOrderingAndDc() {
        val s=RoformerSpectral.Spec(4096)
        val x=FloatArray(s.samples*2){if(it<s.samples)1f else 0.5f}
        val z=RoformerSpectral.encode(x,s)
        assertEquals(1024f,z[0],0.001f)
        assertEquals(512f,z[2],0.001f)
        val mask=FloatArray(z.size){if(it%2==0)1f else 0f}
        val y=RoformerSpectral.reconstruct(z,mask,s)
        assertTrue(y.all{it.isFinite()})
        val silent=RoformerSpectral.reconstruct(z,FloatArray(z.size),s)
        assertTrue(silent.all{it==0f})
    }
    @Test fun nativeDspMatchesKotlinAndReusesWorkspace() {
        check(NativeAudioDsp.available)
        val s=RoformerSpectral.Spec(4096)
        val audio=FloatArray(s.samples*2){ (0.3*sin(it*0.13)+0.1*cos(it*0.31)).toFloat() }
        val ws=RoformerSpectral.Workspace(s)
        val z=RoformerSpectral.encode(audio,s)
        val native=RoformerSpectral.encode(audio,s,workspace=ws,native=true)
        check(SwHardwareProbe.relativeL2(z,native)<1e-6)
        val mask=FloatArray(z.size){ if(it%2==0)0.8f else 0.1f }
        val expected=RoformerSpectral.reconstruct(z,mask,s)
        val out=FloatArray(expected.size)
        check(RoformerSpectral.reconstruct(native,mask,s,out,ws,true)===out)
        check(SwHardwareProbe.relativeL2(expected,out)<1e-6)
        val silent=RoformerSpectral.reconstruct(native,FloatArray(z.size),s,out,ws,true)
        check(silent.all { it==0f })
    }
    @Test fun nativePcmStereoEdgesAndPadding() {
        check(NativeAudioDsp.available)
        val n=19;val window=24
        val values=shortArrayOf(Short.MIN_VALUE,-1,0,1,Short.MAX_VALUE,12345,-12345)
        val bytes=java.nio.ByteBuffer.allocate(n*4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        repeat(n*2) { bytes.putShort(values[it%values.size]) }
        val out=FloatArray(window*2){99f}
        check(NativeAudioDsp.unpack(bytes.array(),out,n,window))
        for(i in 0 until window) for(ch in 0..1) {
            val expected=if(i<n) values[(i*2+ch)%values.size]/32768f else 0f
            check(out[ch*window+i]==expected)
        }
    }

}
