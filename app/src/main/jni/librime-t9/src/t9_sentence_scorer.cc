#ifndef T9_ALGO_ONLY_BUILD
#include "t9_sentence_scorer.h"
#include "t9_ngram_model.h"
#include <rime/resource.h>
#include <rime/service.h>
#include <onnxruntime_cxx_api.h>
#include <utf8.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <limits>
#include <map>
#include <memory>
#include <mutex>
#include <system_error>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>
#if defined(__ANDROID__)
#include <sys/resource.h>
#endif

namespace rime {
namespace {

std::string ExtractTrailingHanContext(const std::string& raw, size_t max_chars = 16) {
  if (raw.empty()) return {};
  const std::string text = (raw[0] == '\x1e') ? raw.substr(1) : raw;
  auto run = text.end();
  size_t chars = 0;
  while (chars < max_chars && run != text.begin()) {
    auto at = run;
    const uint32_t c = utf8::prior(at, text.begin());
    if (!((c >= 0x3400 && c <= 0x4DBF) || (c >= 0x4E00 && c <= 0x9FFF) || c == 0x3007)) break;
    run = at;
    ++chars;
  }
  return std::string(run, text.end());
}

int DebounceMs() {
  static const int configured = []() {
    if (const char* env = std::getenv("CYIME_KV_DEBOUNCE_MS")) {
      const int v = std::atoi(env);
      if (v >= 0 && v <= 500) return v;
    }
    return 65;
  }();
  return configured;
}

// One shared CPU ORT session across sync (letter-layout pause) and async (T9 pause) paths.
struct SentenceScorer {
  Ort::Env environment{ORT_LOGGING_LEVEL_ERROR, "CyIME-T9"};
  Ort::Session session{nullptr};
  Ort::MemoryInfo memory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
  std::unordered_map<std::string, int64_t> vocabulary;
  std::unordered_map<std::string, double> scores;
  bool kv = false;
  int64_t past_layers = 6, past_heads = 6, past_head_dim = 64;

  explicit SentenceScorer(const path& model, const path& vocab) {
    std::ifstream input(vocab);
    std::string token;
    int64_t id = 0;
    // Split on LF only: the vocabulary contains U+2028/U+2029 tokens.
    while (std::getline(input, token)) {
      if (!token.empty() && token.back() == '\r') token.pop_back();
      vocabulary.emplace(token, id++);
    }
    kv = model.stem().string() == "t9_rerank";
    if (kv ? (id != 8000 || vocabulary.size() != 8000 || vocabulary.at("<s>") != 1 ||
              vocabulary.at("<unk>") != 3) : (id != 21128 || vocabulary.at("[MASK]") != 103))
      throw std::runtime_error("invalid T9 sentence vocabulary");
    Ort::SessionOptions options;
    const int threads = kv ? 2 : 1;
    options.SetIntraOpNumThreads(threads);
    options.SetInterOpNumThreads(1);
    options.SetExecutionMode(ExecutionMode::ORT_SEQUENTIAL);
    options.AddConfigEntry("session.intra_op.allow_spinning", "0");
    options.DisableCpuMemArena();
    options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_EXTENDED);
    session = Ort::Session(environment, model.c_str(), options);
    if (kv) {
      const auto shape = session.GetInputTypeInfo(3).GetTensorTypeAndShapeInfo().GetShape();
      if (shape.size() != 4 || shape[0] <= 0 || shape[0] > 32 ||
          shape[1] <= 0 || shape[1] > 32 || shape[3] <= 0 || shape[3] > 256) {
        throw std::runtime_error("invalid KV past_k shape in ONNX model");
      }
      past_layers = shape[0];
      past_heads = shape[1];
      past_head_dim = shape[3];
    }
  }

  // Tree-Attention deduplicated KV scoring over optional Han context + N-best candidates.
  // Shared context and shared candidate prefixes execute once; no branch attends to sibling branches.
  std::vector<double> ScoreKv(const std::string& left_context, const std::vector<std::string>& texts) {
    std::vector<int64_t> ids, positions, targets;
    std::vector<int32_t> parents;
    std::map<std::pair<int32_t, int64_t>, int32_t> children;

    const std::string ctx = ExtractTrailingHanContext(left_context, 16);
    int32_t cur = -1;
    int64_t prev_tok = 1;  // <s>
    int64_t depth = 0;
    for (auto p = ctx.begin(); p != ctx.end();) {
      auto begin = p;
      utf8::next(p, ctx.end());
      const auto it = vocabulary.find(std::string(begin, p));
      const int64_t tok = (it == vocabulary.end()) ? 3 : it->second;
      const int32_t u = static_cast<int32_t>(ids.size());
      children[{cur, tok}] = u;
      ids.push_back(prev_tok);
      positions.push_back(depth);
      targets.push_back(tok);
      parents.push_back(cur);
      cur = u;
      prev_tok = tok;
      ++depth;
    }
    const int32_t ctx_node = cur;
    const int64_t ctx_last_tok = prev_tok;
    const int64_t ctx_depth = depth;

    std::vector<std::vector<int32_t>> cand_nodes(texts.size());
    for (size_t i = 0; i < texts.size(); ++i) {
      const auto& text = texts[i];
      const auto count = utf8::distance(text.begin(), text.end());
      if (count < 4 || count > 36 || ctx_depth + count >= 126) continue;
      int32_t node = ctx_node;
      int64_t ptok = ctx_last_tok;
      int64_t d = ctx_depth;
      for (auto p = text.begin(); p != text.end();) {
        auto begin = p;
        utf8::next(p, text.end());
        const auto it = vocabulary.find(std::string(begin, p));
        const int64_t tok = (it == vocabulary.end()) ? 3 : it->second;
        const auto key = std::make_pair(node, tok);
        const auto found = children.find(key);
        int32_t u;
        if (found != children.end()) {
          u = found->second;
        } else {
          u = static_cast<int32_t>(ids.size());
          children.emplace(key, u);
          ids.push_back(ptok);
          positions.push_back(d);
          targets.push_back(tok);
          parents.push_back(node);
        }
        cand_nodes[i].push_back(u);
        node = u;
        ptok = tok;
        ++d;
      }
    }

    const size_t n = ids.size();
    if (n == 0 || n > 1280) throw std::runtime_error("invalid T9 rerank tree batch");
    std::vector<float> mask(n * (n + 1), -std::numeric_limits<float>::infinity());
    for (size_t u = 0; u < n; ++u) {
      for (int32_t a = static_cast<int32_t>(u); a >= 0; a = parents[static_cast<size_t>(a)]) {
        mask[u * (n + 1) + static_cast<size_t>(a) + 1] = 0.0f;
      }
    }
    const int64_t len = static_cast<int64_t>(n);
    const int64_t past_shape[] = {past_layers, past_heads, 1, past_head_dim};
    const int64_t mask_shape[] = {len, len + 1};
    std::vector<float> past(static_cast<size_t>(past_layers * past_heads * past_head_dim), 0.0f);
    Ort::Value inputs[] = {
        Ort::Value::CreateTensor<int64_t>(memory, ids.data(), n, &len, 1),
        Ort::Value::CreateTensor<int64_t>(memory, positions.data(), n, &len, 1),
        Ort::Value::CreateTensor<int64_t>(memory, targets.data(), n, &len, 1),
        Ort::Value::CreateTensor<float>(memory, past.data(), past.size(), past_shape, 4),
        Ort::Value::CreateTensor<float>(memory, past.data(), past.size(), past_shape, 4),
        Ort::Value::CreateTensor<float>(memory, mask.data(), mask.size(), mask_shape, 2)};
    const char* names[] = {"ids", "pos", "tgt", "past_k", "past_v", "mask"};
    const char* outputs[] = {"logp"};
    auto out = session.Run(Ort::RunOptions{nullptr}, names, inputs, 6, outputs, 1);
    auto info = out.front().GetTensorTypeAndShapeInfo();
    if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT || info.GetElementCount() != n)
      throw std::runtime_error("invalid T9 rerank output");
    const auto* values = out.front().GetTensorData<float>();
    std::vector<double> result(texts.size(), std::numeric_limits<double>::quiet_NaN());
    for (size_t i = 0; i < texts.size(); ++i) {
      if (cand_nodes[i].empty()) continue;
      double sum = 0.0;
      for (int32_t u : cand_nodes[i]) sum += values[u];
      result[i] = sum;
    }
    return result;
  }

  double Score(const std::string& text) {
    if (const auto found = scores.find(text); found != scores.end()) return found->second;
    std::vector<int64_t> ids{101};
    auto p = text.begin();
    while (p != text.end()) {
      const auto begin = p;
      utf8::next(p, text.end());
      auto token = vocabulary.find(std::string(begin, p));
      if (token == vocabulary.end()) return std::numeric_limits<double>::quiet_NaN();
      ids.push_back(token->second);
    }
    const size_t characters = ids.size() - 1;
    if (characters < 5 || characters > 24) return std::numeric_limits<double>::quiet_NaN();
    ids.push_back(102);
    constexpr size_t batch = 4;
    const size_t width = ids.size();
    std::vector<int64_t> tokens, mask(batch * width, 1), positions, targets;
    for (size_t position = characters - batch + 1; position <= characters; ++position) {
      tokens.insert(tokens.end(), ids.begin(), ids.end());
      tokens[tokens.size() - width + position] = 103;
      positions.push_back(position);
      targets.push_back(ids[position]);
    }
    const std::array<int64_t, 2> shape{batch, static_cast<int64_t>(width)};
    const std::array<int64_t, 1> rows{batch};
    std::array<Ort::Value, 4> inputs{
        Ort::Value::CreateTensor<int64_t>(memory, tokens.data(), tokens.size(), shape.data(), 2),
        Ort::Value::CreateTensor<int64_t>(memory, mask.data(), mask.size(), shape.data(), 2),
        Ort::Value::CreateTensor<int64_t>(memory, positions.data(), batch, rows.data(), 1),
        Ort::Value::CreateTensor<int64_t>(memory, targets.data(), batch, rows.data(), 1)};
    const char* names[] = {"input_ids", "attention_mask", "positions", "targets"};
    const char* outputs[] = {"scores"};
    auto result = session.Run(Ort::RunOptions{nullptr}, names, inputs.data(), 4, outputs, 1);
    const auto* values = result.front().GetTensorData<float>();
    double total = 0;
    for (size_t i = 0; i < batch; ++i) total += values[i];
    if (!std::isfinite(total)) throw std::runtime_error("non-finite T9 sentence score");
    if (scores.size() >= 2048) scores.clear();
    scores.emplace(text, total);
    return total;
  }
};

struct SentenceModelPathCache {
  std::mutex mutex;
  std::string key;
  path resolved;

  path Resolve(const std::string& model) {
    const std::string current_key = Service::instance().deployer().user_data_dir.string() + '\n' +
                                    model + '\n' + std::to_string(T9NgramModel::Generation());
    std::lock_guard<std::mutex> lock(mutex);
    if (current_key == key) return resolved;
    const ResourceType type{"t9_sentence", "", ".onnx"};
    std::unique_ptr<ResourceResolver> resolver(Service::instance().CreateResourceResolver(type));
    const path candidate = resolver->ResolvePath(model);
    const path vocab = candidate.parent_path() / (candidate.stem().string() + ".vocab");
    std::error_code ec1, ec2;
    key = current_key;
    if (std::filesystem::is_regular_file(candidate, ec1) &&
        std::filesystem::is_regular_file(vocab, ec2)) {
      resolved = candidate;
    } else {
      resolved.clear();
    }
    return resolved;
  }

  void Reset() {
    std::lock_guard<std::mutex> lock(mutex);
    key.clear();
    resolved.clear();
  }
};

SentenceModelPathCache& ModelPathCache() {
  static SentenceModelPathCache cache;
  return cache;
}

struct SharedModelHolder {
  std::mutex infer_mutex;
  std::unique_ptr<SentenceScorer> instance;
  path loaded_path;
  unsigned loaded_revision = 0;
  path failed_path;
  unsigned failed_revision = 0;

  SentenceScorer* Ensure(const path& model, unsigned revision) {
    if (!instance || loaded_path != model || loaded_revision != revision) {
      if (failed_path == model && failed_revision == revision) return nullptr;
      instance.reset();
      loaded_path.clear();
      const path vocab = model.parent_path() / (model.stem().string() + ".vocab");
      std::error_code ec1, ec2;
      if (!std::filesystem::is_regular_file(model, ec1) ||
          !std::filesystem::is_regular_file(vocab, ec2)) {
        failed_path = model;
        failed_revision = revision;
        return nullptr;
      }
      try {
        instance = std::make_unique<SentenceScorer>(model, vocab);
        loaded_path = model;
        loaded_revision = revision;
        failed_path.clear();
        failed_revision = 0;
      } catch (...) {
        failed_path = model;
        failed_revision = revision;
        throw;
      }
    }
    return instance.get();
  }
  void Reset() {
    std::lock_guard<std::mutex> lock(infer_mutex);
    instance.reset();
    loaded_path.clear();
    loaded_revision = 0;
    failed_path.clear();
    failed_revision = 0;
  }
};

SharedModelHolder& SharedScorer() {
  static SharedModelHolder holder;
  return holder;
}

class AsyncScorer {
 public:
  AsyncScorer() : worker_([this] { Work(); }) {}
  ~AsyncScorer() {
    { std::lock_guard<std::mutex> lock(mutex_); stopping_ = true; }
    wake_.notify_one();
    worker_.join();
  }
  bool Request(const path& model, const std::string& left_context,
               const std::vector<std::string>& texts, std::vector<double>* result) {
    const auto revision = T9NgramModel::Generation();
    std::lock_guard<std::mutex> lock(mutex_);
    const bool replaced = model_ != model || revision != revision_;
    if (!replaced && failed_) return false;
    if (replaced || texts_ != texts || context_ != left_context) {
      if (replaced) { revision_ = revision; loaded_ = failed_ = false; }
      model_ = model; context_ = left_context; texts_ = texts; ++generation_; ready_ = false;
      changed_ = std::chrono::steady_clock::now();
      wake_.notify_one();
    }
    if (ready_) *result = result_;
    return ready_;
  }
  int State() {
    std::lock_guard<std::mutex> lock(mutex_);
    return failed_ || texts_.empty() ? 0 : ready_ ? 2 : 1;
  }
  void Cancel() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (texts_.empty()) return;
    texts_.clear(); context_.clear(); ++generation_; ready_ = false;
    wake_.notify_one();
  }
  bool Loaded() { std::lock_guard<std::mutex> lock(mutex_); return loaded_; }
  std::string Status() {
    std::lock_guard<std::mutex> lock(mutex_);
    return failed_ ? "unavailable" : loaded_ ? "ready" : "loading";
  }
 private:
  void Work() {
#if defined(__ANDROID__)
    setpriority(PRIO_PROCESS, 0, 10);
#endif
    uint64_t processed = 0;
    const int debounce = DebounceMs();
    std::unique_lock<std::mutex> lock(mutex_);
    while (!stopping_) {
      wake_.wait(lock, [&] { return stopping_ || processed != generation_; });
      if (stopping_) break;
      const auto generation = generation_;
      if (texts_.empty()) { processed = generation; continue; }
      if (debounce > 0 && wake_.wait_until(lock, changed_ + std::chrono::milliseconds(debounce),
            [&] { return stopping_ || generation_ != generation; })) continue;
      const auto model = model_;
      const auto revision = revision_;
      const auto context = context_;
      const auto texts = texts_;
      lock.unlock();
      std::vector<double> result;
      bool failed = false;
      bool has_instance = false;
      try {
        auto& holder = SharedScorer();
        std::lock_guard<std::mutex> infer_lock(holder.infer_mutex);
        auto* s = holder.Ensure(model, revision);
        has_instance = (s != nullptr);
        if (!s) {
          failed = true;
        } else if (s->kv) {
          result = s->ScoreKv(context, texts);
        } else {
          for (const auto& text : texts) {
            { std::lock_guard<std::mutex> guard(mutex_);
              if (stopping_ || generation != generation_) break; }
            result.push_back(s->Score(text));
          }
        }
      } catch (const std::exception& error) {
        LOG(ERROR) << "T9 sentence scoring unavailable: " << error.what();
        SharedScorer().Reset();
        failed = true;
        result.clear();
      }
      lock.lock();
      processed = generation;
      if (generation == generation_) {
        loaded_ = has_instance && !failed;
        failed_ = failed;
        result_ = std::move(result);
        ready_ = !failed;
      }
    }
  }
  std::mutex mutex_;
  std::condition_variable wake_;
  bool stopping_ = false, ready_ = false, loaded_ = false, failed_ = false;
  uint64_t generation_ = 0;
  unsigned revision_ = 0;
  path model_;
  std::string context_;
  std::vector<std::string> texts_;
  std::vector<double> result_;
  std::chrono::steady_clock::time_point changed_;
  std::thread worker_;
};

std::unique_ptr<AsyncScorer> scorer;
bool grammar_loaded = false;
bool refining = false;
bool requested = false;
}  // namespace

bool T9SentenceModelAvailable(const std::string& model) {
  if (model.empty()) return false;
  try {
    return !ModelPathCache().Resolve(model).empty();
  } catch (...) {
    return false;
  }
}

bool T9RequestSentenceScores(const std::string& model, const std::string& left_context,
                             const std::vector<std::string>& texts, std::vector<double>* scores) {
  requested = false;
  if (model.empty() || texts.empty()) { T9CancelSentenceScores(); return false; }
  const bool is_kv = T9UsesKvScorer(model);
  size_t valid_count = 0;
  for (const auto& text : texts) {
    const auto count = utf8::distance(text.begin(), text.end());
    if (is_kv ? (count >= 4 && count <= 36) : (count >= 5 && count <= 24)) ++valid_count;
    else if (!is_kv) { T9CancelSentenceScores(); return false; }
  }
  if (valid_count < 2 && is_kv) { T9CancelSentenceScores(); return false; }
  try {
    const auto resolved = ModelPathCache().Resolve(model);
    if (resolved.empty() || is_kv != (resolved.stem().string() == "t9_rerank")) {
      T9CancelSentenceScores();
      return false;
    }
    if (!scorer) scorer = std::make_unique<AsyncScorer>();
    requested = true;
    return scorer->Request(resolved, left_context, texts, scores);
  } catch (const std::exception& error) {
    T9CancelSentenceScores();
    LOG(ERROR) << "T9 sentence worker unavailable: " << error.what();
    return false;
  }
}

bool T9ScoreSentencesSync(const std::string& model, const std::string& left_context,
                          const std::vector<std::string>& texts, std::vector<double>* scores) {
  if (model.empty() || texts.size() < 2 || !scores || !T9UsesKvScorer(model)) return false;
  try {
    const auto resolved = ModelPathCache().Resolve(model);
    if (resolved.empty() || resolved.stem().string() != "t9_rerank") return false;
    const auto revision = T9NgramModel::Generation();
    auto& holder = SharedScorer();
    std::lock_guard<std::mutex> infer_lock(holder.infer_mutex);
    auto* s = holder.Ensure(resolved, revision);
    if (!s || !s->kv) return false;
    *scores = s->ScoreKv(left_context, texts);
    return scores->size() == texts.size();
  } catch (const std::exception& error) {
    LOG(ERROR) << "T9 sync sentence scoring unavailable: " << error.what();
    return false;
  }
}

int T9SentenceRefinementState() { return !requested || !scorer ? 0 : scorer->State(); }
void T9CancelSentenceScores() { requested = false; if (scorer) scorer->Cancel(); }
bool T9RefiningSentences() { return refining; }
void T9SetRefiningSentences(bool active) { refining = active; }
void T9ReleaseSentenceScorer() {
  scorer.reset();
  SharedScorer().Reset();
  ModelPathCache().Reset();
  grammar_loaded = false;
  refining = false;
  requested = false;
}
void T9SetGrammarStatus(bool loaded) { grammar_loaded = loaded; }
bool T9SentenceScorerReady() { return (scorer && scorer->Loaded()) || SharedScorer().instance != nullptr; }
std::string T9ScoringStatus() {
  return std::string("grammar=") + (grammar_loaded ? "ready" : "unavailable") +
      ";sentence=" + (scorer ? scorer->Status() : (SharedScorer().instance ? "ready" : "not_requested"));
}
}  // namespace rime
#endif
