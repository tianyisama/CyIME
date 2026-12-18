#define NOMINMAX
// This library also contains Rime's sentence scorer. All C++ bindings must
// use the same automatic ORT API initialization, regardless of load order.
#include "Portable.h"
#include <onnxruntime_cxx_api.h>
#include "json.hpp"
#include <algorithm>
#include <array>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <map>
#include <memory>
#include <numeric>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

#include "CpuMemory.h"
using json=nlohmann::json;
using Path=std::filesystem::path;
static int Setting(const char* name,int fallback,int maximum){const char* value=std::getenv(name);if(!value)return fallback;try{return std::clamp(std::stoi(value),1,maximum);}catch(...){return fallback;}}
extern "C" void* nc_lm_create(const wchar_t*,int,wchar_t*,int);
extern "C" void nc_lm_destroy(void*);
extern "C" int nc_lm_supports(void*,const wchar_t*);
extern "C" int nc_lm_score(void*,const wchar_t*,const wchar_t*const*,int,int,int,float*,int,wchar_t*,int);

static std::wstring Wide(const std::string& text){return Utf16Wide(text);}
static std::string Utf8(const std::wstring& text){return Utf8Wide(text);}
static std::vector<std::string> Characters(const std::string& text){
 std::vector<std::string> out;for(size_t i=0;i<text.size();){unsigned char c=text[i];size_t n=c<0x80?1:(c&0xe0)==0xc0?2:(c&0xf0)==0xe0?3:(c&0xf8)==0xf0?4:0;
  if(!n||i+n>text.size())throw std::runtime_error("utf8");for(size_t j=1;j<n;++j)if((static_cast<unsigned char>(text[i+j])&0xc0)!=0x80)throw std::runtime_error("utf8");out.push_back(text.substr(i,n));i+=n;}return out;
}
static bool Han(const std::string& text){auto w=Wide(text);if(w.size()==1)return w[0]>=0x3400&&w[0]<=0x9fff;return w.size()==2&&w[0]>=0xd840&&w[0]<=0xd884;}
static json Read(const Path& file){std::ifstream input(file,std::ios::binary);if(!input)throw std::runtime_error("model file");return json::parse(input);}

class SmallModel {
 Ort::Session session_{nullptr};Ort::MemoryInfo memory_=Ort::MemoryInfo::CreateCpu(OrtArenaAllocator,OrtMemTypeDefault);
 json config_;std::unordered_map<std::string,int64_t> vocabulary_;std::vector<std::string> han_;
 std::vector<Ort::Value> cache_;std::vector<std::vector<int64_t>> prefixes_;std::vector<int64_t> context_;std::string current_;bool prepared_=false;
 int64_t layers_=0,heads_=0,width_=0,dimension_=0;
 template<class T>Ort::Value Tensor(std::vector<T>& values,const std::vector<int64_t>& shape){static T zero{};return Ort::Value::CreateTensor<T>(memory_,values.empty()?&zero:values.data(),values.size(),shape.data(),shape.size());}
 void Empty(){
  cache_.clear();std::vector<float> empty;cache_.push_back(Tensor(empty,{layers_,heads_,0,dimension_}));cache_.push_back(Tensor(empty,{layers_,heads_,0,dimension_}));cache_.push_back(Tensor(empty,{0,width_}));cache_.push_back(Tensor(empty,{0}));
 }
 std::vector<float> Run(std::vector<int64_t>& nodes,std::vector<int64_t>& positions,std::vector<uint8_t>& visible,
                        std::vector<int64_t>& candidates,std::vector<int64_t>& steps,std::vector<int64_t>& lengths,int64_t count,int64_t word_width,int64_t total){
  std::vector<Ort::Value> values;values.push_back(Tensor(nodes,{int64_t(nodes.size())}));values.push_back(Tensor(positions,{int64_t(positions.size())}));
  const int64_t mask_shape[]={int64_t(nodes.size()),total};static uint8_t zero=0;
  values.push_back(Ort::Value::CreateTensor(memory_,visible.empty()?&zero:visible.data(),visible.size(),mask_shape,2,ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL));
  values.push_back(Tensor(candidates,{count,word_width}));values.push_back(Tensor(steps,{count,word_width}));values.push_back(Tensor(lengths,{count}));
  const char* names[]={"cache_k","cache_v","cache_h","cache_z","nodes","positions","visible","candidates","steps","lengths"};
  const char* output_names[]={"scores","next_k","next_v","next_h","next_z"};
  std::array<const OrtValue*,10> inputs{};for(size_t i=0;i<4;++i)inputs[i]=cache_[i];for(size_t i=0;i<6;++i)inputs[i+4]=values[i];
  std::array<OrtValue*,5> outputs{};Ort::RunOptions options;cpu_memory::ConfigureRun(options);
  Ort::ThrowOnError(Ort::GetApi().Run(session_,options,names,inputs.data(),inputs.size(),output_names,outputs.size(),outputs.data()));
  Ort::Value scores(outputs[0]);const auto* data=scores.GetTensorData<float>();std::vector<float> result(data,data+count);
  cache_.clear();for(size_t i=1;i<outputs.size();++i)cache_.emplace_back(outputs[i]);return result;
 }
 std::vector<int64_t> Encode(const std::string& word)const{std::vector<int64_t> out;for(const auto& c:Characters(word)){auto it=vocabulary_.find(c);out.push_back(it==vocabulary_.end()?config_["unk"].get<int64_t>():it->second);}return out;}
 public:
 const std::vector<std::string>& HanWords()const{return han_;}
 bool Supports(const std::string& word)const{for(const auto& c:Characters(word))if(!vocabulary_.count(c))return false;return !word.empty();}
 explicit SmallModel(const Path& directory){
  config_=Read(directory/"model.json");auto vocab=Read(directory/"vocab.json");if(vocab.is_object())vocab=vocab.at("tokens");
  for(size_t i=0;i<vocab.size();++i){auto text=vocab[i].get<std::string>();vocabulary_[text]=int64_t(i);if(Characters(text).size()==1&&Han(text))han_.push_back(text);}
  layers_=config_["layers"];heads_=config_["heads"];width_=config_["width"];dimension_=config_["head_dim"];
  Ort::SessionOptions options;options.SetIntraOpNumThreads(Setting("CARET_LIGHT_THREADS",4,8));options.SetInterOpNumThreads(1);options.SetGraphOptimizationLevel(ORT_ENABLE_ALL);options.AddConfigEntry("session.intra_op.allow_spinning","0");
  cpu_memory::ConfigureSession(options);
  session_=Ort::Session(cpu_memory::Environment(),(directory/"lm_step.ort").c_str(),options);
 }
 void Prepare(const std::string& prefix){
  auto chars=Characters(prefix);size_t limit=config_["context_chars"].get<size_t>();std::string tail;for(size_t i=chars.size()>limit?chars.size()-limit:0;i<chars.size();++i)tail+=chars[i];
  if(prepared_&&tail==current_&&prefixes_.size()<512)return;
  prepared_=true;current_=tail;prefixes_.clear();context_=Encode(tail);context_.insert(context_.begin(),config_["bos"].get<int64_t>());Empty();
  auto nodes=context_;std::vector<int64_t> positions(nodes.size());std::iota(positions.begin(),positions.end(),0);
  std::vector<uint8_t> visible(nodes.size()*nodes.size());for(size_t i=0;i<nodes.size();++i)for(size_t j=0;j<=i;++j)visible[i*nodes.size()+j]=1;
  std::vector<int64_t> candidate{context_[0]},steps{0},lengths{1};Run(nodes,positions,visible,candidate,steps,lengths,1,1,int64_t(nodes.size()));
 }
 std::vector<float> Rank(const std::vector<std::string>& words){
  if(words.empty())return{};std::map<std::vector<int64_t>,int64_t> index;
  const size_t old=prefixes_.size();for(size_t i=0;i<old;++i)index[prefixes_[i]]=int64_t(context_.size()+i);
  std::vector<std::vector<int64_t>> bodies;size_t word_width=0;
  for(const auto& word:words){auto body=Encode(word);if(body.empty()||body.size()>32)throw std::runtime_error("candidate");word_width=std::max(word_width,body.size());std::vector<int64_t> prior;
   for(size_t i=0;i+1<body.size();++i){prior.push_back(body[i]);if(!index.count(prior)){index[prior]=int64_t(context_.size()+prefixes_.size());prefixes_.push_back(prior);}}bodies.push_back(std::move(body));}
  std::vector<int64_t> nodes,positions;for(size_t i=old;i<prefixes_.size();++i){nodes.push_back(prefixes_[i].back());positions.push_back(int64_t(context_.size()+prefixes_[i].size()-1));}
  size_t total=context_.size()+prefixes_.size();std::vector<uint8_t> visible(nodes.size()*total);
  for(size_t n=0;n<nodes.size();++n){const auto& current=prefixes_[old+n];for(size_t j=0;j<context_.size();++j)visible[n*total+j]=1;
   for(size_t j=0;j<prefixes_.size();++j){const auto& other=prefixes_[j];if(other.size()<=current.size()&&std::equal(other.begin(),other.end(),current.begin()))visible[n*total+context_.size()+j]=1;}}
  std::vector<int64_t> candidates(words.size()*word_width),steps(candidates.size()),lengths;
  for(size_t i=0;i<bodies.size();++i){const auto& body=bodies[i];lengths.push_back(int64_t(body.size()));std::vector<int64_t> prior;
   for(size_t j=0;j<body.size();++j){candidates[i*word_width+j]=body[j];steps[i*word_width+j]=j?index.at(prior):int64_t(context_.size()-1);prior.push_back(body[j]);}}
  return Run(nodes,positions,visible,candidates,steps,lengths,int64_t(words.size()),int64_t(word_width),int64_t(total));
 }
 json Predictions(){
  auto scores=Rank(han_);std::vector<size_t> order(scores.size());std::iota(order.begin(),order.end(),0);size_t count=std::min<size_t>(256,order.size());
  std::partial_sort(order.begin(),order.begin()+count,order.end(),[&](size_t a,size_t b){return scores[a]>scores[b];});
  json out=json::array();for(size_t i=0;i<count;++i)out.push_back({{"text",han_[order[i]]},{"score",scores[order[i]]}});return out;
 }
};

class StandardModel {
 void* handle_=nullptr;
 public:
 explicit StandardModel(const Path& directory){wchar_t error[2048]{};handle_=nc_lm_create(Wide(directory.string()).c_str(),Setting("CARET_STANDARD_THREADS",4,8),error,2048);if(!handle_)throw std::runtime_error("standard model: "+Utf8(std::wstring(error)));}
 ~StandardModel(){if(handle_)nc_lm_destroy(handle_);}
 bool Supports(const std::string& word)const{return nc_lm_supports(handle_,Wide(word).c_str())==1;}
 std::vector<float> Rank(const std::string& prefix,const std::vector<std::string>& words){
  std::vector<std::wstring> wide;for(const auto& word:words)wide.push_back(Wide(word));std::vector<const wchar_t*> pointers;for(const auto& word:wide)pointers.push_back(word.c_str());
  std::vector<float> scores(words.size());wchar_t error[2048]{};auto before=Wide(prefix);
  const size_t batch=Setting("CARET_STANDARD_BATCH",96,96);
  for(size_t offset=0;offset<words.size();){size_t wanted=0,nodes=0;while(offset+wanted<words.size()&&wanted<batch){size_t added=wide[offset+wanted].size();if(wanted&&nodes+added>800)break;nodes+=added;++wanted;}
   int count=nc_lm_score(handle_,before.c_str(),pointers.data()+offset,int(wanted),int(wanted),1024,scores.data()+offset,1500,error,2048);if(count!=int(wanted))throw std::runtime_error("standard scoring");offset+=wanted;}
  for(size_t i=0;i<words.size();++i)scores[i]/=float(Characters(words[i]).size());return scores;
 }
#ifdef CARET_MODEL_PROBE
 json DeadlineProbe(const std::string& prefix,const std::vector<std::string>& words){
  auto baseline=Rank(prefix,words);std::vector<std::wstring> wide;for(const auto& word:words)wide.push_back(Wide(word));
  std::vector<const wchar_t*> pointers;for(const auto& word:wide)pointers.push_back(word.c_str());
  std::vector<float> values(words.size());int cancelled=0;double maximum=0;
  for(int i=0;i<5;++i){
   auto different=Wide(prefix+words.at(i%words.size()));wchar_t error[2048]{};
   auto count=nc_lm_score(handle_,different.c_str(),pointers.data(),int(words.size()),int(words.size()),1024,values.data(),1,error,2048);
   if(count!=int(words.size()))++cancelled;
   auto recovered=Rank(prefix,words);for(size_t n=0;n<baseline.size();++n)maximum=std::max(maximum,double(std::abs(baseline[n]-recovered[n])));
  }
  return {{"forced_timeouts",cancelled},{"recovery_max_delta",maximum},{"passed",cancelled>0&&maximum<1e-5}};
 }
#endif
};

struct CaretScorer {
 SmallModel light;std::unique_ptr<StandardModel> standard;std::string response;
 std::vector<std::string> nextWords;std::vector<size_t> nextPositions;
 CaretScorer(const Path& small,const Path& full):light(small){if(!full.empty())standard=std::make_unique<StandardModel>(full);
  const auto& words=light.HanWords();for(size_t i=0;i<words.size();++i)if(!standard||standard->Supports(words[i])){nextWords.push_back(words[i]);nextPositions.push_back(i);}}
 json Next(const std::string& prefix){
  const auto& words=light.HanWords();auto scores=light.Rank(words);
  if(standard){auto full=standard->Rank(prefix,nextWords);std::vector<float> combined(scores.size(),-1e30f);
   for(size_t i=0;i<nextPositions.size();++i){const auto at=nextPositions[i];combined[at]=.2f*scores[at]+.8f*full[i];}scores.swap(combined);}
  std::vector<size_t> order(scores.size());std::iota(order.begin(),order.end(),0);const size_t count=std::min<size_t>(256,order.size());
  std::partial_sort(order.begin(),order.begin()+count,order.end(),[&](size_t a,size_t b){return scores[a]>scores[b];});
  json predictions=json::array(),characters=json::object();
  for(size_t i=0;i<words.size();++i)characters[words[i]]=scores[i];
  for(size_t i=0;i<count;++i)if(scores[order[i]]>-1e20f)predictions.push_back({{"text",words[order[i]]},{"score",scores[order[i]]}});
  return {{"predictions",predictions},{"character_scores",characters}};
 }
 json Request(const json& request){
  auto prefix=request.value("prefix",std::string());if(prefix.size()>2048)throw std::runtime_error("prefix");
  auto words=request.value("candidates",std::vector<std::string>{});if(words.size()>96)throw std::runtime_error("count");
  using Clock=std::chrono::steady_clock;auto now=Clock::now();json timing;
  auto mark=[&](const char* name){auto end=Clock::now();timing[name]=std::chrono::duration<double,std::milli>(end-now).count();now=end;};
  light.Prepare(prefix);mark("prepare");
#ifdef CARET_MODEL_PROBE
  if(request.value("test_deadline",false)){if(!standard||words.empty())throw std::runtime_error("deadline probe requires standard model and candidates");return standard->DeadlineProbe(prefix,words);}
#endif
  if(words.empty()){auto reply=Next(prefix);mark("predict");reply["scores"]=json::array();reply["partial"]=false;reply["timing_ms"]=timing;return reply;}
  std::vector<std::string> supported;std::vector<size_t> positions;std::vector<float> scores(words.size(),-1e30f);
  for(size_t i=0;i<words.size();++i)if(light.Supports(words[i])&&(!standard||standard->Supports(words[i]))){supported.push_back(words[i]);positions.push_back(i);}
  auto values=light.Rank(supported);mark("light");if(standard&&!supported.empty()){auto other=standard->Rank(prefix,supported);for(size_t i=0;i<values.size();++i)values[i]=.2f*values[i]+.8f*other[i];}mark("standard");
  for(size_t i=0;i<positions.size();++i)scores[positions[i]]=values[i];
  json out=json::array();for(size_t i=0;i<words.size();++i)out.push_back({{"text",words[i]},{"score",scores[i]}});
  json reply={{"scores",out},{"partial",false}};if(request.value("predict",false)){auto next=Next(prefix);reply["predictions"]=std::move(next["predictions"]);reply["character_scores"]=std::move(next["character_scores"]);}mark("predict");reply["timing_ms"]=timing;return reply;
 }
};
extern "C" void* caret_model_create(const char* small,const char* full){
 cpu_memory::Initialize(full&&*full);
 try{return new CaretScorer(Path(small),full&&*full?Path(full):Path());}catch(...){cpu_memory::Release();throw;}
}
extern "C" const char* caret_model_request(void* handle,const char* body){
 auto& model=*static_cast<CaretScorer*>(handle);
 try{model.response=model.Request(json::parse(body)).dump();}catch(const std::exception& e){model.response=json({{"error",e.what()}}).dump();}return model.response.c_str();
}
extern "C" void caret_model_destroy(void* handle){if(handle){delete static_cast<CaretScorer*>(handle);cpu_memory::Release();}}
#ifdef CARET_MODEL_PROBE
int main(int argc,char** argv){
 if(argc!=3)return 2;
 try{
  auto* model=caret_model_create(argv[1],std::string(argv[2])=="-"?"":argv[2]);
  auto result=caret_model_request(model,R"({"prefix":"本地输入测试","candidates":["文字","候选"]})");
  if(json::parse(result).contains("error"))throw std::runtime_error(result);
  std::cout<<json({{"ready",true},{"pid",getpid()},{"backend",std::string(argv[2])=="-"?"small":"standard"}}).dump()<<std::endl;
  std::string line;while(std::getline(std::cin,line)){if(line.size()>65536)break;auto start=std::chrono::steady_clock::now();auto raw=caret_model_request(model,line.c_str());auto elapsed=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();auto reply=json::parse(raw);reply["model_ms"]=elapsed;std::cout<<reply.dump()<<std::endl;}
  caret_model_destroy(model);return 0;
 }catch(const std::exception& e){std::cerr<<e.what()<<std::endl;return 1;}
}
#endif
