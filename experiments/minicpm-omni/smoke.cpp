#include "llama.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <vector>

// Standalone, short-lived process: never share native llama symbols with GenieX.
int main(int argc, char **argv) {
    llama_backend_init();
    struct Cleanup { ~Cleanup() { llama_backend_free(); } } cleanup;
    if (argc == 1) {
        std::printf("backend_init=ok; cpu-only; no-model smoke\n");
        return 0;
    }
    if (argc != 3 || (std::strcmp(argv[2], "0") && std::strcmp(argv[2], "16"))) {
        std::fprintf(stderr, "usage: %s [verified-model-path slot-bank(0|16)]\n", argv[0]);
        return 2;
    }
    auto params = llama_model_default_params();
    params.n_gpu_layers = 0;
    params.use_mmap = true;
    params.use_mlock = false;
    params.use_extra_bufts = false;
    params.moe_slot_bank = std::atoi(argv[2]);
    params.moe_expert_predictor = false;
    std::fprintf(stderr,"model_load_begin; bank=%d\n",params.moe_slot_bank);
    using Model = std::unique_ptr<llama_model, decltype(&llama_model_free)>;
    Model model(llama_model_load_from_file(argv[1], params), llama_model_free);
    if (!model) return 3;
    std::fprintf(stderr,"model_load_ok; params=%llu\n", (unsigned long long) llama_model_n_params(model.get()));
    const llama_vocab *vocab = llama_model_get_vocab(model.get());
    const char* prompt = "The capital of France is";
    int n = -llama_tokenize(vocab, prompt, std::strlen(prompt), nullptr, 0, true, true);
    if (n <= 0 || n > 128) return 4;
    std::vector<llama_token> tokens(n);
    if (llama_tokenize(vocab, prompt, std::strlen(prompt), tokens.data(), n, true, true) < 0) return 4;
    auto cp = llama_context_default_params();
    cp.n_ctx = 256; cp.n_batch = 128; cp.n_ubatch = 128; cp.n_threads = 4; cp.n_threads_batch = 4;
    cp.no_perf = false;
    using Context = std::unique_ptr<llama_context, decltype(&llama_free)>;
    Context ctx(llama_init_from_model(model.get(), cp),llama_free);
    if (!ctx) return 5;
    using Sampler = std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)>;
    Sampler smpl(llama_sampler_init_greedy(),llama_sampler_free);
    if (!smpl) return 6;
    llama_batch batch = llama_batch_get_one(tokens.data(), n);
    llama_token token;
    for (int i=0; i<16; ++i) {
        if (llama_decode(ctx.get(), batch) != 0) return 7;
        token = llama_sampler_sample(smpl.get(),ctx.get(),-1);
        if (llama_vocab_is_eog(vocab,token)) break;
        char buf[256];
        int size=llama_token_to_piece(vocab,token,buf,sizeof(buf),0,true);
        if(size<0) return 8;
        std::fwrite(buf,1,size,stdout); std::fflush(stdout);
        batch=llama_batch_get_one(&token,1);
    }
    std::puts("");
    llama_perf_context_print(ctx.get());
    std::fprintf(stderr,"generation_ok\n");
    return 0;
}
