#include <jni.h>
#include <cmath>
#include <vector>
#include <algorithm>
#include <cstdint>
#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__)
#include <emmintrin.h>
#endif

// Preserve the original double-precision radix-2 FFT and recurrence, without fast-math.
namespace {
struct Plan {
    int n=0; bool inverse=false;
    std::vector<int> swaps;
    std::vector<double> wr,wi;
    void prepare(int size,bool inv) {
        if(n==size && inverse==inv) return;
        n=size;inverse=inv;swaps.clear();wr.assign(n,0);wi.assign(n,0);
        int j=0;
        for(int k=1;k<n;++k){int bit=n>>1;while(j&bit){j^=bit;bit>>=1;}j^=bit;if(k<j){swaps.push_back(k);swaps.push_back(j);}}
        for(int len=2;len<=n;len*=2){
            const int h=len/2;const double angle=(inv?2.0:-2.0)*3.14159265358979323846/len;
            const double cr=std::cos(angle),ci=std::sin(angle);
            double a=1,b=0;
            for(int k=0;k<h;++k){wr[h+k]=a;wi[h+k]=b;const double next=a*cr-b*ci;b=a*ci+b*cr;a=next;}
        }
    }
};
thread_local Plan forwardPlan,inversePlan;
void fft(double* r,double* i,int n,bool inverse) {
    Plan& p=inverse?inversePlan:forwardPlan;p.prepare(n,inverse);
    for(size_t k=0;k<p.swaps.size();k+=2){const int a=p.swaps[k],b=p.swaps[k+1];std::swap(r[a],r[b]);std::swap(i[a],i[b]);}
    for(int len=2;len<=n;len*=2){
        const int h=len/2;
        for(int base=0;base<n;base+=len){
            int k=0;
#if defined(__aarch64__)
            for(;k+1<h;k+=2){
                const int a=base+k,b=a+h;
                const float64x2_t ar=vld1q_f64(r+a),ai=vld1q_f64(i+a),br=vld1q_f64(r+b),bi=vld1q_f64(i+b);
                const float64x2_t wr=vld1q_f64(p.wr.data()+h+k),wi=vld1q_f64(p.wi.data()+h+k);
                const float64x2_t tr=vsubq_f64(vmulq_f64(br,wr),vmulq_f64(bi,wi));
                const float64x2_t ti=vaddq_f64(vmulq_f64(br,wi),vmulq_f64(bi,wr));
                vst1q_f64(r+b,vsubq_f64(ar,tr));vst1q_f64(i+b,vsubq_f64(ai,ti));
                vst1q_f64(r+a,vaddq_f64(ar,tr));vst1q_f64(i+a,vaddq_f64(ai,ti));
            }
#elif defined(__x86_64__)
            // SSE2 is baseline on x86_64 Android; use the same double-precision butterfly as NEON.
            for(;k+1<h;k+=2){
                const int a=base+k,b=a+h;
                const __m128d ar=_mm_loadu_pd(r+a),ai=_mm_loadu_pd(i+a),br=_mm_loadu_pd(r+b),bi=_mm_loadu_pd(i+b);
                const __m128d wr=_mm_loadu_pd(p.wr.data()+h+k),wi=_mm_loadu_pd(p.wi.data()+h+k);
                const __m128d tr=_mm_sub_pd(_mm_mul_pd(br,wr),_mm_mul_pd(bi,wi));
                const __m128d ti=_mm_add_pd(_mm_mul_pd(br,wi),_mm_mul_pd(bi,wr));
                _mm_storeu_pd(r+b,_mm_sub_pd(ar,tr));_mm_storeu_pd(i+b,_mm_sub_pd(ai,ti));
                _mm_storeu_pd(r+a,_mm_add_pd(ar,tr));_mm_storeu_pd(i+a,_mm_add_pd(ai,ti));
            }
#endif
            for(;k<h;++k){const int a=base+k,b=a+h;const double wr=p.wr[h+k],wi=p.wi[h+k];
                const double tr=r[b]*wr-i[b]*wi,ti=r[b]*wi+i[b]*wr;
                r[b]=r[a]-tr;i[b]=i[a]-ti;r[a]+=tr;i[a]+=ti;}
        }
    }
}
void fail(JNIEnv* e,const char* msg){e->ThrowNew(e->FindClass("java/lang/IllegalArgumentException"),msg);}
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_musicstudiopro_NativeAudioDsp_fftNative
(JNIEnv* e,jobject,jdoubleArray real,jdoubleArray imag,jboolean inverse){
    if(!real||!imag){fail(e,"FFT arrays missing");return JNI_FALSE;}
    const int n=e->GetArrayLength(real);
    if(n<2||n>16384||(n&(n-1))||e->GetArrayLength(imag)!=n){fail(e,"Invalid FFT size");return JNI_FALSE;}
    double* r=e->GetDoubleArrayElements(real,nullptr);if(!r)return JNI_FALSE;
    double* i=e->GetDoubleArrayElements(imag,nullptr);
    if(!i){e->ReleaseDoubleArrayElements(real,r,JNI_ABORT);return JNI_FALSE;}
    try{fft(r,i,n,inverse);}catch(...){e->ReleaseDoubleArrayElements(imag,i,JNI_ABORT);e->ReleaseDoubleArrayElements(real,r,JNI_ABORT);return JNI_FALSE;}
    e->ReleaseDoubleArrayElements(imag,i,0);e->ReleaseDoubleArrayElements(real,r,0);return JNI_TRUE;
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_musicstudiopro_NativeAudioDsp_unpackNative
(JNIEnv* e,jobject,jbyteArray bytes,jfloatArray audio,jint frames,jint window){
    if(!bytes||!audio||frames<0||window<=0||frames>window||e->GetArrayLength(bytes)<4LL*frames||e->GetArrayLength(audio)!=2LL*window){fail(e,"Invalid PCM shape");return JNI_FALSE;}
    jbyte* raw=e->GetByteArrayElements(bytes,nullptr);if(!raw)return JNI_FALSE;
    jfloat* out=e->GetFloatArrayElements(audio,nullptr);
    if(!out){e->ReleaseByteArrayElements(bytes,raw,JNI_ABORT);return JNI_FALSE;}
    std::fill(out,out+2*window,0.f);
    const uint8_t* p=reinterpret_cast<const uint8_t*>(raw);
    int j=0;
#if defined(__aarch64__)
    // Android arm64 is little endian; deinterleave 8 stereo PCM16 frames per vector.
    for(;j+8<=frames;j+=8){
        const int16x8x2_t v=vld2q_s16(reinterpret_cast<const int16_t*>(p+4*j));
        for(int ch=0;ch<2;++ch){const int16x8_t a=v.val[ch];float* dst=out+ch*window+j;
            vst1q_f32(dst,vmulq_n_f32(vcvtq_f32_s32(vmovl_s16(vget_low_s16(a))),1.f/32768.f));
            vst1q_f32(dst+4,vmulq_n_f32(vcvtq_f32_s32(vmovl_s16(vget_high_s16(a))),1.f/32768.f));}
    }
#endif
    for(;j<frames;++j)for(int ch=0;ch<2;++ch){const int k=4*j+2*ch;const int v=p[k]|(p[k+1]<<8);out[ch*window+j]=(v>=32768?v-65536:v)/32768.f;}
    e->ReleaseFloatArrayElements(audio,out,0);e->ReleaseByteArrayElements(bytes,raw,JNI_ABORT);return JNI_TRUE;
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_musicstudiopro_NativeAudioDsp_neonNative(JNIEnv*,jobject){
#if defined(__aarch64__)
return JNI_TRUE;
#else
return JNI_FALSE;
#endif
}
