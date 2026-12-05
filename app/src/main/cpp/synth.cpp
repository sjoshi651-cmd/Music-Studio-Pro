#include <jni.h>
#include <fluidsynth.h>
#include <memory>
#include <algorithm>
#include <vector>
#include <cstdio>
#include <cstdint>
#include <cmath>
#include <unistd.h>
struct Utf {
 JNIEnv* e; jstring s; const char* p;
 Utf(JNIEnv* e,jstring s):e(e),s(s),p(s?e->GetStringUTFChars(s,nullptr):nullptr){}
 ~Utf(){if(p)e->ReleaseStringUTFChars(s,p);}
};
struct Playback { fluid_synth_t* synth; int program; int bank; };
static int playbackEvent(void* data, fluid_midi_event_t* event) {
 auto* p=static_cast<Playback*>(data);
 int type=fluid_midi_event_get_type(event);
 if(p->program>=0 && (p->bank==128 ? fluid_midi_event_get_channel(event)==9 : fluid_midi_event_get_channel(event)!=9) &&
    (type==0xc0 || (type==0xb0 && (fluid_midi_event_get_control(event)==0 || fluid_midi_event_get_control(event)==32)))) return FLUID_OK;
 return fluid_synth_handle_midi_event(p->synth,event);
}
extern "C" JNIEXPORT jlong JNICALL Java_com_musicstudiopro_FluidSynthEngine_renderNative(JNIEnv* env,jobject,jstring sf,jstring midi,jstring out,jint rate,jlong maxFrames,jint bank,jint program,jobject cancellation){
 jmethodID cancelled=nullptr;
 if(cancellation){
   jclass cls=env->GetObjectClass(cancellation);
   if(!cls)return -10;
   cancelled=env->GetMethodID(cls,"invoke","()Ljava/lang/Object;");
   env->DeleteLocalRef(cls);
   if(!cancelled)return -10;
 }
 Utf a(env,sf),b(env,midi),c(env,out);
 if(!a.p||!b.p||!c.p||rate<8000||rate>96000||maxFrames<=0)return -1;
 std::unique_ptr<fluid_settings_t,decltype(&delete_fluid_settings)> settings(new_fluid_settings(),delete_fluid_settings);
 if(!settings)return -2;
 fluid_settings_setnum(settings.get(),"synth.sample-rate",rate);
 fluid_settings_setnum(settings.get(),"synth.gain",0.5);
 fluid_settings_setstr(settings.get(),"player.timing-source","sample");
 std::unique_ptr<fluid_synth_t,decltype(&delete_fluid_synth)> synth(new_fluid_synth(settings.get()),delete_fluid_synth);
 if(!synth)return -3;
 int id=fluid_synth_sfload(synth.get(),a.p,1);
 if(id<0)return -4;
 // Basic Pitch uses independent melodic channels for simultaneous pitch bends.
 // Select drum kits on channel 10 only; melodic presets preserve channel 10.
 if(program>=0){
   for(int channel=0;channel<16;++channel){
     if(bank==128 ? channel!=9 : channel==9)continue;
     if(fluid_synth_program_select(synth.get(),channel,id,bank,program)!=FLUID_OK)return -5;
   }
 }
 std::unique_ptr<fluid_player_t,decltype(&delete_fluid_player)> player(new_fluid_player(synth.get()),delete_fluid_player);
 if(!player)return -6;
 Playback playback{synth.get(),program,bank};
 if(fluid_player_set_playback_callback(player.get(),playbackEvent,&playback)!=FLUID_OK ||
    fluid_player_add(player.get(),b.p)!=FLUID_OK||fluid_player_play(player.get())!=FLUID_OK)return -6;
 std::unique_ptr<FILE,decltype(&fclose)> file(fopen(c.p,"wb"),fclose);
 if(!file)return -7;
 std::vector<int16_t> pcm(512*2);
 jlong frames=0;
 while(fluid_player_get_status(player.get())==FLUID_PLAYER_PLAYING && frames<maxFrames){
 if(cancelled){
   jobject value=env->CallObjectMethod(cancellation,cancelled);
   if(env->ExceptionCheck()||!value)return -10;
   jclass cls=env->GetObjectClass(value);
   jmethodID booleanValue=env->GetMethodID(cls,"booleanValue","()Z");
   jboolean stop=booleanValue?env->CallBooleanMethod(value,booleanValue):JNI_TRUE;
   env->DeleteLocalRef(cls);
   env->DeleteLocalRef(value);
   if(env->ExceptionCheck()||stop)return -10;
 }
 int n=(int)std::min<jlong>(512,maxFrames-frames);
 if(fluid_synth_write_s16(synth.get(),n,pcm.data(),0,2,pcm.data(),1,2)!=FLUID_OK||fwrite(pcm.data(),4,n,file.get())!=(size_t)n)return -8;
 frames+=n;
 }
 if(fluid_player_get_status(player.get())==FLUID_PLAYER_PLAYING)return -9;
 if(fflush(file.get())!=0)return -8;
 return frames;
}
