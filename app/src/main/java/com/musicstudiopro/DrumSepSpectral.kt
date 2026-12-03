package com.musicstudiopro

import kotlin.math.*

/** HDemucs hybrid spectral convention; requires parity validation for the selected export. */
object DrumSepSpectral {
    const val N=4096
    const val H=1024
    const val LENGTH=441000
    const val FRAMES=431
    const val BINS=2048
    private val window=DoubleArray(N){0.5-0.5*cos(2*PI*it/N)}
    private fun fft(r:DoubleArray,i:DoubleArray,inverse:Boolean) {
        var j=0
        for(k in 1 until N) {
            var bit=N shr 1
            while(j and bit != 0){j=j xor bit;bit=bit shr 1}
            j=j xor bit
            if(k<j){val a=r[k];r[k]=r[j];r[j]=a;val b=i[k];i[k]=i[j];i[j]=b}
        }
        var len=2
        while(len<=N){
            val angle=(if(inverse) 2 else -2)*PI/len
            val cr=cos(angle);val ci=sin(angle)
            for(base in 0 until N step len){
                var wr=1.0;var wi=0.0
                for(k in 0 until len/2){
                    val a=base+k;val b=a+len/2
                    val tr=r[b]*wr-i[b]*wi;val ti=r[b]*wi+i[b]*wr
                    r[b]=r[a]-tr;i[b]=i[a]-ti;r[a]+=tr;i[a]+=ti
                    val next=wr*cr-wi*ci;wi=wr*ci+wi*cr;wr=next
                }
            }
            len*=2
        }
        for(k in 0 until N){r[k]/=64.0;i[k]/=64.0}
    }
    private fun reflect(index:Int,length:Int):Int {
        val period=2*(length-1)
        val p=((index%period)+period)%period
        return if(p<length)p else period-p
    }
    fun encode(mix:FloatArray):FloatArray {
        require(mix.size==2*LENGTH)
        val out=FloatArray(4*BINS*FRAMES)
        val r=DoubleArray(N);val i=DoubleArray(N)
        val padded=FRAMES*H+3072
        for(c in 0..1) for(t in 0 until FRAMES){
            for(k in 0 until N){
                val p=reflect(t*H+k,padded)
                r[k]=mix[c*LENGTH+reflect(p-1536,LENGTH)]*window[k]
                i[k]=0.0
            }
            fft(r,i,false)
            for(f in 0 until BINS){
                out[((2*c)*BINS+f)*FRAMES+t]=r[f].toFloat()
                out[((2*c+1)*BINS+f)*FRAMES+t]=i[f].toFloat()
            }
        }
        return out
    }
    fun decode(freq:FloatArray):FloatArray {
        require(freq.size==4*BINS*FRAMES)
        val out=FloatArray(2*LENGTH)
        val r=DoubleArray(N);val i=DoubleArray(N)
        val norm=DoubleArray(LENGTH)
        for(t in -2 until FRAMES+2) for(k in 0 until N){
            val p=t*H+k-1536
            if(p in 0 until LENGTH) norm[p]+=window[k]*window[k]
        }
        for(c in 0..1){
            val sum=DoubleArray(LENGTH)
            for(t in 0 until FRAMES){
                r.fill(0.0);i.fill(0.0)
                for(f in 0 until BINS){
                    r[f]=freq[((2*c)*BINS+f)*FRAMES+t].toDouble()
                    i[f]=freq[((2*c+1)*BINS+f)*FRAMES+t].toDouble()
                    if(f>0){r[N-f]=r[f];i[N-f]=-i[f]}
                }
                fft(r,i,true)
                for(k in 0 until N){
                    val p=t*H+k-1536
                    if(p in 0 until LENGTH)sum[p]+=r[k]*window[k]
                }
            }
            for(p in 0 until LENGTH)out[c*LENGTH+p]=(sum[p]/norm[p]).toFloat()
        }
        return out
    }
}
