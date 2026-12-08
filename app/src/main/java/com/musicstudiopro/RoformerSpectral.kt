package com.musicstudiopro

import kotlin.math.*

/** PyTorch centered reflect STFT, frequency/channel/complex interleaving.
 * Separate from HDemucs padding and normalization conventions. */
object RoformerSpectral {
    data class Spec(val samples:Int,val channels:Int=2,val n:Int=2048,val hop:Int=512,val win:Int=n,val normalized:Boolean=false,val zeroDc:Boolean=true) {
        init { require(n>=2 && n and (n-1)==0 && win in 1..n && hop in 1..win && samples>n/2 && channels in 1..2) }
        val frames=1+samples/hop
        val bins=n/2+1
        val width=bins*channels*2
    }
    private fun fft(r:DoubleArray,i:DoubleArray,inverse:Boolean) {
        val n=r.size
        var j=0
        for(k in 1 until n){
            var bit=n shr 1
            while(j and bit != 0){j=j xor bit;bit=bit shr 1}
            j=j xor bit
            if(k<j){val a=r[k];r[k]=r[j];r[j]=a;val b=i[k];i[k]=i[j];i[j]=b}
        }
        var len=2
        while(len<=n){
            val angle=(if(inverse) 2 else -2)*PI/len
            val cr=cos(angle);val ci=sin(angle)
            for(base in 0 until n step len){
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
    }
    private fun window(s:Spec)=DoubleArray(s.n){k->
        val p=k-(s.n-s.win)/2
        if(p in 0 until s.win) 0.5-0.5*cos(2*PI*p/s.win) else 0.0
    }
    private fun reflect(p:Int,n:Int):Int {
        val period=2*(n-1)
        val q=((p%period)+period)%period
        return if(q<n)q else period-q
    }
    fun encode(audio:FloatArray,s:Spec,out:FloatArray=FloatArray(s.frames*s.width)):FloatArray {
        require(audio.size==s.samples*s.channels && out.size==s.frames*s.width)
        val w=window(s);val r=DoubleArray(s.n);val i=DoubleArray(s.n)
        val scale=if(s.normalized)1/sqrt(s.n.toDouble()) else 1.0
        for(t in 0 until s.frames) for(c in 0 until s.channels){
            for(k in 0 until s.n){r[k]=audio[c*s.samples+reflect(t*s.hop+k-s.n/2,s.samples)]*w[k];i[k]=0.0}
            fft(r,i,false)
            for(f in 0 until s.bins){
                val p=t*s.width+2*(f*s.channels+c)
                out[p]=(r[f]*scale).toFloat();out[p+1]=(i[f]*scale).toFloat()
            }
        }
        return out
    }
    fun reconstruct(spectral:FloatArray,mask:FloatArray,s:Spec):FloatArray {
        require(spectral.size==s.frames*s.width && mask.size==spectral.size)
        val out=FloatArray(s.samples*s.channels)
        val w=window(s);val r=DoubleArray(s.n);val i=DoubleArray(s.n)
        val norm=DoubleArray(s.samples)
        val scale=if(s.normalized)1/sqrt(s.n.toDouble()) else 1.0/s.n
        for(t in 0 until s.frames) for(k in 0 until s.n){
            val p=t*s.hop+k-s.n/2
            if(p in 0 until s.samples)norm[p]+=w[k]*w[k]
        }
        require(norm.all{it>1e-11})
        for(c in 0 until s.channels){
            val sum=DoubleArray(s.samples)
            for(t in 0 until s.frames){
                r.fill(0.0);i.fill(0.0)
                for(f in 0 until s.bins){
                    if(f==0 && s.zeroDc)continue
                    val p=t*s.width+2*(f*s.channels+c)
                    val a=spectral[p].toDouble();val b=spectral[p+1].toDouble()
                    val u=mask[p].toDouble();val v=mask[p+1].toDouble()
                    r[f]=a*u-b*v;i[f]=a*v+b*u
                    if(f>0 && f<s.n/2){r[s.n-f]=r[f];i[s.n-f]=-i[f]}
                }
                i[0]=0.0;i[s.n/2]=0.0
                fft(r,i,true)
                for(k in 0 until s.n){
                    val p=t*s.hop+k-s.n/2
                    if(p in 0 until s.samples)sum[p]+=r[k]*w[k]*scale
                }
            }
            for(p in 0 until s.samples){val v=(sum[p]/norm[p]).toFloat();require(v.isFinite());out[c*s.samples+p]=v}
        }
        return out
    }
}
