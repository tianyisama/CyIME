#pragma once

#include <algorithm>
#include <charconv>
#include <cstdint>
#include <memory>
#include <string>
#include <string_view>
#include <vector>

namespace cyime {

// Only synchronous candidate selections, never ordinary sentence commits,
// feed the short-code history. No composing text is kept between calls.
struct InitialPick {
  inline static thread_local bool active = false;
  inline static thread_local bool scoped = false;
  bool previous = active, previous_scope = scoped;
  explicit InitialPick(bool local_choices) { active = true; scoped = local_choices; }
  ~InitialPick() { active = previous; scoped = previous_scope; }
};

// Persist up to five selection ticks per spelling on the existing word row.
// The user dictionary transaction, deletion, export and restore own the data.
// Other spellings and words never age these votes out of the window.
struct InitialHistory {
  static constexpr size_t kWindow = 5;
  static constexpr size_t kMaxKeys = 12;
  static constexpr size_t kMaxSpelling = kMaxKeys * 6;
  static constexpr size_t kMaxHistory = 768;

  // Compact markers reuse the reading on the same user dictionary row. '@'
  // records a full spelling, '+' a word completed by an association tap.
  static bool Eligible(const std::string& input) {
    return input.size() >= 2 && input.size() <= kMaxSpelling &&
        input.find_first_not_of("abcdefghijklmnopqrstuvwxyz") == std::string::npos;
  }

  static bool MatchesRow(std::string_view input, std::string_view key, bool initials) {
    size_t i = 0;
    bool start = true;
    for (char c : key) {
      if (c == '\t') break;
      if (c == ' ') { start = true; continue; }
      if ((!initials || start) && (i == input.size() || input[i++] != c)) return false;
      start = false;
    }
    return i == input.size();
  }

  // Keep both boundaries when a digraph could consume the next initial.
  static bool Matches(const std::string& input, const std::vector<std::string>& syllables) {
    if (input.size() > kMaxKeys || syllables.size() < 2) return false;
    bool reachable[kMaxKeys + 1] = {true};
    for (const auto& syllable : syllables) {
      if (syllable.empty()) return false;
      for (size_t i = input.size(); i > 0; --i) {
        reachable[i] = (reachable[i - 1] && input[i - 1] == syllable.front()) ||
            (i >= 2 && reachable[i - 2] && syllable.size() >= 2 && syllable[1] == 'h' &&
             input.compare(i - 2, 2, syllable, 0, 2) == 0);
      }
      reachable[0] = false;
    }
    return reachable[input.size()];
  }

  template <typename Visit>
  static void Read(std::string_view data, Visit visit) {
    if (data.size() > kMaxHistory) return;
    while (!data.empty()) {
      const auto sep = data.find(',');
      auto item = data.substr(0, sep);
      auto colon = item.find(':');
      const bool marker = colon == 1 && (item.front() == '@' || item.front() == '+');
      if ((marker || colon >= 2) && colon <= kMaxKeys && colon + 1 < item.size()) {
        auto code = item.substr(0, colon);
        uint64_t tick = 0;
        const auto end = item.data() + item.size();
        auto parsed = std::from_chars(item.data() + colon + 1, end, tick);
        if (parsed.ec == std::errc{} && parsed.ptr == end && tick &&
            (marker || code.find_first_not_of("bcdfghjklmnpqrstwxyz") == std::string_view::npos))
          visit(code, tick);
      }
      if (sep == std::string_view::npos) break;
      data.remove_prefix(sep + 1);
    }
  }

  static std::string Add(const std::string& data, const std::string& code, uint64_t tick) {
    std::string next = code + ":" + std::to_string(tick);
    size_t matches = 1;
    Read(data, [&](std::string_view other, uint64_t when) {
      if (other == code && ++matches > kWindow) return;
      auto item = "," + std::string(other) + ":" + std::to_string(when);
      if (next.size() + item.size() <= kMaxHistory) next += item;
    });
    return next;
  }

  static void UndoLatest(std::string& data, uint64_t tick) {
    if (data.empty()) return;
    const auto end = data.find(',');
    const auto value = data.substr(0, end);
    const auto sep = value.find(':');
    if (sep != std::string::npos && value.substr(sep + 1) == std::to_string(tick))
      data.erase(0, end == std::string::npos ? end : end + 1);
  }
};

// Combine only the rows that are actual whole-word candidates of the
// current input. A majority of the last five explicit picks wins.
template <typename Entry>
struct InitialVotes : InitialHistory {
  const std::string& code;
  using Window = std::vector<std::pair<uint64_t, std::shared_ptr<Entry>>>;
  Window recent, inferred;

  explicit InitialVotes(const std::string& input) : code(input) {}
  void Observe(const std::string& key, const std::string& value, const std::shared_ptr<Entry>& entry, uint64_t now) {
    const auto at = value.find(" i=");
    if (at == std::string::npos) return;
    const auto start = at + 3;
    Read(std::string_view(value).substr(start, value.find(' ', start) - start),
         [&](std::string_view keys, uint64_t tick) {
      if (tick >= now) return;
      bool derived = false;
      if (keys == "@" || keys == "+") {
        if (!MatchesRow(code, key, false)) {
          if (!MatchesRow(code, key, true)) return;
          derived = keys == "@";
        }
      } else if (keys != code) return;
      auto& window = derived ? inferred : recent;
      auto pos = std::lower_bound(window.begin(), window.end(), tick,
          [](const auto& row, uint64_t t) { return row.first > t; });
      if (pos != window.end() && pos->first == tick) return;
      window.emplace(pos, tick, entry);
      if (window.size() > kWindow) window.pop_back();
    });
  }
  static std::shared_ptr<Entry> Majority(const Window& window) {
    for (const auto& pick : window) {
      if (std::count_if(window.begin(), window.end(), [&](const auto& row) {
            return row.second == pick.second;
          }) > kWindow / 2)
        return pick.second;
    }
    return nullptr;
  }
  std::shared_ptr<Entry> Winner() const {
    auto exact = Majority(recent);
    return exact ? exact : Majority(inferred);
  }
};

}  // namespace cyime
