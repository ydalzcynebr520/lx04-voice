#include "core.h"
#ifndef LX04_OFFLINE_TEST
#include "protocol.h"
#endif
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <mstcpip.h>
#include <bcrypt.h>
namespace lx {
namespace {
using Packet=std::array<unsigned char,38>;
std::array<unsigned char,32> tag(Packet const& packet,ULONG n){
    std::array<unsigned char,32> hash{};
    auto result=BCryptHash(BCRYPT_HMAC_SHA256_ALG_HANDLE,
#ifdef LX04_OFFLINE_TEST
                      nullptr,0,
#else
                      const_cast<PUCHAR>(controlKey),sizeof controlKey,
#endif
                      const_cast<PUCHAR>(packet.data()),n,hash.data(),(ULONG)hash.size());
    require(result>=0,L"无法验证 UDP 消息");return hash;
}
void sign(Packet& p){
    auto hash=tag(p,21);std::copy_n(hash.begin(),16,p.begin()+21);
}
bool verify(Packet const& request,Packet const& ack){
    if(ack[21]!=0 || ack[8]!=(request[8]|0x80))return false;
    auto hash=tag(ack,22);
    unsigned diff=0;
    for(int i=0;i<21;++i)if(i!=8)diff|=request[i]^ack[i];
    for(int i=0;i<16;++i)diff|=hash[i]^ack[22+i];
    return diff==0;
}
S ip(ULONG addr){
    IN_ADDR a{};a.s_addr=addr;wchar_t buf[48]{};
    return InetNtopW(AF_INET,&a,buf,48)?buf:L"";
}
std::set<ULONG> broadcasts(){
    std::set<ULONG> targets{INADDR_BROADCAST};
    ULONG n{};
    if(GetIpAddrTable(nullptr,&n,FALSE)==ERROR_INSUFFICIENT_BUFFER){
        std::vector<BYTE> buf(n);
        auto table=(MIB_IPADDRTABLE*)buf.data();
        if(!GetIpAddrTable(table,&n,FALSE)){
            for(DWORD i=0;i<table->dwNumEntries;i++){
                auto row=table->table[i];auto addr=ntohl(row.dwAddr);
                if(addr && (addr>>24)!=127 && (addr>>16)!=0xa9fe && row.dwMask && ntohl(row.dwMask)<0xfffffffe)
                    targets.insert(row.dwAddr|~row.dwMask);
            }
        }
    }
    return targets;
}
bool unicast(ULONG addr){
    auto first=ntohl(addr)>>24;
    return first && first!=127 && first<224;
}
bool acceptReply(ULONG& found,ULONG expected,ULONG addr,USHORT port,USHORT expectedPort){
    if(port!=expectedPort || !unicast(addr) || (expected && expected!=addr) || found==addr)return false;
    require(!found,L"检测到多台音箱应答，已取消切换。请仅保留一台在线后重试");
    found=addr;return true;
}
// A zero target is reserved for discovery. A control socket never enables broadcast.
ULONG exchangePacket(Context const& ctx,int action,ULONG target,std::set<ULONG> const& broadcasts,
                     int attempts,bool& sent){
    require(target?unicast(target)&&!broadcasts.contains(target):action==3,L"控制指令必须使用单播地址");
    ctx.test();
    Packet p{};memcpy(p.data(),"LX04MIC1",8);p[8]=BYTE(action);
    require(BCryptGenRandom(nullptr,p.data()+9,12,BCRYPT_USE_SYSTEM_PREFERRED_RNG)>=0,L"无法生成控制序列号");
    sign(p);
    SOCKET sock=socket(AF_INET,SOCK_DGRAM,IPPROTO_UDP);
    require(sock!=INVALID_SOCKET,L"无法创建 UDP 套接字");
    struct Close{SOCKET fd;~Close(){closesocket(fd);}} close{sock};
    u_long mode=1;
    require(!ioctlsocket(sock,FIONBIO,&mode),L"无法设置 UDP 非阻塞模式");
    BOOL yes=TRUE,no=FALSE;DWORD n{};
    if(!target)require(!setsockopt(sock,SOL_SOCKET,SO_BROADCAST,(char*)&yes,sizeof yes),L"无法启用广播");
    WSAIoctl(sock,_WSAIOW(IOC_VENDOR,12),&no,sizeof no,nullptr,0,&n,nullptr,nullptr);
    sockaddr_in remote{};remote.sin_family=AF_INET;remote.sin_port=htons((u_short)ctx.cfg.port);
    const auto targets=target?std::set<ULONG>{target}:broadcasts;
    ULONG found=0;
    for(int retry=0;retry<attempts && !found;++retry){
        ctx.test();
        bool delivered=false;
        for(auto addr:targets){
            ctx.test();
            remote.sin_addr.s_addr=addr;
            if(sendto(sock,(char*)p.data(),37,0,(sockaddr*)&remote,sizeof remote)==37)
                delivered=sent=true;
        }
        if(!delivered)continue;
        auto until=GetTickCount64()+450;
        while(GetTickCount64()<until){
            ctx.test();
            fd_set fds{};FD_SET(sock,&fds);timeval tv{0,45000};
            auto ready=select(0,&fds,nullptr,nullptr,&tv);
            require(ready!=SOCKET_ERROR,L"等待 UDP 应答失败");
            if(!ready)continue;
            sockaddr_in src{};int len=sizeof src; Packet ack{};
            if(recvfrom(sock,(char*)ack.data(),38,0,(sockaddr*)&src,&len)==38 && verify(p,ack) &&
                !broadcasts.contains(src.sin_addr.s_addr) &&
                acceptReply(found,target,src.sin_addr.s_addr,src.sin_port,remote.sin_port)){
                if(target)return found;
                until=GetTickCount64()+180;
            }
        }
    }
    return found;
}
struct Peer {
    ULONG learned{},pinned{};
    template<class Transfer> ULONG transact(int action,Transfer send,S const& confirmed={}){
        // Keep the same destination through timeout, cancellation and compensating OFF.
        bool ignored=false;
        ULONG addr=pinned?pinned:learned;
        if(action==3 || !pinned){
            if(addr)addr=send(3,addr,action==2?3:1,ignored);
            if(!addr && !pinned && !(action==2 && learned))addr=send(3,0,3,ignored);
            if(addr)learned=addr;
            if(action==3)return addr;
        }
        require(addr!=0,L"未收到目标音箱的认证 PING 应答，未发送开关指令");
        if(!confirmed.empty() && ip(addr)!=confirmed)
            fail(L"应答地址已变为 "+ip(addr)+L"，未发送开关指令，请核对后重新确认");
        if(action==2){
            require(send(2,addr,3,ignored)!=0,L"MIC_OFF 未确认 · "+ip(addr)+L"，请检查音箱状态");
            pinned=0;
            return addr;
        }
        bool sent=false;
        try{
            require(send(1,addr,3,sent)!=0,L"MIC_ON 未确认 · "+ip(addr));
            pinned=addr;
        }catch(...){
            if(!sent)throw;
            S error=errorText();pinned=addr;
            try{if(send(2,addr,3,ignored))pinned=0;}
            catch(...){/* Retain the original failure and keep OFF pinned for recovery. */}
            fail(error+(pinned?L" · 同地址 MIC_OFF 未确认，请手动关闭":L" · 已向同一音箱补发并确认 MIC_OFF"));
        }
        return addr;
    }
};
struct Peers {
    std::map<int,Peer> cache;
    Peer& atPort(int port){
        for(auto const& [other,peer]:cache)
            if(other!=port && peer.pinned)
                fail(L"请先关闭 "+ip(peer.pinned)+L":"+to_wstring(other)+L" 的麦克风并确认应答，再更换控制端口");
        return cache[port];
    }
};
std::mutex gate;
Peers peers;
ULONG cachedPeer(int port){
    auto name=port==38888?S(L"control-peer.txt"):L"control-peer-"+to_wstring(port)+L".txt";
    std::ifstream file(checked(bridgeDir(),name),std::ios::binary);char buf[64]{};
    if(file && !file.read(buf,sizeof buf) && file.eof() && !memchr(buf,0,(size_t)file.gcount())){
        IN_ADDR addr{};auto s=trim(decode({buf,(size_t)file.gcount()}));
        if(InetPtonW(AF_INET,s.c_str(),&addr)==1 && unicast(addr.s_addr))return addr.s_addr;
    }
    return 0;
}
}
void checkControlPort(int port){
    std::lock_guard lock(gate);
    peers.atPort(port);
}
Fields udp(Context const& ctx,int action,ControlTarget const& confirmed){
    require(action>=1 && action<=3,L"未知 UDP 动作");
    if(!confirmed.address.empty())require(confirmed.port==ctx.cfg.port,L"控制端口已改变，请重新确认");
    std::lock_guard lock(gate);
    ctx.test();
    auto& state=peers.atPort(ctx.cfg.port);
    auto targets=broadcasts();
    if(!state.learned)state.learned=cachedPeer(ctx.cfg.port);
    if(targets.contains(state.learned))state.learned=0;
    auto peer=state.transact(action,[&](int op,ULONG address,int retries,bool& sent){
        if(action==1 && op==2)return exchangePacket(Context{ctx.cfg},op,address,targets,retries,sent);
        return exchangePacket(ctx,op,address,targets,retries,sent);
    },confirmed.address);
    // Keep the pinned destination available for manual OFF even when PING times out.
    auto address=peer?peer:state.pinned;
    return {{L"udp",peer?L"已连接":L"未响应"},{L"peer",address?ip(address):L"无应答"},
            {L"port",to_wstring(ctx.cfg.port)}};
}
void protocolTests(){
    // Vectors from android/source/lx04-mic/test/.../SelfTest.java.
    Packet p{},ack{};
    auto parse=[](Packet& dest,char const* hex){
        for(size_t i=0;hex[i*2];i++){
            char b[]={hex[i*2],hex[i*2+1],0};dest[i]=(BYTE)strtoul(b,nullptr,16);
        }
    };
#ifdef LX04_OFFLINE_TEST
    parse(p,"4C5830344D49433101123456780011223344556677CCF4258949B84C8EDD7E28E02A91C62D");
    parse(ack,"4C5830344D4943318112345678001122334455667700009E3CE593DEADDF4FB813AAFC30B6A6");
#else
    parse(p,"4C5830344D494331011234567800112233445566779E3097483160C97D07F771AB7E998207");
    parse(ack,"4C5830344D4943318112345678001122334455667700770295F9D17E400A6BB3BF6C2BD70C09");
#endif
    Packet original=p;sign(p);require(original==p && verify(p,ack),L"UDP 协议向量校验失败");
    ack[32]^=1;require(!verify(p,ack),L"UDP 异常应答未被拒绝");
    ULONG a=htonl(0xc0000201),b=htonl(0xc0000202),found=0;
    require(!acceptReply(found,a,b,7,7)&&!acceptReply(found,a,a,8,7)&&
            !acceptReply(found,0,INADDR_BROADCAST,7,7)&&acceptReply(found,0,a,7,7)&&
            !acceptReply(found,0,a,7,7),L"UDP 来源检查失败");
    bool multiple=false;
    try{acceptReply(found,0,b,7,7);}catch(Failure const&){multiple=true;}
    require(multiple,L"UDP 多应答处理失败");
    Peer peer{b};
    std::vector<std::pair<int,ULONG>> trace;
    bool loseOn=false;
    auto wire=[&](int action,ULONG address,int,bool& sent)->ULONG{
        trace.emplace_back(action,address);sent=true;
        if(action==3)return address==b?0:a;
        return (action==1&&loseOn)?0:address;
    };
    bool changed=false;
    try{peer.transact(1,wire,ip(b));}catch(Failure const&){changed=true;}
    require(changed && peer.learned==a && !peer.pinned && trace==decltype(trace){{3,b},{3,0}},
            L"手动开启未核对重新发现的地址");
    peer.transact(1,wire,ip(a));peer.transact(2,wire,ip(a));
    decltype(trace) expected{{3,b},{3,0},{3,a},{1,a},{2,a}};
    require(trace==expected && !peer.pinned,L"UDP 地址切换或单播控制失败");
    trace.clear();loseOn=true;
    bool failed=false;
    try{peer.transact(1,wire);}catch(Failure const&){failed=true;}
    require(failed && !peer.pinned && trace==decltype(trace){{3,a},{1,a},{2,a}},L"UDP 丢失回执后未正确释放");
    bool retained=false;
    try{peer.transact(1,[](int op,ULONG addr,int,bool& sent){
        if(op==2)fail(L"fixture");
        sent=true;return op==1?0UL:addr;
    });}catch(Failure const& e){retained=e.message.find(L"MIC_OFF 未确认")!=S::npos;}
    require(retained&&peer.pinned==a,L"补偿异常丢失原地址或提示");
    trace.clear();peer=Peer{b};
    try{peer.transact(2,wire);}catch(Failure const&){}
    require(trace==decltype(trace){{3,b}},L"UDP 释放切换到其他设备");
    Peers ports;
    ports.atPort(38888).learned=a;ports.atPort(40001).learned=b;
    loseOn=false;trace.clear();
    ports.atPort(38888).transact(1,wire);
    auto blocked=[&]{
        try{ports.atPort(40001).transact(2,wire);}catch(Failure const&){return true;}
        return false;
    };
    require(blocked(),L"待释放时允许跨端口关闭");
    try{ports.atPort(38888).transact(2,[](int,ULONG,int,bool&){return 0UL;});}catch(Failure const&){}
    require(blocked(),L"关闭未确认时丢失旧端口");
    ports.atPort(38888).transact(2,wire);
    require(ports.atPort(40001).learned==b && trace==decltype(trace){{3,a},{1,a},{2,a}},
            L"原端点未正确释放");
}
}
