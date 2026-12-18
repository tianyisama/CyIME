// Standalone host test: g++ -std=c++17 -I.. full_pinyin_aux_test.cc ../full_pinyin_aux.cc && ./a.out
// 音节表是普通话全部 400 多个无调音节，按 Rime 全拼 prism 的「正常拼写」看待。
#include "../full_pinyin_aux.h"

#include <cstdio>
#include <set>
#include <string>

using cyime::full_pinyin_aux::FindTrailingShape;
using cyime::full_pinyin_aux::TrailingShape;

namespace {
const char* kSyllables =
    "a ai an ang ao ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu ca cai can cang cao ce cen "
    "ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci "
    "cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du "
    "duan dui dun duo e ei en eng er fa fan fang fei fen feng fo fou fu ga gai gan gang gao ge gei gen geng gong "
    "gou gu gua guai guan guang gui gun guo ha hai han hang hao he hei hen heng hm hng hong hou hu hua huai huan "
    "huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei "
    "ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li lia lian liang liao "
    "lie lin ling liu lo long lou lu luan lun luo lv lve m ma mai man mang mao me mei men meng mi mian miao mie "
    "min ming miu mo mou mu n na nai nan nang nao ne nei nen neng ng ni nian niang niao nie nin ning niu nong "
    "nou nu nuan nun nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu qi qia "
    "qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri rong rou ru rua ruan rui "
    "run ruo sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai "
    "shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie "
    "ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie xin xing "
    "xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze "
    "zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui "
    "zhun zhuo zi zong zou zu zuan zui zun zuo";
std::set<std::string> syllables;
int failures = 0;

bool Find(const std::string& input, TrailingShape* out) {
  auto spelling = [&](size_t pos, size_t len) { return syllables.count(input.substr(pos, len)) != 0; };
  auto starts = [&](const std::string& code) {
    for (const auto& s : syllables)
      if (s.compare(0, code.size(), code) == 0) return true;
    return false;
  };
  return FindTrailingShape(input, spelling, starts, out);
}

void ExpectShape(const std::string& input, size_t pinyin, const std::string& code) {
  TrailingShape t;
  if (!Find(input, &t) || t.pinyin_length != pinyin || t.code != code) {
    std::printf("FAIL %s: want %zu+%s\n", input.c_str(), pinyin, code.c_str());
    ++failures;
  }
}

void ExpectPinyin(const std::string& input) {
  TrailingShape t;
  if (Find(input, &t)) {
    std::printf("FAIL %s: taken as %zu+%s, must stay pinyin\n", input.c_str(), t.pinyin_length, t.code.c_str());
    ++failures;
  }
}
}  // namespace

int main() {
  for (const char* p = kSyllables; *p;) {
    const char* q = p;
    while (*q && *q != ' ') ++q;
    syllables.emplace(p, q);
    p = *q ? q + 1 : q;
  }
  // 小鹤形码：小 ld、好 nz、我 pd、晓 ow、浩 dk、号 kv、握 ft、卧 ib。
  ExpectShape("xiaold", 4, "ld");
  ExpectShape("haonz", 3, "nz");
  ExpectShape("wopd", 2, "pd");
  ExpectShape("xiaoow", 4, "ow");
  ExpectShape("haodk", 3, "dk");
  ExpectShape("haokv", 3, "kv");
  ExpectShape("woft", 2, "ft");
  ExpectShape("woib", 2, "ib");
  // 整句末尾：前面几个完整音节都算拼音。
  ExpectShape("nihaonz", 5, "nz");
  ExpectShape("xi'anld", 5, "ld");
  {
    // xian 最后一个音节可以是 xian 也可以是 an（xi'an）。
    TrailingShape t;
    Find("xianld", &t);
    bool whole = false, tail = false;
    for (const auto& s : t.last_syllables) {
      whole |= s.first == 0 && s.second == 4;
      tail |= s.first == 2 && s.second == 2;
    }
    if (!whole || !tail) {
      std::printf("FAIL xianld: last syllables should include xian and an\n");
      ++failures;
    }
  }
  // 完整拼音永远是拼音（打对的排第一）。
  for (const char* s : {"xian", "xiaoli", "nihao", "zhongguo", "xiaohua", "wode", "haoa", "xi'an", "women"})
    ExpectPinyin(s);
  // 末尾两码能开头一个音节：当拼音（正在打下一个字）。
  for (const char* s : {"xiaozh", "xiaoch", "xiaosh", "nihaoan", "xiaoji", "haoba", "woqi", "xiaoen"})
    ExpectPinyin(s);
  // 前面不是完整音节（靠简拼）：当拼音。
  for (const char* s : {"xld", "xnld", "zgld", "xiaxld"}) ExpectPinyin(s);
  // 太短、带分隔或大写：不管。
  for (const char* s : {"ld", "a", "xiao'ld", "xiaoLD", "xiao;ld"}) ExpectPinyin(s);
  if (failures == 0) std::printf("OK full_pinyin_aux\n");
  return failures == 0 ? 0 : 1;
}
