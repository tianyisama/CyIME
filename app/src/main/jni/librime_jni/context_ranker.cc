#include "context_ranker.h"
#include "candidate_pins.h"
#include <exact_letter_mask.h>
#include "pinyin_syllable_selection.h"
#include "jni_text.h"
#include <jni.h>
#include <rime/candidate.h>
#include <rime/composition.h>
#include <rime/context.h>
#include <rime/language.h>
#include <rime/menu.h>
#include <rime/translation.h>
#include <rime/gear/translator_commons.h>
#include "json.hpp"
#include <algorithm>
#include <atomic>
#include <cmath>
#include <mutex>
#include <utf8.h>

extern "C" void* caret_model_create(const char*, const char*);
extern "C" const char* caret_model_request(void*, const char*);
extern "C" void caret_model_destroy(void*);

namespace {
using namespace rime;
using json = nlohmann::json;

struct Request {
  uint64_t id = 0, epoch = 0;
  std::string scene, prefix, signature;
  std::vector<std::string> words;
  std::vector<size_t> slots;
  std::vector<double> learned_bonus;
  size_t learned_slot = std::string::npos;
  size_t frequent_slot = std::string::npos;
  size_t head_size = 0;
  bool movable_second = false;
};
struct Pending {
  Request request;
  std::weak_ptr<Menu> shown, source;
  std::vector<double> scores;
  bool scored = false, handled = false;
};
std::mutex state_mutex;
std::atomic<bool> enabled{false}, smart_mode{false};
uint64_t epoch = 1, next_id = 1;
Pending pending;
std::weak_ptr<Menu> manually_highlighted;
void* scorer = nullptr;  // Owned exclusively by the Kotlin inference dispatcher.

// These weak references are touched only under the Rime lock, never by the inference worker.
// Keeping the original native menu lets pause correction evaluate its own candidates before ranking.
std::weak_ptr<Menu> presentation_menu, presentation_source;
an<Menu> NativeSource(const an<Menu>& shown) {
  if (presentation_menu.lock() == shown)
    if (auto source = presentation_source.lock()) return source;
  return shown;
}

std::string SentenceTail(const std::string& prefix) {
  std::string tail;
  for (size_t i = 0; i < prefix.size();) {
    const auto c = static_cast<unsigned char>(prefix[i]);
    const size_t n = c < 0x80 ? 1 : (c & 0xe0) == 0xc0 ? 2 : (c & 0xf0) == 0xe0 ? 3 : 4;
    if (i + n > prefix.size()) return {};
    const auto part = prefix.substr(i, n);
    if (part == "\n" || part == "\r" || part == "," || part == "." || part == "!" || part == "?" ||
        part == ";" || part == ":" || part == "，" || part == "。" || part == "！" || part == "？" ||
        part == "；" || part == "：" || part == "、") tail.clear();
    else tail += part;
    i += n;
  }
  return tail;
}

bool Scene(Context* ctx, const std::string& schema, std::string* identity, std::string* prefix) {
  if (!ctx) return false;
  const auto& comp = ctx->composition();
  const auto& input = ctx->input();
  const auto left = ctx->get_property("cyime_left_context");
  if (left.empty() || left.front() != '\x1e' || ctx->get_option("ascii_mode") ||
      ctx->get_option("_cyime_incognito") || !ctx->get_property("cyime_aux").empty() ||
      !ctx->get_property("cyime_aux_auto").empty() ||
      !ctx->get_property(cyime::exact_letter::kProperty).empty() ||
      comp.empty() || !comp.back().menu || !comp.back().HasTag("abc") || comp.back().end != input.size() ||
      ctx->caret_pos() != input.size() || comp.back().status >= Segment::kSelected ||
      comp.back().selected_index != 0 || comp.back().HasTag("paging") || input.empty() || input.size() > 80 ||
      input.find_first_not_of("abcdefghijklmnopqrstuvwxyz' 23456789QETUOADGJZCB") != std::string::npos)
    return false;
  // With the optional learning filter installed, a same-spelling retry
  // already has a new native leader. Do not re-promote the rejected word
  // on an asynchronous result or after the pause correction rebuilt it.
  const auto retry = ctx->get_property("cyime_retype");
  if (!comp.back().start && !retry.empty() && retry.compare(0, input.size() + 1, input + "\n") == 0)
    return false;
  // Never use a highlighted candidate, the inline preedit or the unselected suffix as history.
  if (comp.GetConfirmedPosition() != comp.back().start) return false;
  const auto confirmed = cyime::pinyin_selection::ConfirmedText(*ctx);
  if (comp.back().start && confirmed.empty()) return false;
  *prefix = SentenceTail(left.substr(1) + confirmed);
  *identity = json::array({schema, input, left, *prefix, comp.back().start, comp.back().end}).dump();
  return true;
}

CandidateList Head(const an<Menu>& menu, size_t count) {
  CandidateList head;
  menu->Prepare(count);
  for (size_t i = 0; i < count && i < menu->candidate_count(); ++i) {
    if (auto candidate = menu->GetCandidateAt(i)) head.push_back(candidate);
    else break;
  }
  return head;
}

an<Phrase> ChinesePhrase(const an<Candidate>& candidate) {
  if (!candidate || candidate->text().empty()) return nullptr;
  for (auto layer = candidate; layer;) {
    if (layer->type() == "cyime_omission" || layer->type() == "cyime_spelling_edit") return nullptr;
    const auto shadow = As<ShadowCandidate>(layer);
    layer = shadow ? shadow->item() : nullptr;
  }
  const auto& text = candidate->text();
  try {
    auto position = text.begin();
    while (position != text.end()) {
      const auto cp = utf8::next(position, text.end());
      if (!(cp == 0x3007 || (cp >= 0x3400 && cp <= 0x9fff) ||
            (cp >= 0xf900 && cp <= 0xfaff) || (cp >= 0x20000 && cp <= 0x323af))) return nullptr;
    }
  } catch (...) { return nullptr; }
  return As<Phrase>(Candidate::GetGenuineCandidate(candidate));
}

std::string Signature(const CandidateList& head) {
  json rows = json::array();
  for (const auto& candidate : head) {
    const auto genuine = Candidate::GetGenuineCandidate(candidate);
    const auto phrase = As<Phrase>(genuine);
    rows.push_back(json::array({candidate->text(), genuine->type(), candidate->start(), candidate->end(),
        phrase ? phrase->code().ToString() : "", phrase ? phrase->correction_marks() : ""}));
  }
  return rows.dump();
}

// Reuse the final, filtered candidate objects and their lazy tail. Rebuilding a composition here
// would discard pause corrections and queue another round of ranking of a different native menu.
class RankedMenuTranslation : public Translation {
 public:
  RankedMenuTranslation(an<Menu> source, CandidateList head)
      : source_(std::move(source)), head_(std::move(head)) { set_exhausted(head_.empty()); }
  bool Next() override {
    ++position_;
    if (position_ >= head_.size() && !source_->GetCandidateAt(position_)) set_exhausted(true);
    return !exhausted();
  }
  an<Candidate> Peek() override {
    return position_ < head_.size() ? head_[position_] : source_->GetCandidateAt(position_);
  }
 private:
  an<Menu> source_;
  CandidateList head_;
  size_t position_ = 0;
};

class ContextMenu final : public Menu {
 public:
  explicit ContextMenu(an<Menu> source) : source_(std::move(source)) {}
 private:
  // Menu removes exhausted translations. Keep the native menu alive even when its whole tail
  // is materialized, so a later pause correction can still use the original native ordering.
  an<Menu> source_;
};
}

namespace cyime {
int ContextRankingState() {
  std::lock_guard<std::mutex> lock(state_mutex);
  if (!enabled.load() || !pending.request.id || pending.handled) return 0;
  return pending.scored ? 2 : 1;
}

bool CaptureContextRanking(rime::Context* ctx, const std::string& schema) {
  if (!enabled.load(std::memory_order_relaxed)) return false;
  Request request;
  if (!Scene(ctx, schema, &request.scene, &request.prefix)) {
    std::lock_guard<std::mutex> lock(state_mutex);
    pending = {};
    return false;
  }
  const auto shown = ctx->composition().back().menu;
  const auto source = NativeSource(shown);
  {
    std::lock_guard<std::mutex> lock(state_mutex);
    if (!enabled.load() || manually_highlighted.lock() == shown ||
        (pending.shown.lock() == shown && pending.request.scene == request.scene)) return false;
  }
  // Let the native sentence scorer own full words and corrections.
  if (smart_mode.load()) {
    const auto first = ChinesePhrase(source->GetCandidateAt(0));
    const auto& segment = ctx->composition().back();
    bool native = !first || request.prefix.empty() || first->start() != segment.start ||
        first->end() != segment.end || first->fuzzy_spelling() ||
        first->correction_marks().find('=') != std::string::npos ||
        ctx->input().find_first_not_of("abcdefghijklmnopqrstuvwxyz' ") != std::string::npos;
    // Third-party schemas can implement initials via derive/ instead of
    // abbrev/. In that case the syllabifier marks even one-key initials as
    // full. Compare only the current segment, never the confirmed prefix.
    const bool initials = first && first->code().size() == segment.end - segment.start &&
        ctx->input().find_first_of("aeiou", segment.start) == std::string::npos;
    if (!native && !initials && first->code().size() > 1) {
      if (const auto sentence = As<Sentence>(first)) {
        size_t complete = 0;
        for (const auto& part : sentence->components()) complete += part.quality_len;
        native = complete >= first->end() - first->start();
      } else {
        native = first->is_exact_match() && first->spelt_in_full();
      }
    }
    if (native) {
      std::lock_guard<std::mutex> lock(state_mutex);
      pending = {};
      return false;
    }
  }
  auto head = Head(source, 24);
  an<Phrase> first;
  for (const auto& candidate : head) {
    if ((first = ChinesePhrase(candidate))) break;
  }
  // Short single-syllable input needs more homophones; long sentences keep a bounded, small pool.
  const auto& segment = ctx->composition().back();
  const bool single_syllable = first && first->code().size() == 1 &&
      first->start() == segment.start && first->end() == segment.end;
  // A sentence-start distribution is not a replacement for native single-character frequency.
  // With no surrounding text, keep the native defaults and learning order for short codes.
  const bool use_model = !single_syllable || !request.prefix.empty();
  if (single_syllable && use_model) head = Head(source, 64);
  request.head_size = head.size();
  request.signature = Signature(head);
  const auto correction = first ? first->correction_marks() : "";
  // A fully spelled word from the active dictionary (including imported
  // packs) must not lose to a sentence built by splitting the same keys.
  const bool dictionary_hit = first && !As<Sentence>(first) && first->code().size() > 1 &&
      first->start() == segment.start && first->end() == segment.end && first->is_exact_match() &&
      !first->fuzzy_spelling() && correction.find('=') == std::string::npos && first->spelt_in_full();
  const auto code = pins::ActiveCode(ctx);
  // Only an explicit majority for these exact initials can reserve a slot.
  // Ordinary full-pinyin frequency must still allow contextual alternatives.
  const auto preferred = segment.start == 0 ? ctx->get_property("_cyime_initial_choice") : std::string();
  // Optional explicit continuation signal from the native menu. Absent on stock schemas.
  const auto choices = segment.start == 0 ? ctx->get_property("cyime_context_choices") :
      ctx->get_property("cyime_segment_text") == pinyin_selection::ConfirmedText(*ctx)
          ? ctx->get_property("cyime_segment_choices") : std::string();
  // The learning filter optionally supplies exact full-pinyin readings.
  // Match its strongest character only. Leave ordinary initials unmodified.
  std::string frequent;
  if (!segment.start && single_syllable && ctx->input().size() >= 2 && ctx->input().size() <= 6) {
    const auto list = ctx->get_property("cyime_frequent_singles");
    const auto key = "\n" + ctx->input() + "\t";
    const auto at = list.find(key);
    if (at != std::string::npos) {
      const auto begin = at + key.size();
      frequent = list.substr(begin, list.find('\n', begin) - begin);
    }
  }
  // The upstream filter deliberately leaves forgotten sentences on a later page.
  const auto blocked = first && first->code().size() > 1 ? pins::BlockedSentences(code) : std::set<std::string>();
  // An unscored Chinese row (for instance a different syllable split) may
  // sit between the two choices. Never displace a pin, English or a preference.
  if (head.size() > 1 && first) {
    const auto second = ChinesePhrase(head[1]);
    const auto& word = head[1]->text();
    request.movable_second = second && Language::intelligible(second, first) &&
        second->start() == segment.start && second->entry().commit_count == 0 &&
        !pins::IsPinned(code, word) && !blocked.count(word) &&
        (preferred.empty() || preferred != ctx->input() + "\n" + word) &&
        (choices.empty() || choices.find("\n" + word + "\n") == std::string::npos);
  }
  for (size_t i = 0; use_model && first && i < head.size(); ++i) {
    const auto phrase = ChinesePhrase(head[i]);
    // A table's single English lookup code is not a Chinese syllable. Character-normalized
    // scores are also incomparable across languages; keep English/mixed words in their native slots.
    if (!phrase || !Language::intelligible(phrase, first) || pins::IsPinned(code, head[i]->text()) ||
        (dictionary_hit && (As<Sentence>(phrase) || !phrase->spelt_in_full() ||
            !phrase->is_exact_match() || (request.prefix.empty() && phrase == first))) ||
        (!blocked.empty() && As<Sentence>(phrase) && blocked.count(head[i]->text())) ||
        phrase->start() != first->start() || phrase->end() != first->end() ||
        phrase->code().size() != first->code().size() ||
        phrase->fuzzy_spelling() != first->fuzzy_spelling() || phrase->correction_marks() != correction) continue;
    // Without surrounding text the native first learned reading already reflects actual
    // choices and recency. Keep that slot; an available context can still change the reading.
    if (request.prefix.empty() && phrase == first && phrase->entry().commit_count > 0) continue;
    if (!preferred.empty() &&
        preferred == ctx->input() + "\n" + head[i]->text()) continue;
    // The native filter already found the matching reading. Keep it in its displayed slot
    // across async scoring, including when a manual pin occupies the first position.
    if (request.slots.empty() && !choices.empty() && !phrase->fuzzy_spelling() &&
        correction.find('=') == std::string::npos &&
        choices.find("\n" + head[i]->text() + "\n") != std::string::npos) continue;
    if (!request.prefix.empty() && i < 3 && request.learned_slot == std::string::npos &&
        phrase->entry().commit_count >= 2 && !phrase->fuzzy_spelling() &&
        correction.find('=') == std::string::npos && phrase->is_exact_match())
      request.learned_slot = request.slots.size();
    if (i < 3 && !frequent.empty() && head[i]->text() == frequent &&
        phrase->spelt_in_full() && phrase->is_exact_match())
      request.frequent_slot = request.slots.size();
    request.slots.push_back(i);
    request.words.push_back(head[i]->text());
    const double commits = std::max(0, phrase->entry().commit_count);
    const double learned = commits > 0 ? std::min(request.prefix.empty() ? 3.0 : 0.6,
        std::log1p(commits) * (request.prefix.empty() ? 0.8 : 0.2)) :
        phrase->type() == "user_phrase" ? 0.35 : 0.0;
    request.learned_bonus.push_back(learned);
  }
  std::lock_guard<std::mutex> lock(state_mutex);
  if (!enabled.load()) return false;
  request.id = next_id++;
  request.epoch = epoch;
  pending = {std::move(request), shown, source, {}, false, false};
  if (pending.request.words.size() < 2) pending.handled = true;
  return !pending.handled;
}

bool ApplyContextRanking(rime::Context* ctx, const std::string& schema, const std::string& visible_first) {
  std::string scene, prefix;
  if (!Scene(ctx, schema, &scene, &prefix)) return false;
  const auto shown = ctx->composition().back().menu;
  const auto source = NativeSource(shown);
  Request request;
  std::vector<double> scores;
  {
    std::lock_guard<std::mutex> lock(state_mutex);
    if (!enabled.load() || !pending.scored || pending.handled || pending.request.scene != scene ||
        pending.shown.lock() != shown || pending.source.lock() != source || manually_highlighted.lock() == shown)
      return false;
    request = pending.request;
    scores = pending.scores;
  }
  auto head = Head(source, request.head_size);
  if (Signature(head) != request.signature) return false;
  std::vector<size_t> supported;
  for (size_t i = 0; i < scores.size(); ++i)
    if (std::isfinite(scores[i]) && scores[i] > -1e20) supported.push_back(i);
  auto order = supported;
  std::stable_sort(order.begin(), order.end(), [&](size_t a, size_t b) {
    return scores[a] + request.learned_bonus[a] > scores[b] + request.learned_bonus[b];
  });
  // A familiar word may lose first place to a better contextual reading, but should not
  // disappear several pages down. Only reserve one of the model's own movable slots.
  if (request.learned_slot != std::string::npos) {
    const auto found = std::find(order.begin(), order.end(), request.learned_slot);
    const size_t keep = std::max<size_t>(1, request.learned_slot);
    if (found != order.end() && static_cast<size_t>(found - order.begin()) > keep)
      std::rotate(order.begin() + keep, found, found + 1);
  }
  const auto predicted = order.empty() ? std::string::npos : order.front();
  // Once the first word has been visible for a while, a late prediction
  // can still become the runner-up. Only move existing native candidates.
  if (!visible_first.empty() && !order.empty() && request.slots[supported.front()] == 0) {
    auto shown_first = std::find_if(order.begin(), order.end(), [&](size_t i) {
      return head[request.slots[i]]->text() == visible_first;
    });
    if (shown_first == order.end()) shown_first = std::find(order.begin(), order.end(), supported.front());
    std::rotate(order.begin(), shown_first, shown_first + 1);
  }
  // Limit displacement by actual menu position. The second movable Chinese
  // candidate can be several places down when English or pinned rows intervene.
  bool fill_second = false;
  if (order.size() > 1 && request.slots[supported.front()] == 0) {
    const auto runner = order.front() == predicted ? supported.front() : predicted;
    if (runner != order.front()) {
      const auto other = std::find(order.begin(), order.end(), runner);
      if (request.slots[supported[1]] == 1 || request.movable_second) {
        std::rotate(order.begin() + 1, other, other + 1);
        fill_second = request.slots[supported[1]] != 1;
      } else if (visible_first.empty()) {
        std::rotate(order.begin(), other, other + 1);
      }
    }
  }
  // Apply this limit last: retaining the native or visible first candidate
  // may itself have displaced a familiar reading. Never swap a protected row.
  if (request.frequent_slot != std::string::npos) {
    const auto found = std::find(order.begin(), order.end(), request.frequent_slot);
    if (found != order.end()) {
      const auto position = static_cast<size_t>(found - order.begin());
      size_t keep = 0;
      while (keep + 1 < supported.size() && request.slots[supported[keep + 1]] < 3) ++keep;
      if (position > keep && !(fill_second && position == 1))
        std::rotate(order.begin() + keep, found, found + 1);
    }
  }
  const auto original = head;
  for (size_t i = 0; i < supported.size(); ++i) head[request.slots[supported[i]]] = original[request.slots[order[i]]];
  if (fill_second) std::swap(head[1], head[request.slots[supported[1]]]);
  const bool changed = head != original;
  an<Menu> ranked;
  if (changed) {
    ranked = New<ContextMenu>(source);
    ranked->AddTranslation(New<RankedMenuTranslation>(source, std::move(head)));
    ranked->Prepare(request.head_size);
  }
  std::lock_guard<std::mutex> lock(state_mutex);
  if (!enabled.load() || epoch != request.epoch || pending.request.id != request.id) return false;
  pending.handled = true;
  if (!changed) return false;
  ctx->composition().back().menu = ranked;
  pending.shown = ranked;
  presentation_menu = ranked;
  presentation_source = source;
  return true;
}

void SuppressContextRanking(rime::Context* ctx) {
  std::lock_guard<std::mutex> lock(state_mutex);
  ++epoch;
  pending = {};
  manually_highlighted = ctx && !ctx->composition().empty() ? ctx->composition().back().menu : nullptr;
}

bool RefineNativeContext(rime::Context* ctx, const std::function<bool()>& refine) {
  if (!ctx || ctx->composition().empty()) return refine();
  const auto previous = ctx->composition().back();
  const auto source = NativeSource(previous.menu);
  if (!source || source == previous.menu) return refine();
  const auto native_first = source->GetCandidateAt(0);
  const auto visible = previous.menu->GetCandidateAt(0);
  ctx->composition().back().menu = source;
  const bool changed = refine();
  if (!changed && !ctx->composition().empty()) ctx->composition().back() = previous;
  if (!changed || !enabled.load() || !native_first || !visible || ctx->composition().empty())
    return changed;

  // A pause may have rebuilt the menu to add a better completion. Keep the
  // word that was actually shown within reach, but only by relocating the
  // same reading in the new menu. Never carry old candidate objects across.
  auto& segment = ctx->composition().back();
  if (!segment.menu || segment.start != previous.start || segment.end != previous.end ||
      segment.selected_index != 0 || segment.status >= Segment::kSelected) return changed;
  const bool same_leader = native_first->text() == visible->text();
  const auto prior = same_leader ? previous.menu->GetCandidateAt(1) : visible;
  const auto phrase = ChinesePhrase(prior);
  if (!phrase || (same_leader && prior == source->GetCandidateAt(1))) return changed;
  const auto fresh = segment.menu;
  auto head = Head(fresh, 24);
  if (head.size() < 2 || head.front()->text() == prior->text()) return changed;
  const size_t at = !same_leader && head.front()->text() == native_first->text() ? 0 : 1;
  const auto replaced = ChinesePhrase(head[at]);
  const auto code = pins::ActiveCode(ctx);
  const auto& word = head[at]->text();
  if (!replaced || replaced->entry().commit_count > 0 || !Language::intelligible(replaced, phrase) ||
      pins::IsPinned(code, word) || pins::IsPinned(code, prior->text()) ||
      pins::BlockedSentences(code).count(prior->text()) ||
      ctx->get_property("_cyime_initial_choice") == ctx->input() + "\n" + word ||
      ctx->get_property("cyime_context_choices").find("\n" + word + "\n") != std::string::npos ||
      ctx->get_property("cyime_segment_choices").find("\n" + word + "\n") != std::string::npos)
    return changed;
  const auto found = std::find_if(head.begin() + at, head.end(), [&](const auto& item) {
    const auto match = ChinesePhrase(item);
    return match && item->text() == prior->text() && item->start() == prior->start() &&
        item->end() == prior->end() && match->code() == phrase->code() &&
        match->correction_marks() == phrase->correction_marks();
  });
  if (found == head.end()) return changed;
  if (found != head.begin() + at) {
    std::iter_swap(head.begin() + at, found);
    auto ranked = New<ContextMenu>(fresh);
    ranked->AddTranslation(New<RankedMenuTranslation>(fresh, std::move(head)));
    segment.menu = ranked;
    presentation_menu = ranked;
    presentation_source = fresh;
  }
  std::lock_guard<std::mutex> lock(state_mutex);
  if (pending.shown.lock() == previous.menu && pending.handled) {
    pending.shown = segment.menu;
    pending.source = fresh;
  }
  return changed;
}
}

extern "C" JNIEXPORT void JNICALL
Java_com_kingzcheung_xime_model_ContextPrediction_nativeInvalidate(JNIEnv*, jobject) {
  std::lock_guard<std::mutex> lock(state_mutex);
  ++epoch;
  pending = {};
  manually_highlighted.reset();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_kingzcheung_xime_model_ContextPrediction_nativeConfigure(JNIEnv* env, jobject, jstring light, jstring standard, jboolean smart) {
  enabled.store(false);
  Java_com_kingzcheung_xime_model_ContextPrediction_nativeInvalidate(env, nullptr);
  try {
    // Unregistering the old allocator can throw after the model has already been freed.
    auto* previous = scorer;
    scorer = nullptr;
    if (previous) caret_model_destroy(previous);
    const auto small = light ? CandidateUtf8(env, light) : std::string();
    if (small.empty()) return JNI_TRUE;
    const auto full = standard ? CandidateUtf8(env, standard) : std::string();
    scorer = caret_model_create(small.c_str(), full.c_str());
    smart_mode.store(smart == JNI_TRUE);
    enabled.store(scorer != nullptr);
    return scorer ? JNI_TRUE : JNI_FALSE;
  } catch (...) { return JNI_FALSE; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_kingzcheung_xime_model_ContextPrediction_nativeRunPending(JNIEnv*, jobject) {
  Request job;
  {
    std::lock_guard<std::mutex> lock(state_mutex);
    if (!enabled.load() || !pending.request.id || pending.handled || pending.scored) return JNI_FALSE;
    job = pending.request;  // Value data only; no Rime objects cross into model inference.
  }
  try {
    if (!scorer) return JNI_FALSE;
    const auto body = json({{"prefix", job.prefix}, {"candidates", job.words}}).dump();
    const auto reply = json::parse(caret_model_request(scorer, body.c_str()));
    if (!reply.contains("scores") || reply.at("scores").size() != job.words.size()) throw std::runtime_error("scores");
    std::vector<double> scores;
    for (size_t i = 0; i < job.words.size(); ++i) {
      const auto& item = reply.at("scores").at(i);
      if (item.at("text").get<std::string>() != job.words[i]) throw std::runtime_error("candidate identity");
      scores.push_back(item.at("score").get<double>());
    }
    std::lock_guard<std::mutex> lock(state_mutex);
    if (epoch != job.epoch || !enabled.load() || pending.request.id != job.id) return JNI_FALSE;
    pending.scores = std::move(scores);
    pending.scored = true;
    return JNI_TRUE;
  } catch (...) {
    std::lock_guard<std::mutex> lock(state_mutex);
    if (pending.request.id == job.id && epoch == job.epoch) pending.handled = true;
    return JNI_FALSE;
  }
}
