#pragma once
#include <onnxruntime_cxx_api.h>
#include <android/api-level.h>
#include <malloc.h>

namespace cpu_memory {
inline Ort::Env& Environment(){
 // JNI workers can outlive C++ static destructors during VM shutdown. Sessions
 // and their allocator are released explicitly; the small environment lives
 // for the process so shutdown never frees it underneath a worker.
 static auto* env=new Ort::Env(ORT_LOGGING_LEVEL_WARNING,"local_prediction");
 return *env;
}
inline void Initialize(bool standard){
 auto& env=Environment();env.DisableTelemetryEvents();
 auto info=Ort::MemoryInfo::CreateCpu(OrtArenaAllocator,OrtMemTypeDefault);
 // The combined models reuse larger blocks; the light-only process benefits
 // from exact-size growth. Both return unused blocks after scoring.
 Ort::ArenaCfg config(0,standard?-1:1,-1,-1);
 env.CreateAndRegisterAllocator(info,config);
}
inline void ConfigureSession(Ort::SessionOptions& options){options.AddConfigEntry("session.use_env_allocators","1");}
inline void ConfigureRun(Ort::RunOptions& options){if(!std::getenv("CARET_RETAIN_ARENA"))options.AddConfigEntry("memory.enable_memory_arena_shrinkage","cpu:0");}
inline void Purge(){
 // Scudo retains freed model blocks for reuse. Purge after unloading, never
 // on the per-key scoring path, so idle memory returns to the system.
 const int api=android_get_device_api_level();
 if(api>=34)mallopt(M_PURGE_ALL,0);else if(api>=28)mallopt(M_PURGE,0);
}
inline void Release(){
 auto info=Ort::MemoryInfo::CreateCpu(OrtArenaAllocator,OrtMemTypeDefault);
 Ort::ThrowOnError(Ort::GetApi().UnregisterAllocator(Environment(),info));
 Purge();
}
}
