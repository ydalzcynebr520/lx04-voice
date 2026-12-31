#include "core.h"
#include <tlhelp32.h>
#include <regex>
#include <shellapi.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <wbemidl.h>
#pragma comment(lib, "wbemuuid.lib")
namespace lx {
#ifdef LX04_MANAGER_FIXTURE
constexpr auto updateName=L"Local\\LX04ManagerFixtureUpdate";
constexpr auto bridgeName=L"lx04-mgr-fixture.exe";
constexpr auto ownerName=L"Local\\LX04ManagerFixtureOwner";
constexpr auto daemonName=L"Local\\LX04ManagerFixtureDaemon";
constexpr auto markerName=L"Local\\LX04ManagerFixturePid.";
constexpr wchar_t stopName[]=L"Local\\LX04ManagerFixtureStop";
#else
constexpr auto updateName=L"Global\\LX04MicBridgeUpdate";
constexpr auto bridgeName=L"lx04-mic.exe";
constexpr auto ownerName=L"Global\\LX04MicBridgeOwner";
constexpr auto daemonName=L"Local\\LX04MicBridgeDaemon";
constexpr auto markerName=L"Global\\LX04MicNative.";
constexpr wchar_t stopName[]=L"Local\\LX04MicNativeStop";
#endif
// Existence-based, just like the bridge lease. The installer holds the same handle.
Handle bridgeUpdate(){
    Handle lock{CreateMutexW(nullptr,FALSE,updateName)};
    auto status=GetLastError();
    require(lock&&status!=ERROR_ALREADY_EXISTS,L"安装或服务操作正在进行，请稍后重试");
    return lock;
}
static Path installedFile(){return checked(bridgeDir(),bridgeName);}
static Path legacyFile(){
    Path home=env(L"LOCALAPPDATA");
    return home.is_absolute()?home/L"LX04Mic"/bridgeName:Path{};
}
static Path artifactFile(Config const& cfg){return checked(cfg.root(),Path(L"pc/artifacts")/bridgeName);}
Path Config::bridge() const {
    auto file=installedFile();
    return fs::is_regular_file(file)?file:artifactFile(*this);
}
Path bridgeLogs(Config const& cfg){
    auto preferred=cfg.bridge();
    return fs::is_regular_file(preferred)?preferred.parent_path():bridgeDir();
}
// Diagnostics are composed only from known status labels. Never copy a free-form
// log line, process path, address, command line, PID or shortcut to the clipboard.
static S recentError(Config const& cfg){
    try{
        auto file=checked(bridgeLogs(cfg),L"last-error.txt");
        if(!fs::exists(file))return L"暂无记录";
        auto line=tail(file,1);
        if(line.empty())return L"暂无记录";
        if(line.starts_with(L"尚无可读文件"))return L"错误记录不可读";
        if(line.find(L"暂缓 MIC_ON")!=S::npos)return L"检测到旧桥接，已暂缓开启";
        for(auto const& [word,label]:std::initializer_list<std::pair<const wchar_t*,const wchar_t*>>{
            {L"MIC_OFF",L"释放未确认，请核实音箱占用"},
            {L"MIC_ON",L"开启未确认，请检查控制链路"},
            {L"PING",L"发现失败，请核对网络和端口"},
            {L"WASAPI",L"渲染失败，请检查 VB-CABLE"},
            {L"CABLE",L"虚拟音频端点异常"},
            {L"RFCOMM",L"蓝牙连接失败"},
            {L"蓝牙",L"蓝牙链路异常"},
            {L"Capture session",L"录音监视器异常"},
            {L"Capture endpoint",L"录音监视器异常"},
            {L"GetSession",L"录音监视器异常"},
            {L"录音",L"录音监视器异常"},
            {L"Audio",L"Windows 音频异常"},
            {L"adb",L"ADB 调用失败"}})
            if(line.find(word)!=S::npos)return label;
        return L"有历史错误，请查看最近错误";
    }catch(...){return L"错误记录不可读";}
}
static S image(HANDLE process){
    wchar_t buf[32768]; DWORD length=32768;
    return process && QueryFullProcessImageNameW(process,0,buf,&length)? S(buf,length):S();
}
void Snapshot::group(){
    roots.clear();paths.clear();
    for(auto const& [pid,item]:processes){
        require(pid && pid!=GetCurrentProcessId(),L"进程标识异常");
        std::set<DWORD> seen; DWORD root=pid;
        while(processes.contains(processes.at(root).parent)){
            auto const& parent=processes.at(processes.at(root).parent);
            if(item.path.empty() || lower(parent.path)!=lower(item.path))break;
            require(seen.insert(root).second,L"桥接进程父子关系异常");
            root=processes.at(root).parent;
        }
        roots.insert(root);paths.insert(lower(item.path));
    }
}
bool Snapshot::healthy(Path const& expected) const {
    return roots.size()==1 && paths.size()==1 && !paths.begin()->empty() &&
           *paths.begin()==lower(expected.wstring());
}
Snapshot scan(){
    Snapshot state;
    winrt::file_handle list{CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS,0)};
    if(!list)winrt::throw_last_error();
    PROCESSENTRY32W entry{sizeof entry};
    check(Process32FirstW(list.get(),&entry));
    do {
        if(_wcsicmp(entry.szExeFile,bridgeName))continue;
        DWORD pid=entry.th32ProcessID;
        Handle process{OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION,FALSE,pid)};
        state.processes[pid]={pid,entry.th32ParentProcessID,image(process.get())};
    }while(Process32NextW(list.get(),&entry));
    if(GetLastError()!=ERROR_NO_MORE_FILES)winrt::throw_last_error();
    state.group();return state;
}
static Path linkPath(){
#ifdef LX04_MANAGER_FIXTURE
    return local()/L"FixtureStartup/LX04 Mic.lnk";
#else
    PWSTR p{};winrt::check_hresult(SHGetKnownFolderPath(FOLDERID_Startup,KF_FLAG_DONT_VERIFY,nullptr,&p));
    Path dir=p;CoTaskMemFree(p);return checked(dir,L"LX04 Mic.lnk");
#endif
}
// The new native bridge supports --port and a cooperative stop event.
// Legacy PyInstaller launchers reject --port, so do not pass it blindly.
bool nativeBridge(Path const& path){
    std::ifstream in(path,std::ios::binary);
    if(!in)return false;
    std::string data(2*1024*1024,0);in.read(data.data(),data.size());data.resize((size_t)in.gcount());
    auto has=[&](wchar_t const* name){
        return data.find(reinterpret_cast<char const*>(name),0,wcslen(name)*sizeof(wchar_t))!=std::string::npos;
    };
    return has(stopName)&&has(L"--stop")&&has(L"--port");
}
static S bridgeArgs(Path const& path,int port){
    if(port==38888)return {};
    require(nativeBridge(path),L"此桥接版本仅支持默认端口 38888，请部署支持 --port 的原生版");
    return L"--port "+to_wstring(port);
}
MicLease::MicLease(){
    global=Handle{CreateMutexW(nullptr,FALSE,ownerName)};
    DWORD status=GetLastError();
    require(global && status!=ERROR_ALREADY_EXISTS,L"其他会话或原生桥接正在使用麦克风");
    local=Handle{CreateMutexW(nullptr,FALSE,daemonName)};
    status=GetLastError();
    require(local && status!=ERROR_ALREADY_EXISTS,L"桥接仍在占用麦克风");
}
struct TempFile {
    Path path;
    ~TempFile(){if(!path.empty())DeleteFileW(path.c_str());}
};
static S uniqueId(){return to_wstring(GetCurrentProcessId())+L"-"+to_wstring(GetTickCount64());}
struct Link {
    S path,args,dir;
    S text() const {return path+(args.empty()?L"":L" "+args);}
    bool matches(Path const& target,int port) const {
        return lower(path)==lower(target.wstring()) && lower(dir)==lower(target.parent_path().wstring())
            && args==(port==38888?L"":L"--port "+to_wstring(port));
    }
};
static Link readLink(Path const& link){
    auto shell=winrt::create_instance<IShellLinkW>(CLSID_ShellLink,CLSCTX_INPROC_SERVER);
    winrt::check_hresult(shell.as<IPersistFile>()->Load(link.c_str(),STGM_READ));
    wchar_t path[32768]{},dir[32768]{},args[2048]{};
    winrt::check_hresult(shell->GetPath(path,32768,nullptr,SLGP_RAWPATH));
    winrt::check_hresult(shell->GetArguments(args,2048));
    winrt::check_hresult(shell->GetWorkingDirectory(dir,32768));
    return {path,args,dir};
}
static S ownedLink(Config const& cfg){
    auto file=linkPath();
    if(!fs::exists(file))return {};
    require(fs::is_regular_file(file),L"启动项类型异常，已保留原文件");
    auto hash=digest(file);
    Link item;
    try{item=readLink(file);}catch(...){fail(L"无法读取同名启动项，已保留。请核对并移走冲突文件 · "+file.wstring());}
    auto target=lower(item.path);
    require(!target.empty()&&(target==lower(installedFile().wstring())||target==lower(artifactFile(cfg).wstring())||
            target==lower(legacyFile().wstring())),L"同名启动项归属不明或指向其他程序，已保留 · "+file.wstring());
    return hash;
}
static void ensureLink(Config const& cfg,S const& original){
    auto target=installedFile();
    int port=cfg.port;
    auto link=linkPath();
    auto args=bridgeArgs(target,port);
    require(ownedLink(cfg)==original,L"启动项已变化，已保留原文件");
    if(!original.empty()&&readLink(link).matches(target,port))return;
    fs::create_directories(link.parent_path());
    auto temp=checked(bridgeDir(),L"LX04-stage-"+uniqueId()+L".lnk");
    require(!fs::exists(temp),L"临时快捷方式已存在");
    TempFile cleanup{temp};
    auto shell=winrt::create_instance<IShellLinkW>(CLSID_ShellLink,CLSCTX_INPROC_SERVER);
    winrt::check_hresult(shell->SetPath(target.c_str()));
    winrt::check_hresult(shell->SetArguments(args.c_str()));
    winrt::check_hresult(shell->SetWorkingDirectory(target.parent_path().c_str()));
    winrt::check_hresult(shell.as<IPersistFile>()->Save(temp.c_str(),TRUE));
    require(readLink(temp).matches(target,port),L"启动快捷方式校验失败");
    require(ownedLink(cfg)==original,L"启动项已变化，已保留原文件");
    auto backup=checked(bridgeDir(),L"LX04-link-"+uniqueId()+L".bak");
    auto replacement=digest(temp);
    if(!original.empty()){
        require(fs::copy_file(link,backup)&&digest(backup)==original,L"无法保存原启动项，已中止");
    }
    // Copy across volumes only to the final name. Keep recovery bytes in the bridge directory.
    constexpr DWORD move=MOVEFILE_WRITE_THROUGH|MOVEFILE_COPY_ALLOWED;
    try{
        require(ownedLink(cfg)==original,L"启动项已变化，已保留原文件");
        check(MoveFileExW(temp.c_str(),link.c_str(),move|(original.empty()?0:MOVEFILE_REPLACE_EXISTING)));
#ifdef LX04_MANAGER_FIXTURE
        require(!fs::exists(local()/L"fail-link"),L"Injected link readback failure");
#endif
        require(readLink(link).matches(target,port),L"安装后启动快捷方式校验失败");
    }catch(...){
        auto reason=errorText();
        try{
            auto current=fs::exists(link)?digest(link):S{};
            if(current!=original){
                require(current==replacement,L"启动项已被其他写入修改");
                if(original.empty())check(DeleteFileW(link.c_str()));
                else check(CopyFileW(backup.c_str(),link.c_str(),FALSE));
            }
            require(ownedLink(cfg)==original,L"原启动项回读不符");
        }catch(...){
            fail(reason+L"。启动项恢复未完成 · "+errorText()+(original.empty()?L"":L" · 备份 "+backup.wstring()));
        }
        if(!original.empty())DeleteFileW(backup.c_str());
        fail(reason+L"。原启动项状态已恢复");
    }
    if(!original.empty())DeleteFileW(backup.c_str());
}
static bool mutexExists(S const& name){
    Handle h{OpenMutexW(SYNCHRONIZE,FALSE,name.c_str())};
    if(!h && GetLastError()!=ERROR_FILE_NOT_FOUND)winrt::throw_last_error();
    return bool(h);
}
static bool nativePid(DWORD pid){return mutexExists(markerName+to_wstring(pid));}
static bool eventExists(){
    Handle h{OpenEventW(SYNCHRONIZE,FALSE,stopName)};
    if(!h && GetLastError()!=ERROR_FILE_NOT_FOUND)winrt::throw_last_error();
    return bool(h);
}
static void requireFree(){
    require(scan().processes.empty() && !mutexExists(daemonName) && !mutexExists(ownerName) && !eventExists(),
            L"桥接进程或麦克风互斥量仍被占用，未继续操作");
}
// Only the daemon's destination port matters. Local UDP sockets use ephemeral ports.
static int destination(S const& command){
    if(command.empty())return 0;
    int count=0;auto args=CommandLineToArgvW(command.c_str(),&count);
    if(!args)return 0;
    std::unique_ptr<LPWSTR,decltype(&LocalFree)> freeArgs(args,LocalFree);
    V words(args+1,args+count);
    int port=38888;
    try{
        for(size_t i=0;i<words.size();++i){
            auto flag=words[i];
            if(flag==L"--port")port=integer(words.at(++i),1,65535);
            else if(flag.starts_with(L"--port="))port=integer(flag.substr(7),1,65535);
            else if(flag==L"--check" || flag==L"--check-local" || flag==L"--simulate-busy" ||
                    flag.starts_with(L"--simulate-busy=") || flag.starts_with(L"--mic=") ||
                    flag==L"--mic" || flag==L"--ping" || flag==L"--status" || flag==L"--stop")return 0;
            else if(flag==L"--transport=adb" || (flag==L"--transport"&&words.at(++i)==L"adb"))return -1;
        }
    }catch(...){return 0;}
    return port;
}
static int runningPort(DWORD pid){
    // Do not expose the command line in service details or logs.
    struct Bstr {
        BSTR value;
        explicit Bstr(S const& s):value(SysAllocString(s.c_str())){if(!value)throw std::bad_alloc();}
        ~Bstr(){SysFreeString(value);}
    };
    try{
        auto locator=winrt::create_instance<IWbemLocator>(CLSID_WbemLocator,CLSCTX_INPROC_SERVER);
        winrt::com_ptr<IWbemServices> server;
        Bstr space(L"ROOT\\CIMV2"),key(L"Win32_Process.Handle=\""+to_wstring(pid)+L"\"");
        winrt::check_hresult(locator->ConnectServer(space.value,nullptr,nullptr,nullptr,WBEM_FLAG_CONNECT_USE_MAX_WAIT,
                                                    nullptr,nullptr,server.put()));
        winrt::check_hresult(CoSetProxyBlanket(server.get(),RPC_C_AUTHN_WINNT,RPC_C_AUTHZ_NONE,nullptr,
            RPC_C_AUTHN_LEVEL_CALL,RPC_C_IMP_LEVEL_IMPERSONATE,nullptr,EOAC_NONE));
        winrt::com_ptr<IWbemCallResult> call;
        winrt::check_hresult(server->GetObject(key.value,WBEM_FLAG_RETURN_IMMEDIATELY,nullptr,nullptr,call.put()));
        winrt::com_ptr<IWbemClassObject> instance;
        if(call->GetResultObject(1800,instance.put())!=S_OK || !instance)return 0;
        VARIANT v{};
        winrt::check_hresult(instance->Get(L"CommandLine",0,&v,nullptr,nullptr));
        struct Clear{VARIANT& v;~Clear(){VariantClear(&v);}} clear{v};
        return v.vt==VT_BSTR && v.bstrVal ? destination(v.bstrVal):0;
    }catch(...){return 0;}
}
struct Runtime {
    bool owner=false,daemon=false,native=false,signal=false;
    int port=0;
    bool advertised=false;
    bool ready(int expected) const {
        return daemon && (native?(owner&&signal&&advertised):(!signal&&!owner)) && port==expected;
    }
    S describe(int desired) const {
        S actual=port<0?L"ADB":port?to_wstring(port):L"未知";
        return S(L"本会话互斥量    ")+(daemon?L"占用":L"空闲")+L"    全局互斥量    "+(owner?L"占用":L"空闲")+
            L"\n原生停止事件    "+(signal?L"存在":L"无")+L"    目标端口    "+to_wstring(desired)+L"    运行参数    "+actual;
    }
};
static Runtime inspect(Snapshot const& snap,int expected,bool explain=false){
    Runtime r;
    r.owner=mutexExists(ownerName);r.daemon=mutexExists(daemonName);
    // requireFree() also rejects an already signaled event held past process exit.
    if(snap.roots.empty()){r.signal=eventExists();return r;}
    Handle signal{OpenEventW(SYNCHRONIZE,FALSE,stopName)};
    r.signal=signal&&WaitForSingleObject(signal.get(),0)==WAIT_TIMEOUT;
    signal.close();
    if(snap.roots.size()==1){
        auto pid=*snap.roots.begin();
        r.native=nativePid(pid);
        auto ready=S(stopName)+L".Ready."+to_wstring(pid)+L".";
        if(!r.native)r.port=38888;
        else if(mutexExists(ready+to_wstring(expected))){r.port=expected;r.advertised=true;}
        else if(mutexExists(ready+L"adb")){r.port=-1;r.advertised=true;}
        else if(explain){
            // The command line can explain a mismatch. Only the bridge can advertise a working monitor.
            r.port=runningPort(pid);
            if(r.port>0)r.advertised=mutexExists(ready+to_wstring(r.port));
        }
    }
    return r;
}
void bridgeTests(){
    Runtime legacy{false,true,false,false,38888},native{true,true,true,true,39000,true};
    require(legacy.ready(38888)&&!legacy.ready(39000)&&native.ready(39000)&&!native.ready(38888),
            L"旧版与原生版端口判断异常");
    native.advertised=false;require(!native.ready(39000),L"未就绪的原生进程被误判为可用");
    native.advertised=true;native.owner=false;require(!native.ready(39000),L"未检测到全局互斥量缺失");
    native.owner=true;native.signal=false;legacy.daemon=false;
    require(!native.ready(39000)&&!legacy.ready(38888),L"误判守护进程");
    require(destination(L"mic.exe")==38888 && destination(L"\"D:\\mic test\\mic.exe\" --port 39999")==39999 &&
            destination(L"mic.exe --port=90")==90 && destination(L"mic.exe --port 65536")==0 &&
            destination(L"mic.exe --simulate-busy 5")==0 && destination(L"mic.exe --transport adb")==-1 &&
            destination(L"mic.exe --mic=on")==0 && destination(L"mic.exe --simulate-busy=5")==0,L"运行参数检测失败");
}
void stopBridge(Context const& ctx){
    auto before=scan();
    if(before.processes.empty()){requireFree();return;}
    // Hold each exact process object across classification and termination. Never chase a respawn.
    std::map<DWORD,Handle> legacy;
    Handle daemon;
    Handle stopEvent;
    DWORD ownSession=0;check(ProcessIdToSessionId(GetCurrentProcessId(),&ownSession));
    for(auto const& [pid,row]:before.processes){
        Handle h{OpenProcess(SYNCHRONIZE|PROCESS_QUERY_LIMITED_INFORMATION,FALSE,pid)};
        if(!h && GetLastError()==ERROR_INVALID_PARAMETER)continue;
        require(bool(h),L"无法确认进程路径，请检查权限");
        if(WaitForSingleObject(h.get(),180)==WAIT_OBJECT_0)continue;
        DWORD session=0;
        require(ProcessIdToSessionId(pid,&session)&&session==ownSession,L"其他会话正在运行桥接，未停止");
        auto path=image(h.get());
        require(!path.empty() && lower(path)==lower(row.path) &&
                (lower(path)==lower(installedFile().wstring())||lower(path)==lower(artifactFile(ctx.cfg).wstring())),
                L"无法确认桥接来源，未停止 PID "+to_wstring(pid)+L"。请手动核对路径");
        if(nativePid(pid)||nativeBridge(path)){
            require(!daemon && nativePid(pid)&&eventExists()&&nativeBridge(path),
                    L"检测到原生临时任务或正在退出的桥接，未强制结束");
            stopEvent.attach(OpenEventW(EVENT_MODIFY_STATE|SYNCHRONIZE,FALSE,stopName));
            require(stopEvent && WaitForSingleObject(h.get(),0)==WAIT_TIMEOUT && nativePid(pid),
                    L"原生服务已变化，请重新检查");
            daemon=std::move(h);
        }else{
#ifndef LX04_MANAGER_FIXTURE
            // A filename alone cannot establish that it is the legacy PyInstaller release.
            require(digest(path)==L"69e68f74af1738220310607da04b7330a56c4b8e9237cdc802268d053376a4d4",
                    L"无法核实旧版桥接，请手动退出后重试");
#endif
            Handle terminate{OpenProcess(SYNCHRONIZE|PROCESS_QUERY_LIMITED_INFORMATION|PROCESS_TERMINATE,FALSE,pid)};
            require(terminate && WaitForSingleObject(h.get(),0)==WAIT_TIMEOUT &&
                    lower(image(terminate.get()))==lower(path),L"旧版进程已变化或无权限，请重新检查");
            legacy.emplace(pid,std::move(terminate));
        }
    }
    ctx.test();
    if(daemon){
        ctx.progress(L"正在请求原生桥接释放音频并退出");
        // Hold the exact event across validation. A delayed --stop process could
        // otherwise signal a newly started service after the old process exits.
        require(WaitForSingleObject(daemon.get(),0)==WAIT_TIMEOUT && SetEvent(stopEvent.get()),
                L"原生桥接停止事件不可用，未强制结束");
        stopEvent.close();
        require(WaitForSingleObject(daemon.get(),15000)==WAIT_OBJECT_0,L"等待原生桥接退出超时，未强制结束");
        DWORD code=0;check(GetExitCodeProcess(daemon.get(),&code));
        require(!code,L"原生桥接异常退出，请检查 MIC_OFF 和最近错误");
    }
    for(bool roots:{false,true}){
        for(auto& [pid,h]:legacy){
            if(before.roots.contains(pid)!=roots)continue;
            if(WaitForSingleObject(h.get(),roots&&before.processes.size()>before.roots.size()?600:0)==WAIT_OBJECT_0)continue;
            require(!nativePid(pid)&&!nativeBridge(image(h.get())),L"拒绝强制结束原生桥接");
            if(!TerminateProcess(h.get(),0) && WaitForSingleObject(h.get(),100)!=WAIT_OBJECT_0)
                fail(L"旧版桥接停止失败 · PID "+to_wstring(pid));
            require(WaitForSingleObject(h.get(),1500)==WAIT_OBJECT_0,L"等待旧版桥接退出超时");
        }
    }
    requireFree();
}
static void startBridge(Config const& cfg,DWORD* launched=nullptr,Path target={}){
    if(target.empty())target=cfg.bridge();
    require(fs::is_regular_file(target),L"缺少桥接程序 · "+target.wstring());
    requireFree();
    S args=quote(target.wstring())+L" "+bridgeArgs(target,cfg.port);
    STARTUPINFOW si{sizeof si};PROCESS_INFORMATION pi{};
    check(CreateProcessW(target.c_str(),args.data(),nullptr,nullptr,FALSE,CREATE_NO_WINDOW,nullptr,
                         target.parent_path().c_str(),&si,&pi));
    Handle proc{pi.hProcess},thread{pi.hThread};
    if(launched)*launched=pi.dwProcessId;
    try{
        auto begin=GetTickCount64();
        int confirmed=0;
        do {
            if(WaitForSingleObject(proc.get(),250)!=WAIT_TIMEOUT)fail(L"桥接提前退出，请查看最近错误");
            auto s=scan();
            require(s.roots.size()<=1 && s.paths.size()<=1,L"验证时发现多个桥接实例");
            if(s.healthy(target)&&s.roots.contains(pi.dwProcessId)&&inspect(s,cfg.port).ready(cfg.port)){
                if(++confirmed>=2)return;
            }else confirmed=0;
        }while(GetTickCount64()-begin<9500);
        fail(L"未能验证桥接路径、目标端口和互斥量");
    }catch(...){
        // Deployment has its own rollback. A shared stop event could affect another instance.
        if(!launched && WaitForSingleObject(proc.get(),0)==WAIT_TIMEOUT)
            fail(L"本次启动的 PID "+to_wstring(pi.dwProcessId)+L" 仍在运行，尚未确认就绪。请点击「检查服务」复核 · "+errorText());
        throw;
    }
}
static S releaseHash(Path const& source){
    auto file=checked(source.parent_path(),L"SHA256SUMS.txt");
    std::ifstream sums(file);
    std::string line;
    S hash;
    while(std::getline(sums,line)){
        if(line.size()>66&&line.substr(64,2)=="  "&&lower(trim(decode(line.substr(66))))==bridgeName){
            require(hash.empty(),L"校验清单存在重复桥接条目");
            hash=lower(decode(line.substr(0,64)));
        }
    }
    DWORD type=0;
    require(hash.size()==64&&sums.eof()&&digest(source)==hash,L"源码目录中的桥接与 SHA256SUMS.txt 不符或缺少清单");
    require(GetBinaryTypeW(source.c_str(),&type)&&type==SCS_64BIT_BINARY&&nativeBridge(source),
            L"需要原生 x64 桥接产物");
    return hash;
}
static void cleanStages(){
    // Only after successful verification. Keep recovery copies on failure.
    static const std::wregex pattern(LR"(lx04-stage-[0-9]+(-[0-9]+)?\.tmp(\.bak)?)");
    std::error_code ec;
    for(auto it=fs::directory_iterator(bridgeDir(),ec);!ec&&it!=fs::directory_iterator{};it.increment(ec)){
        auto const& p=it->path();
        if(std::regex_match(p.filename().wstring(),pattern)&&fs::is_regular_file(it->symlink_status(ec)))
            DeleteFileW(p.c_str());
    }
}
// First deployment only. Never run, remove or modify the old user-profile copy.
static void importBridgeData(Context const& ctx){
    auto old=legacyFile();
    if(old.empty()||!fs::is_regular_file(old))return;
    auto dir=checked(local(),L"LX04Mic");
    checked(dir,bridgeName);
    if(!nativeBridge(old)&&digest(old)!=L"69e68f74af1738220310607da04b7330a56c4b8e9237cdc802268d053376a4d4")return;
    static const std::wregex data(LR"(lx04-mic\.log(\.old)?|last-error\.txt|control-peer(-[0-9]{1,5})?\.txt)");
    for(auto const& entry:fs::directory_iterator(dir)){
        auto name=entry.path().filename();
        if(!std::regex_match(name.wstring(),data))continue;
        auto from=checked(dir,name),to=checked(bridgeDir(),name);
        if(!fs::is_regular_file(from)||fs::exists(to))continue;
        auto temp=checked(bridgeDir(),L"lx04-import-"+uniqueId()+L".tmp");
        require(fs::copy_file(from,temp),L"无法导入旧桥接数据 · "+from.wstring());
        TempFile cleanup{temp};
        require(digest(temp)==digest(from),L"旧桥接数据已变化，请重试");
        check(MoveFileExW(temp.c_str(),to.c_str(),MOVEFILE_WRITE_THROUGH));
    }
    ctx.progress(L"已导入缺失的日志和地址缓存，旧版文件保留在 "+dir.wstring());
}
static void deploy(Context const& ctx){
    auto source=artifactFile(ctx.cfg),installed=installedFile();
    auto sha=releaseHash(source);
    auto original=ownedLink(ctx.cfg);
    auto before=scan();
    auto legacy=legacyFile();
    require(legacy.empty()||!before.paths.contains(lower(legacy.wstring())),
            L"仍有旧版桥接在运行，已保留。请正常退出后再次更新部署到 "+bridgeDir().wstring());
    ensureDataDir();
    try{fs::create_directories(bridgeDir());}
    catch(...){fail(L"无法创建桥接目录，请检查写入权限 · "+bridgeDir().wstring());}
    bool had=fs::is_regular_file(installed);
    require(had||!fs::exists(installed),L"安装目标类型异常");
    bool replace=!had||digest(installed)!=sha;
    auto old=inspect(before,ctx.cfg.port,true);
    if(!replace&&before.healthy(installed)&&old.ready(ctx.cfg.port)){
        if(!original.empty())ensureLink(ctx.cfg,original);
        cleanStages();
        ctx.progress(L"已是最新，保留运行中的桥接");
        return;
    }
    auto stage=checked(bridgeDir(),L"lx04-stage-"+uniqueId()+L".tmp");
    Path backup=stage.wstring()+L".bak";
    TempFile cleanup{};
    if(replace){
        std::error_code ec;
        require(!fs::exists(backup)&&fs::copy_file(source,stage,ec),L"无法暂存桥接，请检查写入权限 · "+stage.wstring());
        cleanup.path=stage;
        require(digest(stage)==sha,L"副本校验失败，未停止桥接");
    }
    if(!had)importBridgeData(ctx);
    ctx.progress(replace?L"校验通过，准备更新桥接":L"安装版已是最新，正在恢复服务");
    require(ownedLink(ctx.cfg)==original,L"启动项已变化，未停止桥接");
    stopBridge(ctx);
    DWORD launched=0;
    bool swapped=false;
    try{
        if(replace){
            if(had)check(ReplaceFileW(installed.c_str(),stage.c_str(),backup.c_str(),0,nullptr,nullptr));
            else check(MoveFileExW(stage.c_str(),installed.c_str(),MOVEFILE_WRITE_THROUGH));
            swapped=true;
        }
        require(digest(installed)==sha,L"安装版复核失败");
        startBridge(ctx.cfg,&launched);
        if(!original.empty())ensureLink(ctx.cfg,original);
    }catch(...){
        S reason=errorText();
        try{
            auto live=scan();
            if(launched&&live.roots.contains(launched)&&live.healthy(installed))stopBridge(Context{ctx.cfg});
            requireFree();
            if(had&&fs::is_regular_file(backup))
                check(MoveFileExW(backup.c_str(),installed.c_str(),MOVEFILE_REPLACE_EXISTING|MOVEFILE_WRITE_THROUGH));
            else if(swapped&&!had)check(DeleteFileW(installed.c_str()));
            if(old.port>0&&old.ready(old.port)&&(before.healthy(installed)||before.healthy(source))){
                auto previous=ctx.cfg;previous.port=old.port;
                startBridge(previous,nullptr,before.healthy(installed)?installed:source);
            }
        }catch(...){
            auto error=errorText();
            fail(reason+L"。回滚未完成 · "+error+(fs::exists(backup)?L" · 备份 "+backup.wstring():L""));
        }
        if(reason.find(L"启动项恢复未完成")!=S::npos)fail(reason+L"。程序文件已回滚，请核对启动项与服务");
        if(!before.roots.empty()&&!(old.port>0&&old.ready(old.port)&&(before.healthy(installed)||before.healthy(source))))
            fail(reason+L"。程序文件已回滚，原服务未恢复");
        fail(reason+L"。已回滚，请检查服务状态");
    }
    cleanStages();
}
Fields bridgeLogin(Config const& cfg){
    auto file=linkPath();
    if(!fs::exists(file))return {{L"linked",L"0"},{L"linkNote",L"未启用桥接服务登录自启动"}};
    require(fs::is_regular_file(file),L"启动项类型异常，请检查 LX04 Mic.lnk");
    S note;
    try{
        auto info=readLink(file);
        auto target=installedFile();
        note=fs::is_regular_file(target)&&info.matches(target,cfg.port)?
            L"已指向安装版 · UDP "+to_wstring(cfg.port):L"目标或端口不符，请更新部署或重新开启";
        note+=L"\n"+info.text()+L"    工作目录    "+info.dir;
    }catch(...){note=L"快捷方式无法读取，已保留。请核对并移走冲突文件";}
    return {{L"linked",L"1"},{L"linkNote",note}};
}
Fields service(Context const& ctx,Service op){
    static std::mutex lock;
    std::lock_guard serial(lock);
    ctx.test();
    auto update=op==Service::Check||op==Service::Status?Handle{}:bridgeUpdate();
    switch(op){
    case Service::Start:{
        auto s=scan();
        if(s.healthy(ctx.cfg.bridge())&&inspect(s,ctx.cfg.port).ready(ctx.cfg.port))break;
        if(s.roots.empty()){startBridge(ctx.cfg);break;}
        require(s.roots.size()>1,L"已有实例与当前设置不符，请检查服务后选择重启");
        // Only duplicates enter guarded cleanup. Validate the target before stopping anything.
        [[fallthrough]];
    }
    case Service::Restart:{
        auto file=ctx.cfg.bridge();
        require(fs::is_regular_file(file),L"找不到桥接程序");
        bridgeArgs(file,ctx.cfg.port);
        stopBridge(ctx);startBridge(ctx.cfg);break;
    }
    case Service::Stop: stopBridge(ctx);break;
    case Service::Deploy: deploy(ctx);break;
    case Service::Unlink:{
        const auto file=linkPath();
        if(fs::exists(file)){
            require(!ownedLink(ctx.cfg).empty(),L"启动项已变化");
            check(DeleteFileW(file.c_str()));
        }
        require(!fs::exists(file),L"移除桥接启动项失败");
        return bridgeLogin(ctx.cfg);
    }
    case Service::Link:{
        auto installed=installedFile();
        require(fs::is_regular_file(installed),L"请先在「麦克风与服务」更新部署");
        ensureLink(ctx.cfg,ownedLink(ctx.cfg));
        return bridgeLogin(ctx.cfg);
    }
    default: break;
    }
    ctx.test();
    auto snap=scan();
    Path preferred=ctx.cfg.bridge();
    auto runtime=inspect(snap,ctx.cfg.port,op==Service::Check);
    bool live=!snap.roots.empty();
    S state;
    if(!live)state=(runtime.owner||runtime.daemon||runtime.signal)?L"互斥量占用":fs::is_regular_file(preferred)?L"已停止":L"未部署";
    else if(snap.roots.size()>1)state=L"重复实例";
    else if(!snap.healthy(preferred))state=L"路径异常";
    else if(!runtime.port)state=runtime.native&&!runtime.advertised?L"未就绪":L"端口未知";
    else if(runtime.port!=ctx.cfg.port)state=runtime.port<0?L"ADB 模式":L"端口不符";
    else if(runtime.native&&!runtime.advertised)state=L"未就绪";
    else state=runtime.ready(ctx.cfg.port)?L"运行中":L"守护异常";
    S note=to_wstring(snap.roots.size())+L" 个实例  ·  "+to_wstring(snap.processes.size())+L" 个进程";
    S source=!fs::is_regular_file(preferred)?L"未找到程序":preferred==installedFile()?L"安装版":L"源码版";
    bool ours=snap.healthy(preferred);
    bool listening=ours&&runtime.native&&runtime.advertised&&runtime.ready(runtime.port);
    bool stoppable=ours&&(runtime.native?runtime.signal&&runtime.owner&&runtime.daemon:runtime.ready(38888));
    bool available=!live&&!runtime.owner&&!runtime.daemon&&!runtime.signal&&fs::is_regular_file(preferred);
    S monitor=listening?L"正在监听 CABLE Output":!live?L"未监听":
        !ours?L"实例或路径异常，无法确认":!runtime.native?L"旧版未报告监听状态":L"监听未确认，请检查服务";
    auto recent=recentError(ctx.cfg);
    S diagnostic=L"桥接服务    "+state+L" · "+source+L"\n"+note+L"\n监听    "+monitor+
        L"\n目标端口    "+to_wstring(ctx.cfg.port)+L"\n最近错误    "+recent;
    Fields result{{L"bridge",state},{L"bridgeNote",note},{L"bridgeSource",source},
        {L"monitor",monitor},{L"bridgeError",recent},{L"diagnostic",diagnostic},
        {L"canStart",available?L"1":L"0"},{L"canStop",stoppable?L"1":L"0"}};
    if(op!=Service::Check)return result;
    ctx.test();
    auto installed=installedFile(),artifact=artifactFile(ctx.cfg);
    S details=L"首选路径    "+preferred.wstring()+L"\n"+runtime.describe(ctx.cfg.port);
    for(auto const& [id,p]:snap.processes){
        details+=L"\n"+S(snap.roots.contains(id)?L"根进程   ":L"子进程   ")+to_wstring(id)+L"    "+(p.path.empty()?L"无法读取路径":p.path);
    }
    auto hash=[&](Path const& f)->S{try{return fs::is_regular_file(f)?digest(f):L"缺失";}catch(...){return L"不可读";}};
    S a=hash(installed),b=hash(artifact);
    S hashes=a.size()==64&&b.size()==64?(a==b?L"哈希一致":L"版本不一致"):L"无法比对";
    S link;
    try{link=bridgeLogin(ctx.cfg).at(L"linkNote");}catch(...){link=errorText();}
    result[L"bridgeInfo"]=details+L"\nLX04 Mic.lnk    "+link+L"\n\n"+hashes+
        L"\n安装版 SHA-256    "+a+L"\n源码版 SHA-256    "+b;
    return result;
}
}
