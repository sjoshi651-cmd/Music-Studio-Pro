// Native macOS ARM64 development helper, ported from the Android FluidSynth engine.
#include <fluidsynth.h>
#include <algorithm>
#include <array>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <string>
#include <unistd.h>
#include <fcntl.h>

namespace fs=std::filesystem;
static void check(bool ok,const char* msg){if(!ok)throw std::runtime_error(msg);}
static bool cancelled(const fs::path& p){return !p.empty() && fs::exists(p);}
struct Playback{fluid_synth_t* synth;};
static int playback(void* data,fluid_midi_event_t* e){
    auto* p=static_cast<Playback*>(data);
    const int type=fluid_midi_event_get_type(e);
    if(fluid_midi_event_get_channel(e)!=9 && (type==0xc0 || (type==0xb0 &&
        (fluid_midi_event_get_control(e)==0 || fluid_midi_event_get_control(e)==32))))return FLUID_OK;
    return fluid_synth_handle_midi_event(p->synth,e);
}
static void bytes(FILE* f,const void* p,size_t n){check(fwrite(p,1,n,f)==n,"Output write failed");}
static void u16(FILE* f,uint16_t n){unsigned char b[]={static_cast<unsigned char>(n),static_cast<unsigned char>(n>>8)};bytes(f,b,2);}
static void u32(FILE* f,uint32_t n){u16(f,n&65535);u16(f,n>>16);}
static void header(FILE* f,uint32_t frames){
    bytes(f,"RIFF",4);u32(f,36+frames*4);bytes(f,"WAVEfmt ",8);u32(f,16);
    u16(f,1);u16(f,2);u32(f,44100);u32(f,176400);u16(f,4);u16(f,16);
    bytes(f,"data",4);u32(f,frames*4);
}
static long long number(const char* s){
    size_t pos=0;auto n=std::stoll(s,&pos);check(pos==std::string(s).size(),"Invalid numeric argument");return n;
}
int main(int argc,char** argv){
    // Helper is invoked only through the checked SF2/MIDI wrapper.
    fs::path temp;
    try{
        if(argc==2 && std::string(argv[1])=="--self-test"){
            std::unique_ptr<fluid_settings_t,decltype(&delete_fluid_settings)> settings(new_fluid_settings(),delete_fluid_settings);
            check(bool(settings),"Cannot create settings");
            fluid_settings_setnum(settings.get(),"synth.sample-rate",44100);
            std::unique_ptr<fluid_synth_t,decltype(&delete_fluid_synth)> synth(new_fluid_synth(settings.get()),delete_fluid_synth);
            check(bool(synth),"Cannot create synth");
            std::array<int16_t,128> pcm{};
            check(fluid_synth_write_s16(synth.get(),64,pcm.data(),0,2,pcm.data(),1,2)==FLUID_OK,"Synth self-test failed");
            std::cout<<"{\"status\":\"ok\",\"frames\":64,\"sample_rate\":44100}"<<std::endl;
            return 0;
        }
        check(argc==8,"Usage: studio-synth sf2 midi output.wav frames bank program cancel-file");
        fs::path sf=argv[1],midi=argv[2],out=argv[3],flag=argv[7];
        const auto frames=number(argv[4]),bank=number(argv[5]),program=number(argv[6]);
        check(frames>0 && frames<=(UINT32_MAX-36LL)/4 && bank>=0 && bank<=16383 && bank!=128 && program>=0 && program<=127,"Invalid render arguments");
        check(fs::is_regular_file(sf) && fs::file_size(sf)>=12 && fs::file_size(sf)<=1500000000ULL,"Invalid SF2 size");
        check(fs::is_regular_file(midi) && fs::file_size(midi)<=128*1024*1024,"Invalid MIDI size");
        check(!fs::exists(out),"Output already exists");
        check(!cancelled(flag),"Cancelled");
        std::unique_ptr<fluid_settings_t,decltype(&delete_fluid_settings)> settings(new_fluid_settings(),delete_fluid_settings);
        check(bool(settings),"Cannot create settings");
        fluid_settings_setnum(settings.get(),"synth.sample-rate",44100);
        fluid_settings_setnum(settings.get(),"synth.gain",0.5);
        fluid_settings_setstr(settings.get(),"player.timing-source","sample");
        std::unique_ptr<fluid_synth_t,decltype(&delete_fluid_synth)> synth(new_fluid_synth(settings.get()),delete_fluid_synth);
        check(bool(synth),"Cannot create synth");
        int id=fluid_synth_sfload(synth.get(),sf.c_str(),1);
        check(id>=0,"Cannot load SoundFont");
        for(int c=0;c<16;c++)if(c!=9)check(fluid_synth_program_select(synth.get(),c,id,int(bank),int(program))==FLUID_OK,"Preset unavailable");
        Playback context{synth.get()};
        std::unique_ptr<fluid_player_t,decltype(&delete_fluid_player)> player(new_fluid_player(synth.get()),delete_fluid_player);
        check(bool(player),"Cannot create MIDI player");
        check(fluid_player_set_playback_callback(player.get(),playback,&context)==FLUID_OK &&
              fluid_player_add(player.get(),midi.c_str())==FLUID_OK &&
              fluid_player_play(player.get())==FLUID_OK,"Cannot start MIDI player");
        check(!cancelled(flag),"Cancelled");
        std::string pattern=(out.parent_path()/".studio-synth-XXXXXX").string();
        int fd=mkstemp(pattern.data());check(fd>=0,"Cannot create temporary WAV");
        temp=pattern;
        FILE* raw=fdopen(fd,"wb");
        if(!raw){close(fd);throw std::runtime_error("Cannot open temporary WAV");}
        std::unique_ptr<FILE,decltype(&fclose)> file(raw,fclose);
        header(file.get(),uint32_t(frames));
        std::array<int16_t,1024> pcm{};
        long long rendered=0,written=0;
        const long long limit=frames+441000;
        while(fluid_player_get_status(player.get())==FLUID_PLAYER_PLAYING && rendered<limit){
            check(!cancelled(flag),"Cancelled");
            int n=int(std::min<long long>(512,limit-rendered));
            check(fluid_synth_write_s16(synth.get(),n,pcm.data(),0,2,pcm.data(),1,2)==FLUID_OK,"Synthesis failed");
            int emit=int(std::min<long long>(n,std::max(0LL,frames-written)));
            if(emit){bytes(file.get(),pcm.data(),size_t(emit)*4);written+=emit;}
            rendered+=n;
        }
        check(fluid_player_get_status(player.get())!=FLUID_PLAYER_PLAYING,"MIDI exceeds render limit");
        pcm.fill(0);
        while(written<frames){
            check(!cancelled(flag),"Cancelled");
            int n=int(std::min<long long>(512,frames-written));bytes(file.get(),pcm.data(),size_t(n)*4);written+=n;
        }
        check(!cancelled(flag),"Cancelled");
        check(fflush(file.get())==0 && fsync(fileno(file.get()))==0,"Cannot synchronize output");
        check(fclose(file.release())==0,"Cannot close output");
        check(fs::file_size(temp)==44+frames*4ULL,"Incorrect output length");
        check(link(temp.c_str(),out.c_str())==0,"Cannot publish WAV");
        fs::remove(temp);temp.clear();
        std::cout<<"{\"frames\":"<<written<<",\"rendered_frames\":"<<rendered<<"}"<<std::endl;
        return 0;
    }catch(const std::exception& e){
        if(!temp.empty()){std::error_code ec;fs::remove(temp,ec);}
        std::cerr<<e.what()<<std::endl;return 1;
    }
}
