#pragma once
#include <algorithm>
#include <cfenv>
#include <chrono>
#include <codecvt>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <locale>
#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>
using DWORD=uint32_t;
inline std::wstring Utf16Wide(const std::string& text){return std::wstring_convert<std::codecvt_utf8_utf16<wchar_t>>().from_bytes(text);}
inline std::string Utf8Wide(const std::wstring& text){return std::wstring_convert<std::codecvt_utf8_utf16<wchar_t>>().to_bytes(text);}
inline DWORD GetEnvironmentVariableA(const char* name,char* target,DWORD capacity){
 const auto* value=std::getenv(name);if(!value)return 0;auto size=std::strlen(value);
 if(size>=capacity)return static_cast<DWORD>(size+1);std::memcpy(target,value,size+1);return static_cast<DWORD>(size);
}
