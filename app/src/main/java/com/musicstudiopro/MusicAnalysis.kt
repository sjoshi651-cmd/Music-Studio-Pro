package com.musicstudiopro

import kotlin.math.*

/** Streaming spectral flux tempo and pitch-class profile estimation. */
class MusicAnalysis {
    data class Result(val bpm: Double?, val key: String?, val tempoScore: Double, val keyScore: Double)
    private val n = 4096
    private val hop = 512
    private val ring = DoubleArray(n)
    private val real = DoubleArray(n)
    private val imag = DoubleArray(n)
    private val previous = DoubleArray(n / 2)
    private val chroma = DoubleArray(12)
    private val flux = ArrayList<Double>()
    private var rate = 0
    private var count = 0L
    private var write = 0
    private var since = 0
    private val window = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / (n - 1)) }

    fun accept(pcm: FloatArray, sampleRate: Int, channels: Int) {
        require(sampleRate > 0 && channels > 0 && pcm.size % channels == 0)
        if (rate == 0) rate = sampleRate
        require(rate == sampleRate) { "Sample rate changed during analysis" }
        for (i in pcm.indices step channels) {
            var mono = 0.0
            for (c in 0 until channels) mono += pcm[i+c]
            ring[write] = mono / channels
            write = (write + 1) % n
            count++
            since++
            if (count >= n && since >= hop) {
                since = 0
                spectrum()
            }
        }
    }

    private fun spectrum() {
        for (i in 0 until n) { real[i] = ring[(write+i)%n] * window[i]; imag[i] = 0.0 }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val t = real[i]; real[i] = real[j]; real[j] = t }
        }
        var len = 2
        while (len <= n) {
            val angle = -2 * PI / len
            for (base in 0 until n step len) {
                for (k in 0 until len/2) {
                    val a = base+k; val b = a+len/2
                    val c = cos(angle*k); val s = sin(angle*k)
                    val r = real[b]*c-imag[b]*s; val im = real[b]*s+imag[b]*c
                    real[b]=real[a]-r; imag[b]=imag[a]-im
                    real[a]+=r; imag[a]+=im
                }
            }
            len *= 2
        }
        val mag = DoubleArray(n/2) { hypot(real[it],imag[it]) }
        var f = 0.0
        for (i in 1 until mag.size) {
            val v = ln1p(mag[i])
            f += max(0.0,v-previous[i])
            previous[i] = v
        }
        flux.add(f)
        for (i in 2 until mag.size-1) {
            if (mag[i] <= mag[i-1] || mag[i] <= mag[i+1] || mag[i] < 0.001) continue
            val a = ln(max(1e-12,mag[i-1])); val b = ln(mag[i]); val c = ln(max(1e-12,mag[i+1]))
            val d = (0.5*(a-c)/(a-2*b+c)).coerceIn(-0.5,0.5)
            val hz = (i+d)*rate/n
            if (hz !in 65.0..2000.0) continue
            val note = 69+12*ln(hz/440)/ln(2.0)
            val nearest = note.roundToInt()
            chroma[Math.floorMod(nearest,12)] += mag[i] * max(0.0,1-abs(note-nearest)*2)
        }
    }

    fun finish(): Result {
        if (rate == 0 || flux.size < 4) return Result(null,null,0.0,0.0)
        val mean = flux.average()
        val x = DoubleArray(flux.size) { max(0.0,flux[it]-mean) }
        val fps = rate.toDouble()/hop
        // Compare periodicity peaks, preferring the fundamental over repeated multiples.
        val minLag = max(2, (fps*60/200).roundToInt())
        val maxLag = min((fps*60/60).roundToInt(), x.size/2-1)
        val scores = DoubleArray(max(0,maxLag+2))
        for (lag in max(1,minLag-1)..min(maxLag+1,x.size-1)) {
            var ab=0.0; var aa=0.0; var bb=0.0
            for (i in lag until x.size) { ab+=x[i]*x[i-lag]; aa+=x[i]*x[i]; bb+=x[i-lag]*x[i-lag] }
            scores[lag] = if (aa*bb>0) ab/sqrt(aa*bb) else 0.0
        }
        val peaks = (minLag..maxLag).filter {
            scores[it]>=scores[it-1] && scores[it]>=scores[it+1] && scores[it]>=0.2
        }
        var lagBest = peaks.maxByOrNull { scores[it] } ?: 0
        // A shorter period is accepted only if its own correlation is strong.
        // This avoids blindly doubling slow songs or halving fast songs.
        if (lagBest>0) {
            val strongest = scores[lagBest]
            val originalLag = lagBest
            for (candidate in peaks.sorted()) {
                val ratio = originalLag.toDouble()/candidate
                val multiple = ratio.roundToInt()
                if (candidate < originalLag && multiple in 2..3 &&
                    abs(ratio-multiple)<=0.12 && scores[candidate]>=strongest*0.78) {
                    lagBest=candidate
                    break
                }
            }
        }
        val best = if(lagBest>0) scores[lagBest] else 0.0
        val refinedLag = if(lagBest>0) {
            val a=scores[lagBest-1]; val b=scores[lagBest]; val c=scores[lagBest+1]
            val denominator=a-2*b+c
            lagBest + if(abs(denominator)>1e-12) (0.5*(a-c)/denominator).coerceIn(-0.5,0.5) else 0.0
        } else 0.0
        val major=doubleArrayOf(6.35,2.23,3.48,2.33,4.38,4.09,2.52,5.19,2.39,3.66,2.29,2.88)
        val minor=doubleArrayOf(6.33,2.68,3.52,5.38,2.60,3.53,2.54,4.75,3.98,2.69,3.34,3.17)
        val names=listOf("C","C#","D","D#","E","F","F#","G","G#","A","A#","B")
        var key:String?=null; var keyScore=0.0
        val cm=chroma.average()
        for (root in 0..11) for (mode in 0..1) {
            val p=if(mode==0) major else minor
            val pm=p.average()
            var ab=0.0; var aa=0.0; var bb=0.0
            for (i in 0..11) { val a=chroma[(i+root)%12]-cm; val b=p[i]-pm; ab+=a*b; aa+=a*a; bb+=b*b }
            val s=if(aa*bb>0) ab/sqrt(aa*bb) else 0.0
            if(s>keyScore) { keyScore=s; key=names[root]+if(mode==0) " major" else " minor" }
        }
        return Result(if(best>=0.2 && lagBest>0) fps*60/refinedLag else null, if(keyScore>=0.4) key else null,best,keyScore)
    }
}
