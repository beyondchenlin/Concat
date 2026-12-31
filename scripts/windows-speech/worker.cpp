// SPDX-License-Identifier: AGPL-3.0-or-later
// The editor chooses a trusted model directory as cwd. Use relative UTF-8
// model names so works with Windows usernames outside the ANSI code page.
#define NOMINMAX
#include <windows.h>
#include <mmsystem.h>
#include <filesystem>
#pragma comment(lib, "winmm.lib")
#include <fcntl.h>
#include <io.h>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>
#include "neutts.h"
#include "c-api.h"

#define LOAD(name) auto name = reinterpret_cast<decltype(&::name)>(GetProcAddress(lib, #name)); if (!name) return 3

static bool send(const void* bytes, uint32_t size) {
    return fwrite(&size, 4, 1, stdout) == 1 && fwrite(bytes, 1, size, stdout) == size && fflush(stdout) == 0;
}
static int speak(int id) {
    std::string base;
    if (id == 6000) base = "lin";
    else if (id == 6001) base = "wei";
    else if (id == 6002) base = "jun";
    else if (id >= 6100 && id <= 6144) base = "voice-" + std::to_string(id);
    else return 4;
    HMODULE lib = LoadLibraryW(L"neutts.dll");
    if (!lib) return 2;
    LOAD(neutts_options_default);
    LOAD(neutts_model_open);
    LOAD(neutts_voice_open);
    LOAD(neutts_synthesize);
    LOAD(neutts_audio_cut_short);
    LOAD(neutts_audio_samples);
    LOAD(neutts_audio_free);
    LOAD(neutts_voice_close);
    LOAD(neutts_model_close);
    auto opts = neutts_options_default();
    opts.data_dir = "data";
    opts.n_threads = 4;
    opts.neural_engine = NEUTTS_NEURAL_ENGINE_OFF;
    opts.telemetry = 0;
    neutts_model* model = nullptr;
    neutts_voice* voice = nullptr;
    if (neutts_model_open("neutts-backbone-q8_0.gguf","neutts-decoder-q8_0.gguf",&opts,&model)) return 5;
    std::ifstream file(base+".txt",std::ios::binary);
    std::string transcript((std::istreambuf_iterator<char>(file)), {});
    if (transcript.empty() || neutts_voice_open(model,(base+".mtv").c_str(),transcript.c_str(),"zh",&voice)) return 6;
    uint32_t n;
    while (fread(&n,4,1,stdin)==1) {
        if (!n || n>4096) return 7;
        std::string text(n,0);
        if (fread(text.data(),1,n,stdin)!=n || text.find('\0')!=std::string::npos) return 7;
        neutts_audio* audio = nullptr;
        if (neutts_synthesize(model,voice,text.c_str(),"zh",42,&audio)) return 8;
        size_t count = 0;
        const float* pcm = neutts_audio_samples(audio,&count);
        bool valid = pcm && count && count <= 31*NEUTTS_SAMPLE_RATE && !neutts_audio_cut_short(audio);
        bool ok = send(pcm,valid ? static_cast<uint32_t>(count*sizeof(float)) : 0);
        neutts_audio_free(audio);
        if (!ok || !valid) break;
    }
    neutts_voice_close(voice);
    neutts_model_close(model);
    return 0;
}
static int hear(int threads) {
    HMODULE lib = LoadLibraryW(L"sherpa-onnx-c-api.dll");
    if (!lib) return 2;
    LOAD(SherpaOnnxCreateOfflineRecognizer);
    LOAD(SherpaOnnxCreateOfflineStream);
    LOAD(SherpaOnnxAcceptWaveformOffline);
    LOAD(SherpaOnnxDecodeOfflineStream);
    LOAD(SherpaOnnxGetOfflineStreamResultAsJson);
    LOAD(SherpaOnnxDestroyOfflineStreamResultJson);
    LOAD(SherpaOnnxDestroyOfflineStream);
    LOAD(SherpaOnnxDestroyOfflineRecognizer);
    SherpaOnnxOfflineRecognizerConfig c{};
    c.feat_config.sample_rate = 16000;
    c.feat_config.feature_dim = 80;
    c.model_config.sense_voice.model = "sensevoice.int8.onnx";
    c.model_config.sense_voice.language = "auto";
    c.model_config.sense_voice.use_itn = 1;
    c.model_config.tokens = "sensevoice.tokens.txt";
    c.model_config.provider = "cpu";
    c.model_config.num_threads = std::clamp(threads,1,4);
    c.model_config.model_type = "sense_voice";
    c.decoding_method = "greedy_search";
    auto engine = SherpaOnnxCreateOfflineRecognizer(&c);
    if (!engine) return 5;
    uint32_t n;
    while (fread(&n,4,1,stdin)==1) {
        if (!n || n%4 || n>24*16000*4) return 7;
        std::vector<float> pcm(n/4);
        if (fread(pcm.data(),1,n,stdin)!=n) return 7;
        auto stream = SherpaOnnxCreateOfflineStream(engine);
        if (!stream) return 8;
        SherpaOnnxAcceptWaveformOffline(stream,16000,pcm.data(),static_cast<int>(pcm.size()));
        SherpaOnnxDecodeOfflineStream(engine,stream);
        auto json = SherpaOnnxGetOfflineStreamResultAsJson(stream);
        if (!json) return 9;
        bool ok = send(json,static_cast<uint32_t>(strlen(json)));
        SherpaOnnxDestroyOfflineStreamResultJson(json);
        SherpaOnnxDestroyOfflineStream(stream);
        if (!ok) break;
    }
    SherpaOnnxDestroyOfflineRecognizer(engine);
    return 0;
}
int main(int argc, char** argv) {
    if (argc!=3 || !SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_APPLICATION_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32)) return 1;
    _setmode(_fileno(stdin),_O_BINARY);
    _setmode(_fileno(stdout),_O_BINARY);
    if (!strcmp(argv[1],"preview")) {
        wchar_t path[32768];
        DWORD size = GetModuleFileNameW(nullptr,path,32768);
        if (!size || size >= 32768) return 1;
        auto wav = std::filesystem::path(path).parent_path() / L"preview" /
            (std::to_wstring(atoi(argv[2])) + L".wav");
        return PlaySoundW(wav.c_str(),nullptr,SND_FILENAME|SND_SYNC|SND_NODEFAULT) ? 0 : 2;
    }
    if (!strcmp(argv[1],"neu")) return speak(atoi(argv[2]));
    if (!strcmp(argv[1],"sense")) return hear(atoi(argv[2]));
    return 1;
}
