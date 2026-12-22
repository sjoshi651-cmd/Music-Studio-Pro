#include <jni.h>
#include <sfizz.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <memory>
#include <vector>

namespace {
struct Utf {
    JNIEnv* env; jstring value; const char* p;
    Utf(JNIEnv* e,jstring s):env(e),value(s),p(e->GetStringUTFChars(s,nullptr)){}
    ~Utf(){if(p)env->ReleaseStringUTFChars(value,p);}
};
using Synth=std::unique_ptr<sfizz_synth_t,decltype(&sfizz_free)>;
using Out=std::unique_ptr<FILE,decltype(&fclose)>;
bool word(FILE* f,uint32_t x,int n) {
    for(int i=0;i<n;++i)if(fputc((x>>(8*i))&255,f)==EOF)return false;
    return true;
}
bool header(FILE* f,uint32_t frames) {
    return fwrite("RIFF",1,4,f)==4 && word(f,36+frames*4,4) &&
      fwrite("WAVEfmt ",1,8,f)==8 && word(f,16,4) && word(f,1,2) &&
      word(f,2,2) && word(f,44100,4) && word(f,176400,4) &&
      word(f,4,2) && word(f,16,2) && fwrite("data",1,4,f)==4 && word(f,frames*4,4);
}
Synth load(const char* path) {
    Synth s(sfizz_create_synth(),sfizz_free);
    if(!s)return s;
    sfizz_set_sample_rate(s.get(),44100);
    sfizz_set_samples_per_block(s.get(),512);
    sfizz_set_num_voices(s.get(),128);
    if(!sfizz_load_file(s.get(),path) || sfizz_get_num_regions(s.get())<=0)return Synth(nullptr,sfizz_free);
    return s;
}
}
extern "C" JNIEXPORT jint JNICALL
Java_com_musicstudiopro_sfz_SfizzEngine_inspectNative(JNIEnv* e,jobject,jstring sf) {
    try {Utf p(e,sf);if(!p.p)return -1;auto s=load(p.p);return s?sfizz_get_num_regions(s.get()):-2;}
    catch(...){return -3;}
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_musicstudiopro_sfz_SfizzEngine_renderNative(JNIEnv* e,jobject,jstring sf,jstring out,jlong frames,
      jlongArray offsets,jintArray keys,jintArray velocities,jbooleanArray ons,jobject cancelled) {
    try {
        const int n=e->GetArrayLength(offsets);
        if(frames<=0 || frames>1073741814 || n<=0 || n>500000 ||
           e->GetArrayLength(keys)!=n || e->GetArrayLength(velocities)!=n || e->GetArrayLength(ons)!=n)return -1;
        std::vector<jlong> at(n);std::vector<jint> key(n),vel(n);std::vector<jboolean> on(n);
        e->GetLongArrayRegion(offsets,0,n,at.data());e->GetIntArrayRegion(keys,0,n,key.data());
        e->GetIntArrayRegion(velocities,0,n,vel.data());e->GetBooleanArrayRegion(ons,0,n,on.data());
        if(e->ExceptionCheck())return -1;
        for(int i=0;i<n;++i)if(at[i]<0 || at[i]>=frames || (i && at[i]<at[i-1]) || key[i]<0 || key[i]>127 || vel[i]<0 || vel[i]>127)return -1;
        auto cls=e->GetObjectClass(cancelled);if(!cls)return -1;
        auto invoke=e->GetMethodID(cls,"invoke","()Ljava/lang/Object;");if(!invoke)return -1;
        auto boolClass=e->FindClass("java/lang/Boolean");if(!boolClass)return -1;
        auto boolValue=e->GetMethodID(boolClass,"booleanValue","()Z");if(!boolValue)return -1;
        auto isCancelled=[&]{
            auto obj=e->CallObjectMethod(cancelled,invoke);
            if(e->ExceptionCheck() || !obj)return true;
            bool v=e->CallBooleanMethod(obj,boolValue);e->DeleteLocalRef(obj);
            return v || e->ExceptionCheck();
        };
        if(isCancelled())return -10;
        Utf path(e,sf),dest(e,out);if(!path.p || !dest.p)return -1;
        // Reject unmapped drum events instead of dropping them silently.
        // Test each used pitch using its actual first velocity in a separate synth
        // so round-robin state of the real render starts fresh.
        {
            auto probe=load(path.p);if(!probe)return -2;
            sfizz_enable_freewheeling(probe.get());
            bool tested[128]={};
            float l[512],r[512];float* channels[]={l,r};
            for(int i=0;i<n;++i){
                if(!on[i] || tested[key[i]])continue;
                tested[key[i]]=true;
                sfizz_all_sound_off(probe.get());
                sfizz_send_note_on(probe.get(),0,key[i],vel[i]);
                bool heard=false;
                for(int block=0;block<35;++block){
                    if(isCancelled())return -10;
                    sfizz_render_block(probe.get(),channels,2,512);
                    for(int j=0;j<512;++j)if(std::abs(l[j])+std::abs(r[j])>1e-6f){heard=true;break;}
                    if(heard)break;
                }
                if(!heard)return -1000-key[i];
            }
        }
        auto s=load(path.p);if(!s)return -2;
        sfizz_enable_freewheeling(s.get());
        Out f(fopen(dest.p,"wb"),fclose);if(!f || !header(f.get(),static_cast<uint32_t>(frames)))return -4;
        float left[512],right[512];float* channels[]={left,right};
        unsigned char pcm[512*4];int cursor=0;bool nonzero=false;
        for(jlong pos=0;pos<frames;) {
            if(isCancelled())return -10;
            int block=static_cast<int>(std::min<jlong>(512,frames-pos));
            while(cursor<n && at[cursor]<pos+block) {
                int delta=static_cast<int>(at[cursor]-pos);
                if(on[cursor])sfizz_send_note_on(s.get(),delta,key[cursor],vel[cursor]);
                else sfizz_send_note_off(s.get(),delta,key[cursor],vel[cursor]);
                ++cursor;
            }
            sfizz_render_block(s.get(),channels,2,block);
            for(int i=0;i<block;++i)for(int channel=0;channel<2;++channel) {
                float sample=channels[channel][i];if(!std::isfinite(sample))return -5;
                // Leave 6 dB of headroom for multi-mic kits; no per-hit normalization.
                int16_t v=static_cast<int16_t>(std::lrint(std::clamp(sample*0.5f,-1.0f,0.9999695f)*32768.0f));
                auto u=static_cast<uint16_t>(v);pcm[4*i+2*channel]=u&255;pcm[4*i+2*channel+1]=u>>8;
                nonzero|=v!=0;
            }
            if(fwrite(pcm,4,block,f.get())!=static_cast<size_t>(block))return -4;
            pos+=block;
        }
        if(!nonzero)return -6;
        if(fflush(f.get())!=0)return -4;
        return frames;
    }catch(...){return -3;}
}
