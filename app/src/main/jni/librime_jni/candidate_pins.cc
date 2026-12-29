#include "candidate_pins.h"
#include "emoji_limit.h"
#include "leading_aux.h"
#include "sentence_block.h"
#include <pinyin_syllable_selection.h>
#include <algorithm>
#include <ctime>
#include <deque>
#include <filesystem>
#include <fstream>
#include <map>
#include <mutex>
#include <set>
#include <sstream>
#include <utility>
#include <rime/candidate.h>
#include <rime/component.h>
#include <rime/composition.h>
#include <rime/context.h>
#include <rime/engine.h>
#include <rime/filter.h>
#include <rime/gear/translator_commons.h>
#include <rime/language.h>
#include <rime/menu.h>
#include <rime/registry.h>
#include <rime/segmentation.h>
#include <rime/translation.h>

namespace cyime::pins {
namespace {
using namespace rime;

constexpr char kHeader[] = "# CyIME pinned candidates 1: code<TAB>text<TAB>pinned at (Unix seconds)[<TAB>place[<TAB>schema]]";
// How far down the list a pinned word is looked for. The menu of a code rarely goes this deep.
constexpr size_t kScan = 200;
constexpr size_t kMaxPins = 5000, kMaxCode = 64, kMaxText = 256, kMaxSchema = 64;

struct Pin { std::string text; long long time = 0; int place = 0; std::string schema; };

std::mutex mutex;
std::map<std::string, std::vector<Pin>> pins;  // code -> pins, first pinned first
std::vector<std::string> unreadable;           // lines kept as they are, never dropped by a save
std::filesystem::path file;
bool writable = false;
size_t count = 0;

bool Valid(const std::string& code, const std::string& text) {
  return !code.empty() && code.size() <= kMaxCode && !text.empty() && text.size() <= kMaxText &&
         code.find_first_of("\t\r\n") == std::string::npos && text.find_first_of("\t\r\n") == std::string::npos;
}

void Load() {
  pins.clear();
  unreadable.clear();
  count = 0;
  std::error_code error;
  const bool exists = std::filesystem::exists(file, error);
  std::ifstream in(file, std::ios::binary);
  // A file that exists but cannot be read is never overwritten.
  writable = !exists || static_cast<bool>(in);
  if (!in) return;
  std::string line;
  while (std::getline(in, line)) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    if (line.empty() || line == kHeader) continue;
    if (line.front() == '#') { unreadable.push_back(line); continue; }
    const auto first = line.find('\t');
    const auto second = first == std::string::npos ? first : line.find('\t', first + 1);
    const auto code = line.substr(0, first);
    const auto text = first == std::string::npos ? std::string() :
        line.substr(first + 1, second == std::string::npos ? std::string::npos : second - first - 1);
    long long time = 0;
    int place = 0;
    std::string schema;
    if (second != std::string::npos) {
      const auto third = line.find('\t', second + 1);
      const auto fourth = third == std::string::npos ? third : line.find('\t', third + 1);
      try {
        time = std::stoll(line.substr(second + 1, third == std::string::npos ? std::string::npos : third - second - 1));
        if (third != std::string::npos)
          place = std::stoi(line.substr(third + 1, fourth == std::string::npos ? std::string::npos : fourth - third - 1));
      } catch (...) { time = -1; }
      if (fourth != std::string::npos) schema = line.substr(fourth + 1);
    }
    auto& list = pins[NormalizeCode(code)];
    if (!Valid(code, text) || time < 0 || place < 0 || place > kMaxPlace || count >= kMaxPins ||
        schema.size() > kMaxSchema || schema.find('\t') != std::string::npos ||
        std::any_of(list.begin(), list.end(), [&](const Pin& pin) { return pin.text == text; })) {
      if (list.empty()) pins.erase(NormalizeCode(code));
      unreadable.push_back(line);
      continue;
    }
    list.push_back({text, time, place, schema});
    ++count;
  }
  for (auto& [code, list] : pins)
    std::stable_sort(list.begin(), list.end(), [](const Pin& a, const Pin& b) { return a.time < b.time; });
}

bool Save() {
  if (!writable || file.empty()) return false;
  auto pending = file;
  pending += ".tmp";
  {
    std::ofstream out(pending, std::ios::binary | std::ios::trunc);
    if (!out) return false;
    out << kHeader << '\n';
    for (const auto& line : unreadable) out << line << '\n';
    for (const auto& [code, list] : pins)
      for (const auto& pin : list) {
        out << code << '\t' << pin.text << '\t' << pin.time;
        // Front pins without a schema keep the old three columns; a schema needs the place column before it.
        if (pin.place > 0 || !pin.schema.empty()) out << '\t' << pin.place;
        if (!pin.schema.empty()) out << '\t' << pin.schema;
        out << '\n';
      }
    out.flush();
    if (!out) return false;
  }
  std::error_code error;
  std::filesystem::rename(pending, file, error);  // replaces the old file on Windows too
  return !error;
}

// The menu of a code with pins: the first candidates are read (until every pin is found and every fixed
// place is filled, at most kScan) and put in order by detail::Arrange; the rest follow as they come, without
// another copy of a pinned word. Words not offered for this input are not added.
class PinTranslation : public Translation {
 public:
  PinTranslation(an<Translation> source, const std::vector<detail::Placed>& pins) : source_(source) {
    size_t needed = 0;  // candidates to read so that the highest fixed place exists
    for (const auto& pin : pins) needed = std::max(needed, static_cast<size_t>(pin.place));
    std::set<std::string> wanted;
    for (const auto& pin : pins) wanted.insert(pin.text);
    CandidateList scanned;
    std::vector<std::string> texts;
    std::set<std::string> found;
    // Non-pinned candidates read, so that `needed` counts places the pins do not take.
    size_t others = 0;
    while (scanned.size() < kScan && !source_->exhausted() &&
           (found.size() < wanted.size() || others + found.size() < needed)) {
      auto candidate = source_->Peek();
      source_->Next();
      if (!candidate) continue;
      if (wanted.count(candidate->text())) found.insert(candidate->text()); else ++others;
      scanned.push_back(candidate);
      texts.push_back(candidate->text());
    }
    for (const auto index : detail::Arrange(texts, pins)) buffered_.push_back(scanned[index]);
    moved_ = found;
    Advance();
  }
  bool Next() override {
    if (exhausted()) return false;
    if (source_at_current_) {
      source_at_current_ = false;
      source_->Next();
    }
    Advance();
    return !exhausted();
  }
  an<Candidate> Peek() override { return current_; }

 private:
  void Advance() {
    current_.reset();
    if (position_ < buffered_.size()) {
      current_ = buffered_[position_++];
      return;
    }
    while (!source_->exhausted()) {
      auto candidate = source_->Peek();
      // A pinned word already placed is not offered a second time further down.
      if (!candidate || moved_.count(candidate->text())) {
        source_->Next();
        continue;
      }
      current_ = candidate;
      source_at_current_ = true;
      return;
    }
    set_exhausted(true);
  }
  an<Translation> source_;
  CandidateList buffered_;
  size_t position_ = 0;
  std::set<std::string> moved_;
  an<Candidate> current_;
  bool source_at_current_ = false;
};

std::vector<detail::Placed> PinsOf(const std::string& code) {
  std::vector<detail::Placed> placed;
  std::lock_guard<std::mutex> lock(mutex);
  const auto found = pins.find(code);
  if (found == pins.end()) return placed;
  for (const auto& pin : found->second) placed.push_back({pin.text, pin.place});
  return placed;
}

// 候选里的附加条目（时间日期、希腊字母、表情）同类首栏最多一个、最早排第三（emoji_limit.h）：
// - 普通词保前两位；同类首项在前面不够两个普通词时先压着，够了按时间日期→希腊字母→表情依次放出；
// - 多余的表情不出，多余的时间日期与希腊字母包成 cyime_*_extra 延后到前 4 个普通词之后并仅在展开页显示；
// - 用户固定的候选（`pinned`）按普通词原样放过，固定的表情也算那一个。
class ExtraLimitTranslation : public Translation {
 public:
  ExtraLimitTranslation(an<Translation> source, std::set<std::string> pinned, bool pinned_emoji)
      : source_(std::move(source)), pinned_(std::move(pinned)), placement_(pinned_emoji) {
    Advance();
  }
  bool Next() override {
    if (exhausted()) return false;
    if (source_at_current_) {
      source_at_current_ = false;
      source_->Next();
    }
    Advance();
    return !exhausted();
  }
  an<Candidate> Peek() override { return current_; }

 private:
  emoji_limit::ExtraKind Classify(const an<Candidate>& candidate) const {
    if (pinned_.count(candidate->text())) return emoji_limit::ExtraKind::kNormal;
    // Only emoji a simplifier (simplifier@emoji) put after a word; punct lists and user phrases are left alone.
    if (candidate->type() == "simplified" && emoji_limit::IsEmoji(candidate->text())) {
      return emoji_limit::ExtraKind::kEmoji;
    }
    // Check genuine candidate type too so traditionalized datetime hints (e.g. 周六 -> 週六) keep their kind.
    const auto genuine = Candidate::GetGenuineCandidate(candidate);
    const std::string& type = genuine ? genuine->type() : candidate->type();
    if (emoji_limit::IsDatetimeType(candidate->type()) || emoji_limit::IsDatetimeType(type)) {
      return emoji_limit::ExtraKind::kDatetime;
    }
    if (emoji_limit::IsGreekType(candidate->type()) || emoji_limit::IsGreekType(type)) {
      return emoji_limit::ExtraKind::kGreek;
    }
    return emoji_limit::ExtraKind::kNormal;
  }

  static an<Candidate> WrapOverflow(const an<Candidate>& candidate, emoji_limit::ExtraKind kind) {
    const char* extra_type = emoji_limit::OverflowTypeFor(kind);
    if (candidate->type() == extra_type) return candidate;
    return New<ShadowCandidate>(candidate, extra_type, std::string(), std::string(), true);
  }

  an<Candidate> TakeHeld(emoji_limit::ExtraKind kind) {
    if (kind == emoji_limit::ExtraKind::kDatetime) return std::move(held_datetime_);
    if (kind == emoji_limit::ExtraKind::kGreek) return std::move(held_greek_);
    if (kind == emoji_limit::ExtraKind::kEmoji) return std::move(held_emoji_);
    return nullptr;
  }

  void StoreHeld(emoji_limit::ExtraKind kind, an<Candidate> candidate) {
    if (kind == emoji_limit::ExtraKind::kDatetime) held_datetime_ = std::move(candidate);
    else if (kind == emoji_limit::ExtraKind::kGreek) held_greek_ = std::move(candidate);
    else if (kind == emoji_limit::ExtraKind::kEmoji) held_emoji_ = std::move(candidate);
  }

  void Advance() {
    current_.reset();
    if (const auto due = placement_.NextPrimaryDue(); due != emoji_limit::ExtraKind::kNormal) {
      current_ = TakeHeld(due);
      placement_.MarkPrimaryShown(due);
      if (current_) return;
    }
    if (placement_.OverflowDue() && !deferred_overflow_.empty()) {
      current_ = std::move(deferred_overflow_.front());
      deferred_overflow_.pop_front();
      return;
    }
    // Keep source_ positioned on the yielded candidate until Next() runs (after Menu::Prepare
    // appends current_ to Menu::candidates_), so upstream UniquifiedTranslation sees it in
    // Menu::candidates_ and merges duplicates instead of letting the last candidate repeat.
    while (!source_->exhausted()) {
      auto candidate = source_->Peek();
      if (!candidate) {
        source_->Next();
        continue;
      }
      const auto kind = Classify(candidate);
      if ((kind == emoji_limit::ExtraKind::kDatetime || kind == emoji_limit::ExtraKind::kGreek) &&
          !seen_extras_.insert(candidate->text()).second) {
        source_->Next();
        continue;
      }
      switch (placement_.Offer(kind)) {
        case emoji_limit::ExtraPlacement::Action::kShow:
          current_ = candidate;
          source_at_current_ = true;
          return;
        case emoji_limit::ExtraPlacement::Action::kShowOverflow:
          current_ = WrapOverflow(candidate, kind);
          source_at_current_ = true;
          return;
        case emoji_limit::ExtraPlacement::Action::kHoldPrimary:
          StoreHeld(kind, candidate);
          source_->Next();
          break;
        case emoji_limit::ExtraPlacement::Action::kHoldOverflow:
          deferred_overflow_.push_back(WrapOverflow(candidate, kind));
          source_->Next();
          break;
        case emoji_limit::ExtraPlacement::Action::kDrop:
          source_->Next();
          break;
      }
    }
    // Source exhausted: flush any held datetime/greek primary (for pure shortcuts like rqzh/rqen)
    // and any deferred overflow items; emoji with fewer than two ordinary words is still dropped.
    if (const auto end_due = placement_.NextPrimaryAtEnd(); end_due != emoji_limit::ExtraKind::kNormal) {
      current_ = TakeHeld(end_due);
      placement_.MarkPrimaryShown(end_due);
      if (current_) return;
    }
    if (!deferred_overflow_.empty()) {
      current_ = std::move(deferred_overflow_.front());
      deferred_overflow_.pop_front();
      return;
    }
    set_exhausted(true);
  }
  an<Translation> source_;
  std::set<std::string> pinned_;
  std::set<std::string> seen_extras_;
  emoji_limit::ExtraPlacement placement_;
  an<Candidate> held_datetime_;
  an<Candidate> held_greek_;
  an<Candidate> held_emoji_;
  std::deque<an<Candidate>> deferred_overflow_;
  an<Candidate> current_;
  bool source_at_current_ = false;
};

// 删掉/降权的候选（sentence_block.h）：cyime_sentence_block.txt 只由安卓端写，按修改时间和大小缓存，变了才重读。
// Initialize 用和 cyime_pins.txt 同一个用户目录打开它；没打开时什么都不挪。
sentence_block::BlockFile block_file;

// A sentence the engine composed (two words or more), not a dictionary or user word.
bool ComposedSentence(const an<Candidate>& candidate) {
  const auto sentence = As<Sentence>(Candidate::GetGenuineCandidate(candidate));
  return sentence && sentence->components().size() >= 2;
}

// The menu of a code with demoted candidates: candidates are read until sentence_block::kKeep others are found (or the
// menu ends); a demoted candidate (CyLM 1-component sentence, Rime composed sentence, or unlearned dictionary word
// forgotten on its own code span) goes after those, the rest follow as they come.
class SentenceBlockTranslation : public Translation {
 public:
  SentenceBlockTranslation(an<Translation> source, const std::string& input, const std::string& code,
                           const std::set<std::string>& blocked)
      : source_(std::move(source)) {
    CandidateList scanned;
    std::vector<bool> flags;
    size_t others = 0;
    while (others < sentence_block::kKeep && scanned.size() < kScan && !source_->exhausted()) {
      auto candidate = source_->Peek();
      source_->Next();
      if (!candidate) continue;
      bool hit = false;
      if (candidate->end() > candidate->start() && candidate->end() <= input.size()) {
        const auto cand_code = sentence_block::NormalizeCode(
            input.substr(candidate->start(), candidate->end() - candidate->start()));
        hit = (cand_code == code && blocked.count(candidate->text()) > 0) ||
            (cand_code != code && block_file.Contains(cand_code, candidate->text()));
      }
      if (!hit) ++others;
      scanned.push_back(candidate);
      flags.push_back(hit);
    }
    for (const auto index : sentence_block::Demote(flags)) buffered_.push_back(scanned[index]);
    Advance();
  }
  bool Next() override {
    if (exhausted()) return false;
    if (source_at_current_) {
      source_at_current_ = false;
      source_->Next();
    }
    Advance();
    return !exhausted();
  }
  an<Candidate> Peek() override { return current_; }

 private:
  void Advance() {
    current_.reset();
    if (position_ < buffered_.size()) {
      current_ = buffered_[position_++];
      return;
    }
    while (!source_->exhausted()) {
      auto candidate = source_->Peek();
      if (!candidate) {
        source_->Next();
        continue;
      }
      current_ = candidate;
      source_at_current_ = true;
      return;
    }
    set_exhausted(true);
  }
  an<Translation> source_;
  CandidateList buffered_;
  size_t position_ = 0;
  an<Candidate> current_;
  bool source_at_current_ = false;
};

// Move only an existing, uncorrected reading. Keep its native object and the lazy tail so
// selecting a promoted word still consumes the original code and updates its user dictionary.
an<Translation> PreferContinuation(an<Translation> source, const std::string& choices, size_t start, size_t end,
                                   bool fallback = false) {
  if (!source || end <= start) return source;
  const size_t length = end - start;
  CandidateList head;
  size_t best = std::string::npos, chosen = 0;
  // Single initials have hundreds of readings. Other keys keep the normal short menu budget.
  const size_t limit = length == 1 ? 256 : fallback ? 128 : length <= 6 ? 64 : 24;
  while (!source->exhausted() && head.size() < limit) {
    auto candidate = source->Peek();
    source->Next();
    if (!candidate) continue;
    head.push_back(candidate);
    if (candidate->start() != start || candidate->end() != end) continue;
    const auto rank = choices.find("\n" + candidate->text() + "\n");
    if (rank >= best) continue;
    auto phrase = As<Phrase>(Candidate::GetGenuineCandidate(candidate));
    if (!phrase || !phrase->is_exact_match() || phrase->fuzzy_spelling() ||
        phrase->correction_marks().find('=') != std::string::npos ||
        candidate->type() == "cyime_omission" || candidate->type() == "cyime_spelling_edit") continue;
    if (fallback && (phrase->code().size() != 1 || !phrase->spelt_in_full())) continue;
    best = rank;
    chosen = head.size() - 1;
    if (rank == 0) break;
  }
  if (chosen > 0) {
    auto preferred = As<Phrase>(Candidate::GetGenuineCandidate(head[chosen]));
    size_t slot = preferred ? chosen : 0;
    // Across contexts aim for third place, or the second reading when an
    // emoji or mixed word occupies the third row. Keep the contextual leader.
    const auto movable = [&](size_t i) {
      const auto& text = head[i]->text();
      if (head[i]->start() != start || head[i]->end() != end || text.empty() ||
          std::any_of(text.begin(), text.end(), [](unsigned char c) { return c < 0x80; }) ||
          emoji_limit::IsEmoji(text)) return false;
      auto phrase = As<Phrase>(Candidate::GetGenuineCandidate(head[i]));
      return phrase && Language::intelligible(phrase, preferred) &&
          phrase->code().size() == preferred->code().size() && !phrase->fuzzy_spelling() &&
          phrase->correction_marks().find('=') == std::string::npos;
    };
    const size_t floor = !fallback ? 0 : (slot > 2 && !movable(2) ? 1 : 2);
    for (size_t i = slot; i-- > floor;) {
      if (!movable(i)) continue;
      std::swap(head[i], head[slot]);
      slot = i;
    }
  }
  auto front = New<FifoTranslation>();
  for (const auto& candidate : head) front->Append(candidate);
  if (source->exhausted()) return front;
  return front + source;
}

// 辅助码「逐字筛选」（leading_aux.h）: only dictionary and user words and single characters whose first character fits.
class LeadingAuxTranslation : public Translation {
 public:
  LeadingAuxTranslation(an<Translation> source, const leading_aux::Rule& rule) : source_(std::move(source)), rule_(rule) {
    Settle();
  }
  bool Next() override {
    if (exhausted()) return false;
    source_->Next();
    Settle();
    return !exhausted();
  }
  an<Candidate> Peek() override { return exhausted() ? nullptr : source_->Peek(); }

 private:
  bool Keeps(const an<Candidate>& candidate) const {
    if (!candidate || candidate->type() == "cyime_mixed" || ComposedSentence(candidate)) return false;
    if (rule_.Allows(candidate->text())) return true;
    // Traditional output shows 體 for the word 体 the tables list.
    const auto genuine = Candidate::GetGenuineCandidate(candidate);
    return genuine && rule_.Allows(genuine->text());
  }
  // Stays on the next candidate kept, so the source moves on only after the menu has taken it (see ExtraLimitTranslation).
  void Settle() {
    while (!source_->exhausted() && !Keeps(source_->Peek())) source_->Next();
    if (source_->exhausted()) set_exhausted(true);
  }
  an<Translation> source_;
  const leading_aux::Rule rule_;
};

// Appended by the engine after every schema's own filters (engine.cc): 辅助码「逐字筛选」 while it is typed, the emoji
// limit for every menu, blocked sentences moved down, then the pins of the code when it has any (a pin still wins over a block).
// A local correction is not a permanent block. Only rotate whole Chinese
// readings at this exact spelling; never synthesize a candidate or drain the tail.
an<Translation> PreferRetry(an<Translation> source, const string& rejected, size_t end) {
  if (!source || source->exhausted()) return source;
  CandidateList head;
  vector<size_t> slots;
  an<Phrase> original;
  vector<std::pair<size_t, an<Candidate>>> skipped;
  while (!source->exhausted() && head.size() < 16) {
    const auto item = source->Peek();
    source->Next();
    if (!item) continue;
    head.push_back(item);
    if (item->start() || item->end() != end || item->text().empty() ||
        emoji_limit::IsEmoji(item->text()) ||
        std::any_of(item->text().begin(), item->text().end(), [](unsigned char c) { return c < 0x80; }))
      continue;
    const auto phrase = As<Phrase>(Candidate::GetGenuineCandidate(item));
    if (!phrase || !phrase->is_exact_match() || phrase->fuzzy_spelling() ||
        phrase->correction_marks().find('=') != string::npos ||
        item->type() == "cyime_spelling_edit" || item->type() == "cyime_omission") continue;
    if (original && original->spelt_in_full() &&
        (!phrase->spelt_in_full() || phrase->code() != original->code())) continue;
    slots.push_back(head.size() - 1);
    const auto rank = std::min(rejected.find("\n" + item->text() + "\n"),
                               rejected.find("\n" + phrase->text() + "\n"));
    if (rank != string::npos) {
      if (!original) original = phrase;
      skipped.emplace_back(rank, item);
      continue;
    }
    if (!skipped.empty()) {
      std::stable_sort(skipped.begin(), skipped.end(), [](const auto& a, const auto& b) {
        return a.first < b.first;
      });
      head[slots.front()] = item;
      for (size_t i = 0; i < skipped.size(); ++i) head[slots[i + 1]] = skipped[i].second;
    }
    break;
  }
  auto front = New<FifoTranslation>();
  for (const auto& item : head) front->Append(item);
  if (source->exhausted()) return front;
  return front + source;
}

class PinFilter : public Filter {
 public:
  explicit PinFilter(const Ticket& ticket) : Filter(ticket) {}
  // The engine applies a filter right after asking whether it applies to the segment.
  bool AppliesToSegment(Segment* segment) override {
    pinned_.clear();
    choices_.clear();
    frequent_.clear();
    retry_.clear();
    blocked_.clear();
    has_blocks_ = false;
    input_.clear();
    code_.clear();
    leading_ = false;
    if (!engine_ || !segment || !engine_->context()) return false;
    auto* ctx = engine_->context();
    const auto& input = ctx->composition().input();
    if (const auto& aux = engine_->context()->get_property("cyime_aux"); !aux.empty()) {
      leading_rule_.Read(aux);
      leading_ = leading_rule_.Holds(engine_->context()->input());
    }
    if (segment->end > segment->start && segment->end <= input.size()) {
      const auto code = NormalizeCode(input.substr(segment->start, segment->end - segment->start));
      pinned_ = PinsOf(code);
      has_blocks_ = block_file.HasAny();
      if (has_blocks_) {
        blocked_ = block_file.For(code);
        input_ = input;
        code_ = code;
      }
    }
    if (segment->start == 0 && segment->end == input.size() && !input.empty() &&
        ctx->caret_pos() == input.size() && segment->HasTag("abc") &&
        !ctx->get_option("ascii_mode") && !ctx->get_option("_cyime_incognito") &&
        ctx->get_property("cyime_aux").empty() && ctx->get_property("cyime_aux_auto").empty()) {
      const auto retry = ctx->get_property("cyime_retype");
      if (!retry.empty() && retry.compare(0, input.size() + 1, input + "\n") == 0)
        retry_ = retry.substr(input.size());
    }
    if (segment->start < segment->end && segment->end == input.size() && segment->HasTag("abc") &&
        segment->end - segment->start <= kMaxCode && ctx->caret_pos() == input.size() &&
        input.find_first_not_of("abcdefghijklmnopqrstuvwxyz'23456789") == std::string::npos &&
        !ctx->get_option("ascii_mode") && !ctx->get_option("_cyime_incognito") &&
        ctx->get_property("cyime_aux").empty()) {
      start_ = segment->start;
      end_ = segment->end;
      if (start_ != 0) {
        // Undo or caret edits can change the confirmed prefix without a new first key.
        choices_ = ctx->get_property("cyime_segment_choices");
        if (!choices_.empty() && (ctx->composition().GetConfirmedPosition() != start_ ||
            ctx->get_property("cyime_segment_text") != cyime::pinyin_selection::ConfirmedText(*ctx)))
          choices_.clear();
        return true;
      }
      if (input.size() >= 2 && input.size() <= 6 &&
          ctx->get_property("cyime_aux_auto").empty()) {
        const auto words = ctx->get_property("cyime_frequent_singles");
        const auto key = "\n" + input + "\t";
        const auto offset = words.find(key);
        if (offset != std::string::npos) {
          const auto first = offset + key.size();
          const auto last = words.find('\n', first);
          if (last != std::string::npos) frequent_ = "\n" + words.substr(first, last - first) + "\n";
        }
      }
      choices_ = ctx->get_property("cyime_context_choices");
      if (!choices_.empty() && input.front() >= 'a' && input.front() <= 'z') {
        const auto readings = ctx->get_property("cyime_context_readings");
        if (!readings.empty() && readings.front() != input.front() &&
            readings.find(std::string(" ") + input.front()) == std::string::npos)
          choices_.clear();
      }
    }
    return true;
  }
  an<Translation> Apply(an<Translation> translation, CandidateList*) override {
    if (!translation) return translation;
    if (leading_) translation = New<LeadingAuxTranslation>(translation, leading_rule_);
    std::set<std::string> texts;
    bool pinned_emoji = false;
    for (const auto& pin : pinned_) {
      texts.insert(pin.text);
      pinned_emoji = pinned_emoji || emoji_limit::IsEmoji(pin.text);
    }
    translation = New<ExtraLimitTranslation>(translation, std::move(texts), pinned_emoji);
    if (!choices_.empty()) translation = PreferContinuation(translation, choices_, start_, end_);
    if (!frequent_.empty()) translation = PreferContinuation(translation, frequent_, start_, end_, true);
    if (has_blocks_) translation = New<SentenceBlockTranslation>(translation, input_, code_, blocked_);
    if (!retry_.empty()) translation = PreferRetry(translation, retry_, engine_->context()->input().size());
    if (pinned_.empty()) return translation;
    return New<PinTranslation>(translation, pinned_);
  }

 private:
  std::vector<detail::Placed> pinned_;
  std::string choices_, frequent_, retry_;
  size_t start_ = 0, end_ = 0;
  std::set<std::string> blocked_;
  bool has_blocks_ = false;
  std::string input_;
  std::string code_;
  leading_aux::Rule leading_rule_;
  bool leading_ = false;
};

// Adds, moves (place changed) or removes the pin of `text` for `code` and saves. `place` -1 removes.
// True when the pins now are as requested.
bool Change(const std::string& code, const std::string& text, int place, const std::string& schema = {}) {
  if (!Valid(code, text) || place < -1 || place > kMaxPlace || schema.size() > kMaxSchema ||
      schema.find_first_of("\t\r\n") != std::string::npos) return false;
  std::lock_guard<std::mutex> lock(mutex);
  auto& list = pins[code];
  const auto existing = std::find_if(list.begin(), list.end(), [&](const Pin& pin) { return pin.text == text; });
  const bool unchanged = place < 0 ? existing == list.end() : existing != list.end() && existing->place == place;
  if (unchanged) {
    if (list.empty()) pins.erase(code);
    return true;
  }
  const auto before = list;
  const auto countBefore = count;
  // Moving a pin to another place keeps the schema it was first pinned in when none is given now.
  const auto pinnedIn = !schema.empty() || existing == list.end() ? schema : existing->schema;
  if (existing != list.end()) { list.erase(existing); --count; }
  // One place holds one word: a word fixed at a place another pin of this code holds replaces that pin, which
  // goes back to its learned order. Pushing it one place down instead (as before) made both cards wrong: the new
  // word showed 「第 2 位」 at 3, and the words fixed below it moved down one each.
  if (place > 0) {
    const auto size = list.size();
    list.erase(std::remove_if(list.begin(), list.end(), [&](const Pin& pin) { return pin.place == place; }), list.end());
    count -= size - list.size();
  }
  if (place >= 0) {
    if (count >= kMaxPins) { list = before; count = countBefore; if (list.empty()) pins.erase(code); return false; }
    // Later than every pin of this code, so a clock set back still appends.
    long long time = static_cast<long long>(std::time(nullptr));
    for (const auto& pin : list) time = std::max(time, pin.time);
    list.push_back({text, time, place, pinnedIn});
    ++count;
  }
  if (list.empty()) pins.erase(code);
  if (!Save()) {
    if (before.empty()) pins.erase(code); else pins[code] = before;
    count = countBefore;
    return false;
  }
  return true;
}
}  // namespace

void Initialize(const std::string& user_dir) {
  {
    std::lock_guard<std::mutex> lock(mutex);
    file = std::filesystem::u8path(user_dir) / "cyime_pins.txt";
    Load();
  }
  block_file.Open(user_dir);
  Registry::instance().Register("cyime_pins", new Component<PinFilter>());
}

std::string NormalizeCode(const std::string& input) {
  std::string code;
  for (const char c : input)
    if (c != '\'' && c != ' ') code.push_back(c);
  return code;
}

std::string ActiveCode(Context* context) {
  if (!context || context->composition().empty()) return {};
  const auto& composition = context->composition();
  const auto& segment = composition.back();
  const auto& input = composition.input();
  if (segment.end <= segment.start || segment.end > input.size()) return {};
  return NormalizeCode(input.substr(segment.start, segment.end - segment.start));
}

bool Blocked(Context* context, const std::string& text) { return block_file.Contains(ActiveCode(context), text); }

std::vector<std::string> Pinned(const std::string& code) {
  std::vector<std::string> texts;
  std::lock_guard<std::mutex> lock(mutex);
  const auto found = pins.find(code);
  if (found == pins.end()) return texts;
  for (const auto& pin : found->second) texts.push_back(pin.text);
  return texts;
}

std::set<std::string> BlockedSentences(const std::string& code) {
  return block_file.For(code);
}

bool IsPinned(const std::string& code, const std::string& text) {
  std::lock_guard<std::mutex> lock(mutex);
  const auto found = pins.find(code);
  return found != pins.end() && std::any_of(found->second.begin(), found->second.end(),
      [&](const Pin& pin) { return pin.text == text; });
}

int PinnedPlace(const std::string& code, const std::string& text) {
  std::lock_guard<std::mutex> lock(mutex);
  const auto found = pins.find(code);
  if (found == pins.end()) return -1;
  for (const auto& pin : found->second)
    if (pin.text == text) return pin.place;
  return -1;
}

int MenuPlace(Context* context, const std::string& text) {
  if (!context || context->composition().empty() || text.empty()) return 0;
  const auto& menu = context->composition().back().menu;
  for (size_t i = 0; menu && i < kScan; ++i) {
    const auto candidate = menu->GetCandidateAt(i);
    if (!candidate) break;
    if (candidate->text() == text) return static_cast<int>(i) + 1;
  }
  return 0;
}

namespace {
bool SetActive(Context* context, const std::string& text, int place, const std::string& schema) {
  const auto code = ActiveCode(context);
  if (!Valid(code, text)) return false;
  if (place >= 0 && MenuPlace(context, text) == 0) return false;
  if (!Change(code, text, place, schema)) return false;
  context->RefreshNonConfirmedComposition();
  return true;
}
}  // namespace

bool SetPinned(Context* context, const std::string& text, bool pinned, const std::string& schema) {
  return SetActive(context, text, pinned ? 0 : -1, schema);
}

bool SetPinnedAt(Context* context, const std::string& text, int place, const std::string& schema) {
  return place >= 1 && SetActive(context, text, place, schema);
}

bool PinCode(const std::string& code, const std::string& text, int place, const std::string& schema) {
  return place >= 0 && Change(NormalizeCode(code), text, place, schema);
}

bool UnpinCode(const std::string& code, const std::string& text) {
  return Change(NormalizeCode(code), text, -1);
}

std::vector<Entry> All() {
  std::vector<Entry> entries;
  std::lock_guard<std::mutex> lock(mutex);
  for (const auto& [code, list] : pins)
    for (const auto& pin : list) entries.push_back({code, pin.text, pin.place, pin.schema});
  return entries;
}

namespace detail {
std::vector<size_t> Arrange(const std::vector<std::string>& texts, const std::vector<Placed>& pins) {
  std::vector<size_t> at(pins.size(), texts.size());  // where each pin's text first appears
  std::set<std::string> pinned;
  for (size_t p = 0; p < pins.size(); ++p) {
    if (!pinned.insert(pins[p].text).second) continue;  // a text pinned twice: the first pin counts
    const auto found = std::find(texts.begin(), texts.end(), pins[p].text);
    if (found != texts.end()) at[p] = found - texts.begin();
  }
  std::vector<size_t> order;
  for (size_t p = 0; p < pins.size(); ++p)
    if (at[p] < texts.size() && pins[p].place == 0) order.push_back(at[p]);
  for (size_t i = 0; i < texts.size(); ++i)
    if (!pinned.count(texts[i])) order.push_back(i);
  std::vector<size_t> fixed;
  for (size_t p = 0; p < pins.size(); ++p)
    if (at[p] < texts.size() && pins[p].place > 0) fixed.push_back(p);
  // Lowest place first; two pins at one place (a file written before Change replaced such a pin): the later pin
  // keeps it, as it would replace the earlier one now, and the earlier one goes right after.
  std::stable_sort(fixed.begin(), fixed.end(), [&](size_t a, size_t b) {
    return pins[a].place != pins[b].place ? pins[a].place < pins[b].place : a > b;
  });
  size_t next = 0;
  for (const auto p : fixed) {
    const auto slot = std::min(std::max(static_cast<size_t>(pins[p].place - 1), next), order.size());
    order.insert(order.begin() + slot, at[p]);
    next = slot + 1;
  }
  return order;
}
}  // namespace detail
}  // namespace cyime::pins
