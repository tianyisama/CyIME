#pragma once
#include <rime/common.h>

namespace rime { class Context; }
namespace cyime {
// Captures values only. Model inference never holds an engine or translation lock.
bool CaptureContextRanking(rime::Context* context, const std::string& schema);
bool ApplyContextRanking(rime::Context* context, const std::string& schema, const std::string& visible_first);
int ContextRankingState();
void SuppressContextRanking(rime::Context* context);
bool RefineNativeContext(rime::Context* context, const std::function<bool()>& refine);
}
