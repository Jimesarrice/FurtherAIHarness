#pragma once
#include <ggml.h>
#include <gguf.h>
#include <fstream>
#include <memory>
#include <vector>
#include <string>
#include <stdexcept>
#include <cstring>

// CustomVoice uses a codec-embedding row in the same speaker position as Base's x-vector.
// Read only the chosen row; the normal engine remains responsible for loading model tensors.
inline std::vector<float> aih_qwen_voice_row(const std::string & directory, int speaker_id) {
    const std::string path=directory+"/qwen3-tts-0.6b-q8_0.gguf";
    ggml_context * raw_tensors=nullptr;
    std::unique_ptr<gguf_context,decltype(&gguf_free)> header(gguf_init_from_file(path.c_str(),{true,&raw_tensors}),gguf_free);
    std::unique_ptr<ggml_context,decltype(&ggml_free)> tensors(raw_tensors,ggml_free);
    if(!header || !tensors)throw std::runtime_error("Cannot read CustomVoice GGUF metadata");
    const char * name="talker.codec_embd.weight";
    const auto index=gguf_find_tensor(header.get(),name);
    auto tensor=ggml_get_tensor(tensors.get(),name);
    if(index<0 || !tensor || tensor->ne[0]!=1024 || speaker_id<0 || speaker_id>=tensor->ne[1])throw std::runtime_error("CustomVoice speaker embedding is unavailable");
    const size_t width=static_cast<size_t>(tensor->ne[0]);
    const auto type=gguf_get_tensor_type(header.get(),index);
    if(type!=GGML_TYPE_F32 && type!=GGML_TYPE_F16 && type!=GGML_TYPE_Q8_0)throw std::runtime_error("Unsupported CustomVoice embedding type");
    const size_t row_bytes=ggml_row_size(type,static_cast<int64_t>(width));
    std::vector<uint8_t> bytes(row_bytes);
    std::ifstream input(path,std::ios::binary);
    input.seekg(static_cast<std::streamoff>(gguf_get_data_offset(header.get())+gguf_get_tensor_offset(header.get(),index)+row_bytes*static_cast<size_t>(speaker_id)));
    if(!input.read(reinterpret_cast<char *>(bytes.data()),static_cast<std::streamsize>(row_bytes)))throw std::runtime_error("Cannot read CustomVoice speaker row");
    std::vector<float> output(width);
    if(type==GGML_TYPE_F32)std::memcpy(output.data(),bytes.data(),row_bytes);
    else if(type==GGML_TYPE_F16){
        for(size_t i=0;i<width;i++){ggml_fp16_t value;std::memcpy(&value,bytes.data()+i*2,2);output[i]=ggml_fp16_to_fp32(value);}
    }else{
        for(size_t block=0;block<width/32;block++){
            ggml_fp16_t scale;std::memcpy(&scale,bytes.data()+block*34,2);
            const float d=ggml_fp16_to_fp32(scale);
            for(size_t j=0;j<32;j++)output[block*32+j]=d*static_cast<int8_t>(bytes[block*34+2+j]);
        }
    }
    return output;
}
