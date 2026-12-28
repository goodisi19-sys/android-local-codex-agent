#include "worker_protocol.h"
#include <cassert>
#include <sstream>
int main(){
 using namespace lcw;
 Request r; std::stringstream in("LCW1\n2\n32\nsystem\n3\nabc\nuser\n5\nhello\nLCW1\n1\n2\nuser\n5\na\nbcd\n");
 assert(request(in,r)==Read::ok&&r.max_tokens==32&&r.messages[1].content=="hello");
 assert(request(in,r)==Read::ok&&r.messages[0].content=="a\nbcd");
 assert(request(in,r)==Read::eof);
 auto bad=[](const std::string&s){Request r;std::stringstream i(s);assert(request(i,r)==Read::invalid);};
 bad("LCW1\n33\n1\n");bad("LCW1\n1\n513\n");bad("LCW1\n1\n1\ncommand\n1\nx\n");
 bad("LCW1\n1\n1\nuser\n16385\n");bad("LCW1\n1\n1\nuser\n2\nx\n");
 bad("LCW1\n1\n1\nassistant\n1\nx\n");bad("LCW1\n1\n1\nuser\n1\nxx\n");bad(std::string(1000,'x')+"\n");
 std::string nul="LCW1\n1\n1\nuser\n1\n";nul+='\0';nul+='\n';bad(nul);
 bad("LCW1\n1\n1\nuser\n2\n\xc0\x80\n");
 assert(valid_utf8("Привет 😎"));
 assert(!valid_utf8("\xed\xa0\x80"));
 std::ostringstream out; response(out,"ok","eos","a\nb",1,2,3,4,5);
 assert(out.str()=="LCW1\nok\neos\n1\n2\n3\n4\n5\n3\na\nb\n");
}
