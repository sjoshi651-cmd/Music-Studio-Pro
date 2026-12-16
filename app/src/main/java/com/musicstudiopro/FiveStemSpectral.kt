package com.musicstudiopro

import kotlin.math.*

/** MDX23C centered, reflect-padded, unnormalized complex STFT; Nyquist omitted. */
internal object FiveStemSpectral {
    const val N=2048
    const val H=512
    const val LENGTH=523776
    const val FRAMES=1024
    const val BINS=1024
    const val SIZE=4*BINS*FRAMES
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
        if(inverse)for(k in 0 until N){r[k]/=N.toDouble();i[k]/=N.toDouble()}
    }

    fun reflect(index:Long,length:Long):Long {
        require(length>1)
        val period=2*(length-1)
        val p=((index%period)+period)%period
        return if(p<length)p else period-p
    }
    fun encode(mix:FloatArray,cancelled:()->Boolean={false}):FloatArray {
        require(mix.size==2*LENGTH)
        val out=FloatArray(SIZE)
        val r=DoubleArray(N);val im=DoubleArray(N)
        for(c in 0..1)for(t in 0 until FRAMES){
            check(!cancelled()){"Cancelled"}
            for(k in 0 until N){
                val p=reflect((t*H+k-N/2).toLong(),LENGTH.toLong()).toInt()
                r[k]=mix[c*LENGTH+p]*window[k];im[k]=0.0
            }
            fft(r,im,false)
            for(f in 0 until BINS){
                out[(2*c*BINS+f)*FRAMES+t]=r[f].toFloat()
                out[((2*c+1)*BINS+f)*FRAMES+t]=im[f].toFloat()
            }
        }
        return out
    }
    fun decode(freq:FloatArray,cancelled:()->Boolean={false}):FloatArray {
        require(freq.size==SIZE)
        val out=FloatArray(2*LENGTH)
        val r=DoubleArray(N);val im=DoubleArray(N)
        val norm=DoubleArray(LENGTH)
        for(t in 0 until FRAMES)for(k in 0 until N){
            val p=t*H+k-N/2
            if(p in 0 until LENGTH)norm[p]+=window[k]*window[k]
        }
        for(c in 0..1){
            val sum=DoubleArray(LENGTH)
            for(t in 0 until FRAMES){
                check(!cancelled()){"Cancelled"}
                r.fill(0.0);im.fill(0.0)
                for(f in 0 until BINS){
                    r[f]=freq[(2*c*BINS+f)*FRAMES+t].toDouble()
                    im[f]=freq[((2*c+1)*BINS+f)*FRAMES+t].toDouble()
                    if(f>0){r[N-f]=r[f];im[N-f]=-im[f]}
                }
                fft(r,im,true)
                for(k in 0 until N){
                    val p=t*H+k-N/2
                    if(p in 0 until LENGTH)sum[p]+=r[k]*window[k]
                }
            }
            for(p in 0 until LENGTH)out[c*LENGTH+p]=(sum[p]/norm[p]).toFloat()
        }
        return out
    }
}
