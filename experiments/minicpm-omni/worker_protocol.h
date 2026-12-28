#pragma once
#include <cstddef>
#include <istream>
#include <ostream>
#include <string>
#include <vector>
namespace lcw {
constexpr size_t MAX_MESSAGES=32, MAX_CONTENT=16384, MAX_BYTES=65536, MAX_TOKENS=512, MAX_OUTPUT=65536;
struct Message { std::string role, content; };
struct Request { unsigned max_tokens=0; std::vector<Message> messages; };
enum class Read { ok, eof, invalid };
inline bool line(std::istream &in, std::string &out, size_t cap=64) {
    out.clear(); char c=0;
    while (in.get(c)) { if(c=='\n') return true; if(out.size()==cap || c=='\0' || c=='\r') return false; out+=c; }
    return false;
}
inline bool number(const std::string &s, unsigned &n, unsigned max) {
    if(s.empty() || s.size()>7) return false;
    n=0;
    for(char c:s) { if(c<'0'||c>'9') return false; n=n*10+unsigned(c-'0'); if(n>max) return false; }
    return true;
}
inline bool valid_utf8(const std::string &text) {
    size_t i=0;
    while(i<text.size()) {
        unsigned char c=text[i++]; unsigned n=0, cp=0, min=0;
        if(c==0) return false;
        if(c<0x80) continue;
        if(c>=0xc2&&c<=0xdf){n=1;cp=c&0x1f;min=0x80;}
        else if(c>=0xe0&&c<=0xef){n=2;cp=c&0x0f;min=0x800;}
        else if(c>=0xf0&&c<=0xf4){n=3;cp=c&0x07;min=0x10000;}
        else return false;
        if(i+n>text.size()) return false;
        for(unsigned j=0;j<n;++j){unsigned char t=text[i++];if((t&0xc0)!=0x80)return false;cp=(cp<<6)|(t&0x3f);}
        if(cp<min||cp>0x10ffff||(cp>=0xd800&&cp<=0xdfff))return false;
    }
    return true;
}
inline Read request(std::istream &in, Request &r) {
    r={}; if(in.peek()==std::char_traits<char>::eof()) return Read::eof;
    std::string s; unsigned count=0;
    if(!line(in,s)||s!="LCW1"||!line(in,s)||!number(s,count,MAX_MESSAGES)||count==0||
       !line(in,s)||!number(s,r.max_tokens,MAX_TOKENS)||r.max_tokens==0) return Read::invalid;
    size_t total=0;
    for(unsigned i=0;i<count;++i) {
        std::string role; unsigned bytes=0;
        if(!line(in,role)|| (role!="user"&&role!="assistant"&&role!="system") || (role=="system"&&i!=0) ||
           !line(in,s)||!number(s,bytes,MAX_CONTENT)||bytes==0||total+bytes>MAX_BYTES) return Read::invalid;
        std::string content(bytes,'\0');
        if(!in.read(content.data(),bytes)||!valid_utf8(content)||in.get()!='\n') return Read::invalid;
        total+=bytes; r.messages.push_back({std::move(role),std::move(content)});
    }
    if(r.messages.back().role!="user") return Read::invalid;
    return Read::ok;
}
// All stdout is framed, including errors. Timing integers in milliseconds; -1=not available.
inline void response(std::ostream &o,const char* status,const char* reason,const std::string &payload,
                     long long load_ms=-1,long long wall_ms=-1,long long ttft_ms=-1,
                     unsigned input=0,unsigned output=0) {
    o<<"LCW1\n"<<status<<'\n'<<reason<<'\n'<<load_ms<<'\n'<<wall_ms<<'\n'<<ttft_ms<<'\n'<<input<<'\n'<<output<<'\n'<<payload.size()<<'\n';
    o.write(payload.data(),static_cast<std::streamsize>(payload.size())); o<<'\n'; o.flush();
}
}
