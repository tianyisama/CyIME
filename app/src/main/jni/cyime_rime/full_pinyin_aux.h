#pragma once

// 全拼直接辅助（12-13，默认关）：全拼打完拼音直接接两码形码，如 xiaold → 小、haonz → 好。
// 只认这一种情况，别的一律当拼音，保证「打对的排第一」：
//  - 整串本身能切成完整音节（xian、xiaoli）→ 不当形码；
//  - 末尾两码能开头一个音节（zh、an、sh）→ 不当形码，用户可能正在打下一个字；
//  - 前面的部分必须切成完整音节（不靠简拼），末尾两码是形码。
// 只做纯字符串判断，查拼写表由调用方给回调（Rime 的 prism），这样能在主机上单测。

#include <cstddef>
#include <functional>
#include <string>
#include <utility>
#include <vector>

namespace cyime {
namespace full_pinyin_aux {

// input.substr(pos, len) 是不是一个完整音节的正常拼写（不是简拼、纠错、模糊音）。
using SpellingCheck = std::function<bool(size_t pos, size_t len)>;
// 有没有音节（含简拼）以 code 开头。
using PrefixCheck = std::function<bool(const std::string& code)>;

constexpr size_t kMaxSyllableLength = 6;  // zhuang / chuang / shuang
constexpr size_t kShapeLength = 2;

struct TrailingShape {
  size_t pinyin_length = 0;  // 前面拼音的长度（形码从这里开始）
  std::string code;          // 两码形码
  // 能作为最后一个音节的拼写（起点, 长度），如 xian 有 xian 和 an 两种切法。
  std::vector<std::pair<size_t, size_t>> last_syllables;
};

// [0, end) 能不能整个切成完整音节；' 是分隔符。
bool SplitsIntoSyllables(const std::string& input, size_t end, const SpellingCheck& spelling);

// 输入是不是「完整拼音 + 两码形码」；是的话填 out 并返回 true。
bool FindTrailingShape(const std::string& input, const SpellingCheck& spelling,
                       const PrefixCheck& starts_syllable, TrailingShape* out);

}  // namespace full_pinyin_aux
}  // namespace cyime
