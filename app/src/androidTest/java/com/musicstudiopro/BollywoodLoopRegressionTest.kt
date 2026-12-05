package com.musicstudiopro

import com.musicstudiopro.bollywood.BollywoodLayerSession
import com.musicstudiopro.bollywood.BollywoodLoopEngine
import org.junit.Assert.*
import org.junit.Test

class BollywoodLoopRegressionTest {
    private val input = floatArrayOf(1f,-1f,2f,-2f,3f,-3f)
    private fun layer(repeat: Boolean) = BollywoodLayerSession.Layer(
        bank=0, program=0, startMs=1, endMs=2, repeat=repeat)
    @Test fun repeatedAndTrimmed() {
        val engine = BollywoodLoopEngine.prepare(input, layer(true), 100)
        val out = FloatArray(12)
        engine.read(42, out)
        assertArrayEquals(floatArrayOf(0f,0f,0f,0f,1f,-1f,2f,-2f,3f,-3f,1f,-1f),out,0f)
        engine.read(86,out)
        assertArrayEquals(floatArrayOf(1f,-1f,2f,-2f,0f,0f,0f,0f,0f,0f,0f,0f),out,0f)
    }
    @Test fun oneShotEndsInSilence() {
        val engine = BollywoodLoopEngine.prepare(input, layer(false), 100)
        val out = FloatArray(10)
        engine.read(44,out)
        assertArrayEquals(floatArrayOf(1f,-1f,2f,-2f,3f,-3f,0f,0f,0f,0f),out,0f)
    }
    @Test fun tempoIntegration() {
        val engine = BollywoodLoopEngine.prepare(FloatArray(4410*2),layer(true).copy(
            startMs=0,endMs=1000,targetBpm=60.0),44100,120.0)
        assertEquals(8820,engine.cycleFrames)
    }
    @Test fun blockConsistency() {
        val engine = BollywoodLoopEngine.prepare(input,layer(true),100)
        val whole = FloatArray(200)
        engine.read(0,whole)
        val part = FloatArray(20)
        for (i in 0..9) {
            engine.read(i*10L,part)
            assertArrayEquals(whole.copyOfRange(i*20,i*20+20),part,0f)
        }
    }
}
