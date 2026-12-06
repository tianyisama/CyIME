#define NOMINMAX
#define ORT_API_MANUAL_INIT
#include <onnxruntime_cxx_api.h>
#include "../CpuMemory.h"
#include "../Portable.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <cwchar>
#include <cwctype>
#include <float.h>
#include <fstream>


#include <limits>
#include <memory>
#include <map>
#include <mutex>
#include <set>
#include <stdexcept>

#include <string>
#include <string_view>
#include <tuple>
#include <unordered_map>
#include <utility>
#include <vector>


namespace {

std::mutex& InitializationMutex() {
    static std::mutex value;
    return value;
}

template <typename T>
bool ReadBinary(std::ifstream& stream, T& value) {
    return static_cast<bool>(stream.read(
        reinterpret_cast<char*>(&value), static_cast<std::streamsize>(sizeof(value))));
}

class FloatingPointMaskGuard {
 fenv_t saved_{};
public:
 FloatingPointMaskGuard(){feholdexcept(&saved_);}
 ~FloatingPointMaskGuard(){fesetenv(&saved_);}
};

Ort::Env& Environment() {
    return cpu_memory::Environment();
}

// The default initializer arena is one contiguous block per session. Kernels
// pre-pack most weights, but that block cannot release the originals, so each
// model would stay resident twice. Individually allocated initializers are
// freed once packed; inference still uses the same packed weights.
void UseReleasableInitializers(Ort::SessionOptions& options) {
    cpu_memory::ConfigureSession(options);
    options.AddConfigEntry("session.use_device_allocator_for_initializers", "1");
}

void SetError(wchar_t* destination, int capacity, const std::wstring& message) {
    if (destination == nullptr || capacity <= 0) {
        return;
    }
    const size_t copy_length = std::min(message.size(), static_cast<size_t>(capacity - 1));
    if (copy_length > 0) {
        std::wmemcpy(destination, message.data(), copy_length);
    }
    destination[copy_length] = L'\0';
}

std::wstring Utf8ToWide(const char* message){return Utf16Wide(message?message:"unknown ONNX Runtime error");}

}  // namespace

#include "nc_trie_attention.inc"
#include "nc_char_lm_ort.inc"
