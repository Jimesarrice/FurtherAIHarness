#include <jni.h>
#include <atomic>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>
#include "qwen3_tts.h"
#include "qwen3_voice.h"

namespace {
std::atomic<bool> cancelled{false};
void fail(JNIEnv * env, const std::string & message) {
    jclass type=env->FindClass("java/lang/IllegalStateException");
    if(type) env->ThrowNew(type,message.c_str());
}
std::string utf8(JNIEnv * env,jbyteArray bytes) {
    const auto n=env->GetArrayLength(bytes);
    std::string out(static_cast<size_t>(n),'\0');
    env->GetByteArrayRegion(bytes,0,n,reinterpret_cast<jbyte *>(out.data()));return out;
}
void u16(std::vector<uint8_t> & out,uint16_t value){out.push_back(value&255);out.push_back(value>>8);}
void u32(std::vector<uint8_t> & out,uint32_t value){u16(out,value&65535);u16(out,value>>16);}
void tag(std::vector<uint8_t> & out,const char * text){out.insert(out.end(),text,text+4);}
}
extern "C" bool aih_tts_cancelled(){return cancelled.load(std::memory_order_relaxed);}
extern "C" JNIEXPORT void JNICALL Java_dev_aiharness_device_Qwen3TtsNative_cancel(JNIEnv *,jobject){cancelled.store(true);}
extern "C" JNIEXPORT void JNICALL Java_dev_aiharness_device_Qwen3TtsNative_reset(JNIEnv *,jobject){cancelled.store(false);}
extern "C" JNIEXPORT jbyteArray JNICALL Java_dev_aiharness_device_Qwen3TtsNative_synthesize(JNIEnv * env,jobject,jbyteArray directory,jbyteArray input,jint language,jint threads,jint speaker_id){
    try{
        const auto path=utf8(env,directory),text=utf8(env,input);
        if(text.empty() || text.size()>8192){fail(env,"Qwen3-TTS input is empty or too long");return nullptr;}
        if(cancelled.load())return nullptr;
        auto engine=std::make_unique<qwen3_tts::Qwen3TTS>();
        if(!engine->load_models(path)){fail(env,engine->get_error());return nullptr;}
        if(cancelled.load())return nullptr;
        qwen3_tts::tts_params params;
        params.language_id=language;params.n_threads=std::clamp(static_cast<int>(threads),1,8);
        params.max_audio_tokens=768;params.print_progress=false;params.print_timing=false;
        qwen3_tts::tts_result result;
        if(speaker_id>=0){
            const auto voice=aih_qwen_voice_row(path,speaker_id);
            result=engine->synthesize_with_embedding(text,voice.data(),static_cast<int32_t>(voice.size()),params);
        }else result=engine->synthesize(text,params);
        if(cancelled.load())return nullptr;
        if(!result.success || result.audio.empty()){fail(env,result.error_msg.empty()?"Qwen3-TTS produced no audio":result.error_msg);return nullptr;}
        const uint32_t size=static_cast<uint32_t>(result.audio.size()*2);
        std::vector<uint8_t> wav;wav.reserve(44+size);
        tag(wav,"RIFF");u32(wav,36+size);tag(wav,"WAVE");tag(wav,"fmt ");u32(wav,16);u16(wav,1);u16(wav,1);u32(wav,result.sample_rate);u32(wav,result.sample_rate*2);u16(wav,2);u16(wav,16);tag(wav,"data");u32(wav,size);
        for(float value:result.audio){if(!std::isfinite(value))value=0;auto sample=static_cast<int16_t>(std::clamp(value,-1.0f,1.0f)*32767);u16(wav,static_cast<uint16_t>(sample));}
        jbyteArray out=env->NewByteArray(static_cast<jsize>(wav.size()));
        if(out)env->SetByteArrayRegion(out,0,static_cast<jsize>(wav.size()),reinterpret_cast<const jbyte *>(wav.data()));
        return out;
    }catch(const std::exception & error){fail(env,error.what());return nullptr;}
    catch(...){fail(env,"Qwen3-TTS native synthesis failed");return nullptr;}
}
