#include "llama.h"
#include "chat.h"
#include "worker_protocol.h"
#include <chrono>
#include <cstring>
#include <iostream>
#include <memory>
#include <vector>
#include <algorithm>
#include <sys/stat.h>
using Clock=std::chrono::steady_clock;
static long long elapsed(Clock::time_point t) { return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now()-t).count(); }
static bool arg_number(const char* x,unsigned &n,unsigned max) { return lcw::number(x,n,max); }
using Model=std::unique_ptr<llama_model,decltype(&llama_model_free)>;
using Context=std::unique_ptr<llama_context,decltype(&llama_free)>;
using Sampler=std::unique_ptr<llama_sampler,decltype(&llama_sampler_free)>;

// Model and bank selected exclusively through trusted launch arguments. No path or tool commands in stdin.
int main(int argc,char **argv) {
    llama_backend_init(); struct Cleanup { ~Cleanup(){ llama_backend_free(); } } cleanup;
    if(argc==2 && !std::strcmp(argv[1],"--probe")) {
        constexpr const char *test_template="{% for message in messages %}{{message.role}}:{{message.content}}\n{% endfor %}{% if add_generation_prompt %}assistant:{% endif %}";
        if(!common_chat_verify_template(test_template,true)){lcw::response(std::cout,"error","probe_template_failed","");return 4;}
        lcw::response(std::cout,"ok","probe","cpu-only backend init; fixed Jinja smoke ok"); return 0;
    }
    unsigned bank=0, context=0, threads=0;
    const bool qwen4b=argc==6 && !std::strcmp(argv[1],"--serve-qwen4b");
    if(argc!=6 || (!qwen4b && std::strcmp(argv[1],"--serve")) || !arg_number(argv[3],bank,16) || (bank!=0 && bank!=16) || (qwen4b && bank!=0) ||
       !arg_number(argv[4],context,4096) || context<256 || (bank && context>512) || (qwen4b && context!=2048) ||
       !arg_number(argv[5],threads,8) || threads==0 || (qwen4b && threads!=4)) { lcw::response(std::cout,"error","bad_args",""); return 2; }
    struct stat st{};
    // Defense in depth: host validates immutable model SHA256 and length before launching.
    // Exact sizes prevent accidental 15B mmap or loading an arbitrary large file.
    const long long expected_size=qwen4b ? 1886997600LL : (bank ? 6819610624LL : 1561318368LL);
    const char* slash=std::strrchr(argv[2],'/');
    const char* name=slash ? slash+1 : argv[2];
    if((qwen4b && std::strcmp(name,"Qwen3-4B-Instruct-2507-Q3_K_S.gguf")) || lstat(argv[2],&st)!=0||!S_ISREG(st.st_mode)||st.st_size!=expected_size){
        lcw::response(std::cout,"error","unexpected_model_file","");return 2;
    }
    auto mp=llama_model_default_params(); mp.n_gpu_layers=0; mp.use_mmap=true; mp.use_mlock=false;
    mp.use_extra_bufts=false; mp.moe_slot_bank=bank; mp.moe_expert_predictor=false;
    const auto loading=Clock::now();
    Model model(llama_model_load_from_file(argv[2],mp),llama_model_free); const auto load_ms=elapsed(loading);
    if(!model){lcw::response(std::cout,"error","model_load_failed","",load_ms); return 3;}
    common_chat_templates_ptr templates;
    try {
        if(!llama_model_chat_template(model.get(),nullptr)){lcw::response(std::cout,"error","missing_model_template","",load_ms);return 4;}
        templates=common_chat_templates_init(model.get(),"");
    } catch(const std::exception &){lcw::response(std::cout,"error","template_init_failed","",load_ms);return 4;}
    if(!templates) {lcw::response(std::cout,"error","template_init_failed","",load_ms);return 4;}
    lcw::response(std::cout,"ok","ready","cpu-only",load_ms);
    const auto* vocab=llama_model_get_vocab(model.get());
    for (;;) {
        lcw::Request req; auto read=lcw::request(std::cin,req);
        if(read==lcw::Read::eof) return 0;
        if(read==lcw::Read::invalid) {lcw::response(std::cout,"error","bad_frame","");return 5;}
        auto start=Clock::now(); long long ttft=-1; unsigned in=0,out=0;
        auto fail=[&](const char* reason) {lcw::response(std::cout,"error",reason,"",load_ms,elapsed(start),ttft,in,out);};
        try {
            common_chat_templates_inputs input; input.use_jinja=true; input.add_generation_prompt=true; input.enable_thinking=false; input.force_pure_content=true;
            const unsigned cap=bank?256:512;
            if(req.max_tokens>cap || req.max_tokens>=context){fail("output_limit");continue;}
            for(const auto&m:req.messages){common_chat_msg v;v.role=m.role;v.content=m.content;input.messages.push_back(std::move(v));}
            // No tool defs passed to model or executable; chat template comes from verified GGUF.
            const auto formatted=common_chat_templates_apply(templates.get(),input);
            if(formatted.prompt.empty() || formatted.prompt.size()>lcw::MAX_BYTES*2){fail("template_output_limit");continue;}
            int n=-llama_tokenize(vocab,formatted.prompt.data(),formatted.prompt.size(),nullptr,0,false,true);
            if(n<=0 || unsigned(n)+req.max_tokens>context){fail("context_limit");continue;}
            std::vector<llama_token> ids(n); if(llama_tokenize(vocab,formatted.prompt.data(),formatted.prompt.size(),ids.data(),n,false,true)!=n){fail("tokenize_failed");continue;} in=n;
            auto cp=llama_context_default_params(); cp.n_ctx=context;cp.n_batch=128;cp.n_ubatch=128;cp.n_threads=threads;cp.n_threads_batch=threads; cp.no_perf=false;
            Context ctx(llama_init_from_model(model.get(),cp),llama_free); if(!ctx){fail("context_create_failed");continue;}
            Sampler sampler(llama_sampler_init_greedy(),llama_sampler_free); if(!sampler){fail("sampler_failed");continue;}
            bool good=true;
            for(int i=0;i<n;i+=128){ auto batch=llama_batch_get_one(ids.data()+i,std::min(128,n-i)); if(llama_decode(ctx.get(),batch)!=0){good=false;break;} }
            if(!good){fail("prefill_failed");continue;}
            std::string answer; const char* stop="token_limit";
            for(unsigned k=0;k<req.max_tokens;k++){
                llama_token token=llama_sampler_sample(sampler.get(),ctx.get(),-1);
                if(llama_vocab_is_eog(vocab,token)){stop="eos";break;}
                char piece[512]; int size=llama_token_to_piece(vocab,token,piece,sizeof(piece),0,false);
                if(size<0){good=false;break;}
                if(answer.size()+size>lcw::MAX_OUTPUT){stop="byte_limit";break;}
                answer.append(piece,size);out++;if(ttft<0)ttft=elapsed(start);
                bool found=false;for(const auto& tag:formatted.additional_stops){if(!tag.empty()){auto pos=answer.find(tag);if(pos!=std::string::npos){answer.resize(pos);found=true;break;}}}
                if(found){stop="template_stop";break;}
                if(k+1<req.max_tokens && llama_decode(ctx.get(),llama_batch_get_one(&token,1))!=0){good=false;break;}
            }
            if(!good){fail("decode_failed");continue;}
            lcw::response(std::cout,"ok",stop,answer,load_ms,elapsed(start),ttft,in,out);
        } catch(const std::exception &){fail("inference_exception");}
    }
}
