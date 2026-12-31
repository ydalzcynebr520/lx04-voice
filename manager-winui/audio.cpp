#include "core.h"
#include <ws2bth.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <audiopolicy.h>
#include <functiondiscoverykeys_devpkey.h>
#include <deque>
#include <ctime>
namespace lx {
namespace {
using winrt::com_ptr;
using winrt::check_hresult;
using Block=std::array<short,640>;
struct Decoder {
    int pred=0,index=0;
    Block decode(BYTE const* data){
        static constexpr int steps[]={7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,
            60,66,73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,
            544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,
            3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,
            15289,16818,18500,20350,22385,24623,27086,29794,32767};
        static constexpr int change[]={-1,-1,-1,-1,2,4,6,8};
        Block block{};
        for(int i=0;i<640;i++){
            int code=i%2 ? data[i/2]&15 : data[i/2]>>4;
            int step=steps[index],delta=(step>>3)+((code&4)?step:0)+((code&2)?step>>1:0)+((code&1)?step>>2:0);
            pred=std::clamp(pred+((code&8)?-delta:delta),-32768,32767);
            index=std::clamp(index+change[code&7],0,88);
            block[i]=(short)pred;
        }
        return block;
    }
};
BTH_ADDR speaker(){
    constexpr auto paired=LR"(SYSTEM\CurrentControlSet\Services\BTHPORT\Parameters\Devices)";
    HKEY h{};
    auto open=RegOpenKeyExW(HKEY_LOCAL_MACHINE,paired,0,KEY_READ,&h);
    if(open==ERROR_FILE_NOT_FOUND)return 0;
    require(open==ERROR_SUCCESS,L"无法读取蓝牙配对信息");
    struct Close{HKEY key; ~Close(){RegCloseKey(key);}} closer{h};
    BTH_ADDR found=0;
    for(DWORD i=0;;i++){
        wchar_t name[256]{};DWORD size=256;
        auto status=RegEnumKeyExW(h,i,name,&size,nullptr,nullptr,nullptr,nullptr);
        if(status==ERROR_NO_MORE_ITEMS)break;
        require(status==ERROR_SUCCESS,L"无法枚举已配对蓝牙设备");
        wchar_t value[512]{};DWORD bytes=sizeof(value)-2,type=0;
        if(size==12 && wcsspn(name,L"abcdefABCDEF0123456789")==12 &&
           RegGetValueW(h,name,L"Name",RRF_RT_REG_BINARY|RRF_RT_REG_SZ,&type,value,&bytes)==ERROR_SUCCESS){
            auto label=type==REG_SZ?S(value):decode(reinterpret_cast<char const*>(value));
            if(label.starts_with(L"小爱触屏音箱")){
                require(!found,L"发现多台已配对的小爱触屏音箱，无法唯一选择蓝牙设备");
                found=wcstoull(name,nullptr,16);
            }
        }
    }
    return found;
}
S endpointName(IMMDevice* device){
    com_ptr<IPropertyStore> props;
    check_hresult(device->OpenPropertyStore(STGM_READ,props.put()));
    PROPVARIANT pv{};check_hresult(props->GetValue(PKEY_Device_FriendlyName,&pv));
    S result=pv.vt==VT_LPWSTR?pv.pwszVal:L"未知端点";
    PropVariantClear(&pv);return result;
}
bool occupied(IMMDevice* device){
    com_ptr<IAudioSessionManager2> manager;com_ptr<IAudioSessionEnumerator> sessions;
    check_hresult(device->Activate(__uuidof(IAudioSessionManager2),CLSCTX_ALL,nullptr,manager.put_void()));
    check_hresult(manager->GetSessionEnumerator(sessions.put()));
    int n=0;check_hresult(sessions->GetCount(&n));
    for(int i=0;i<n;i++){
        com_ptr<IAudioSessionControl> session;AudioSessionState state{};
        check_hresult(sessions->GetSession(i,session.put()));
        check_hresult(session->GetState(&state));
        if(state!=AudioSessionStateActive)continue;
        auto control=session.as<IAudioSessionControl2>();
        DWORD pid{};
        auto system=control->IsSystemSoundsSession();check_hresult(system);
        if(system!=S_FALSE)continue;
        check_hresult(control->GetProcessId(&pid));
        if(pid && pid!=GetCurrentProcessId())return true;
    }
    return false;
}
struct Audio {
    com_ptr<IMMDevice> sink;
    Fields inspect(bool test=false){
        auto dev=winrt::create_instance<IMMDeviceEnumerator>(__uuidof(MMDeviceEnumerator),CLSCTX_ALL);
        S record=L"无默认设备";int inputs=0,outputs=0;
        for(auto flow:{eCapture,eRender}){
            com_ptr<IMMDeviceCollection> devices;
            check_hresult(dev->EnumAudioEndpoints(flow,DEVICE_STATE_ACTIVE,devices.put()));
            UINT count=0;check_hresult(devices->GetCount(&count));
            for(UINT i=0;i<count;i++){
                com_ptr<IMMDevice> item;
                if(FAILED(devices->Item(i,item.put())))continue;
                S name=endpointName(item.get());
                if(flow==eRender && name.starts_with(L"CABLE Input")){sink=item;++inputs;}
                if(flow==eCapture && name.starts_with(L"CABLE Output"))++outputs;
            }
        }
        if(test){require(inputs==1,L"请检查 VB-CABLE，需有一个可用的 CABLE Input");return {};}
        bool busy=false,incomplete=false;
        std::set<S> seen;
        for(auto role:{eConsole,eMultimedia,eCommunications}){
            com_ptr<IMMDevice> d;
            auto hr=dev->GetDefaultAudioEndpoint(eCapture,role,d.put());
            if(hr==HRESULT_FROM_WIN32(ERROR_NOT_FOUND))continue;
            try{
                check_hresult(hr);
                PWSTR id{};check_hresult(d->GetId(&id));
                std::unique_ptr<wchar_t,decltype(&CoTaskMemFree)> cleanup(id,CoTaskMemFree);
                if(!seen.insert(id).second)continue;
                if(seen.size()==1)record=endpointName(d.get());
                if(!busy)busy=occupied(d.get());
            }catch(...){incomplete=true;}
        }
        S bluetooth;
        try{bluetooth=speaker()?L"已配对":L"未配对";}catch(...){bluetooth=errorText();}
        S cable=inputs>1||outputs>1?L"检测到多个端点":!inputs&&!outputs?L"未检测到":
            !inputs?L"缺少 Input":!outputs?L"缺少 Output":L"就绪";
        return {{L"default",record},{L"busy",busy?L"占用中":incomplete||seen.empty()?L"未知":L"空闲"},
                {L"cable",cable},{L"bluetooth",bluetooth}};
    }
};
struct Link {
    SOCKET fd=INVALID_SOCKET;
    ~Link(){if(fd!=INVALID_SOCKET)closesocket(fd);}
    void open(Context const& ctx,BTH_ADDR address){
        fd=socket(AF_BTH,SOCK_STREAM,BTHPROTO_RFCOMM);
        require(fd!=INVALID_SOCKET,L"蓝牙接口不可用");
        u_long flag=1;require(!ioctlsocket(fd,FIONBIO,&flag),L"无法设置非阻塞蓝牙模式");
        SOCKADDR_BTH target{};target.addressFamily=AF_BTH;target.btAddr=address;target.port=22;
        if(connect(fd,(sockaddr*)&target,sizeof target)){
            require(WSAGetLastError()==WSAEWOULDBLOCK,L"蓝牙连接失败");
            auto until=GetTickCount64()+10000;
            for(;;){
                ctx.test();require(GetTickCount64()<until,L"蓝牙连接超时");
                fd_set ready{},bad{};FD_SET(fd,&ready);FD_SET(fd,&bad);timeval timeout{0,80000};
                auto n=select(0,nullptr,&ready,&bad,&timeout);
                require(n!=SOCKET_ERROR && !FD_ISSET(fd,&bad),L"RFCOMM 通道 22 不可用");
                if(n>0)break;
            }
        }
        auto stamp=htonll((uint64_t)std::time(nullptr));
        require(send(fd,(char*)&stamp,8,0)==8,L"发送蓝牙时间戳失败");
    }
};
S stream(Context const& ctx,int seconds,IMMDevice* sink,BTH_ADDR speakerAddr){
    Link link;link.open(ctx,speakerAddr);
    com_ptr<IAudioClient> client;com_ptr<IAudioRenderClient> render;
    check_hresult(sink->Activate(__uuidof(IAudioClient),CLSCTX_ALL,nullptr,client.put_void()));
    WAVEFORMATEX fmt{WAVE_FORMAT_PCM,1,16000,32000,2,16,0};
    check_hresult(client->Initialize(AUDCLNT_SHAREMODE_SHARED,AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM |
        AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,1200000,0,&fmt,nullptr));
    UINT32 capacity=0;check_hresult(client->GetBufferSize(&capacity));require(capacity>=640,L"WASAPI 缓冲不足");
    check_hresult(client->GetService(__uuidof(IAudioRenderClient),render.put_void()));
    check_hresult(client->Start());
    Decoder codec;std::deque<Block> queue;
    bool playing=false;int peak=0,drops=0,count=0;
    BYTE data[4416];int used=0;
    auto start=GetTickCount64(),last=start,lastWrite=start,gap=0ULL,next=start;
    while(GetTickCount64()-start<(ULONGLONG)seconds*1000){
        ctx.test();
        auto now=GetTickCount64();
        require(now-last<5000,L"蓝牙音频停顿超过 5 秒");
        require(now-lastWrite<3000,L"CABLE Input 输出超时");
        int n=recv(link.fd,(char*)data+used,4096,0);
        require(n>0 || (n==SOCKET_ERROR&&WSAGetLastError()==WSAEWOULDBLOCK),L"蓝牙音频已断开");
        if(n>0)used+=n;
        while(used>=320){
            if(count)gap=std::max(gap,now-last);last=now;count++;
            auto block=codec.decode(data);
            for(int x:block)peak=std::max(peak,std::abs(x));
            if(queue.size()==10){queue.pop_front();++drops;}
            queue.push_back(block);used-=320;memmove(data,data+320,used);
        }
        if(now>=next){ctx.progress(L"蓝牙采集   "+to_wstring((now-start)/1000)+L" / "+to_wstring(seconds)+L" 秒   ·   峰值 "+to_wstring(peak));next=now+1000;}
        UINT32 pending=0;check_hresult(client->GetCurrentPadding(&pending));
        if(pending<640 && pending+640<=capacity){
            if(queue.size()>=3)playing=true;
            BYTE* dst{};check_hresult(render->GetBuffer(640,&dst));
            if(playing&&!queue.empty()){memcpy(dst,queue.front().data(),1280);queue.pop_front();}
            else{if(playing)drops++;playing=false;memset(dst,0,1280);}
            check_hresult(render->ReleaseBuffer(640,0));lastWrite=now;
        }
        Sleep(5);
    }
    client->Stop();
    require(count>50,L"采集不足 2 秒");require(peak>20,L"采集到静音，请检查麦克风");
    return L"收到 "+to_wstring(count)+L" 帧，峰值 "+to_wstring(peak)+L"，最大间隔 "+to_wstring(gap)+L" ms，断续 "+to_wstring(drops)+L" 次";
}
}
Fields endpoints(){return Audio{}.inspect();}
S audioJob(Context const& ctx,int seconds,bool audio,bool full){
    require(full || (seconds>=3&&seconds<=10),L"模拟时长为 3 至 10 秒");
    Audio device;BTH_ADDR address=0;
    if(full||audio){
        device.inspect(true);address=speaker();
        require(address!=0,L"请先配对小爱触屏音箱");
    }
    ctx.test();
    auto update=bridgeUpdate();
    if(!scan().roots.empty())stopBridge(ctx);
    ctx.test();
    MicLease lease;
    require(scan().roots.empty(),L"桥接正在运行，已取消测试");
    S result,error;
    // Discovery and lost-ACK rollback are handled by udp(). No OFF on failed discovery.
    ctx.progress(L"正在请求 MIC_ON");udp(ctx,1);
    try{
        if(full||audio)result=stream(ctx,full?15:seconds,device.sink.get(),address);
        else{
            for(int i=0;i<seconds*10;i++){
                ctx.test();if(i%10==0)ctx.progress(L"模拟占用 · 剩余 "+to_wstring(seconds-i/10)+L" 秒");Sleep(100);
            }
            result=L"模拟占用完成";
        }
    }catch(...){error=errorText();}
    try{udp(Context{ctx.cfg},2);}catch(...){fail(error+L"  "+errorText()+L"，请手动关闭");}
    if(!error.empty())fail(error+L"  ·  已确认 MIC_OFF");
    return result+L"  ·  已确认 MIC_OFF";
}
void decoderTests(){
    const BYTE sample[]={0x07,0x77,0x77};
    Decoder d;std::array<BYTE,320> data{};std::copy_n(sample,3,data.begin());
    auto out=d.decode(data.data());
    require(out[0]==0&&out[1]==11&&out[2]==41,L"ADPCM 解码失败");
}
}
