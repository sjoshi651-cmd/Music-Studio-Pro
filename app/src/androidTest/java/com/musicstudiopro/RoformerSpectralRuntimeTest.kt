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
}
