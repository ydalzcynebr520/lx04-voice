// Compile the production state transitions with isolated process, kernel object and link names.
#define LX04_MANAGER_FIXTURE
#include "../bridge.cpp"
#include <iostream>
using namespace lx;

namespace {
int standIn(V const& args){
    Handle marker{CreateMutexW(nullptr,FALSE,(markerName+to_wstring(GetCurrentProcessId())).c_str())};
    if(args==V{L"--stop"}){
        Handle event{OpenEventW(EVENT_MODIFY_STATE,FALSE,stopName)};
        if(!event||!SetEvent(event.get()))return 3;
        return 0;
    }
    if(!args.empty() && args!=V{L"--port",L"40001"})return 4;
    if(fs::exists(local()/L"fail-start"))return 7;
    MicLease lease;
    auto readyName=S(stopName)+L".Ready."+to_wstring(GetCurrentProcessId())+(args.empty()?L".38888":L".40001");
    Handle ready;
    if(!fs::exists(local()/L"hold-ready"))ready.attach(CreateMutexW(nullptr,FALSE,readyName.c_str()));
    Handle event{CreateEventW(nullptr,TRUE,FALSE,stopName)};
    if(WaitForSingleObject(event.get(),30000)!=WAIT_OBJECT_0)return 5;
    Sleep(180); // The requester must wait for the daemon after the CLI returns.
    atomicWrite(local()/L"stopped.txt",std::to_string(GetCurrentProcessId()));
    return 0;
}
template<class F> void refused(F fn){
    try{fn();}catch(Failure const&){return;}
    fail(L"Expected service operation to be refused");
}
void exercise(){
    auto root=checked(executable().parent_path(),L"service-fixture");
    fs::create_directories(root);
    check(SetEnvironmentVariableW(L"LOCALAPPDATA",root.c_str()));
    auto staging=bridgeDir();
    struct Cleanup{Path path;~Cleanup(){if(!path.empty())RemoveDirectoryW(path.c_str());}} cleanup{fs::exists(staging)?Path{}:staging};
    Context ctx;ctx.cfg.suite=root.wstring();
    auto artifact=artifactFile(ctx.cfg),installed=installedFile();
    require(executable().parent_path()/L"data/bridge" == bridgeDir() && checked(root,L"FixtureStartup/LX04 Mic.lnk")==linkPath(),
            L"Unisolated test paths");
    require(!fs::exists(staging),L"Service fixture needs a fresh deployment directory");
    fs::create_directories(staging);fs::create_directories(artifact.parent_path());
    auto manifest=[&]{
        atomicWrite(artifact.parent_path()/L"SHA256SUMS.txt",winrt::to_string(digest(artifact)+L"  "+bridgeName+L"\n"));
    };
    fs::remove(root/L"fail-start");
    fs::remove(root/L"fail-link");
    auto call=[&](Service op){return service(ctx,op).at(L"bridge");};
    auto one=[]{
        auto s=scan();require(s.roots.size()==1,L"Expected one service");return *s.roots.begin();
    };
    auto stopped=[&](DWORD pid){require(tail(root/L"stopped.txt",1)==to_wstring(pid),L"Missing cooperative shutdown");};
    auto copy=[](Path const& a,Path const& b){fs::copy_file(a,b,fs::copy_options::overwrite_existing);};
    requireFree();
    auto legacy=executable().parent_path()/L"legacy_fixture.exe";
    copy(executable(),artifact);
    manifest();
    auto previous=legacyFile();
    fs::create_directories(previous.parent_path());
    copy(executable(),previous);
    atomicWrite(previous.parent_path()/L"control-peer.txt","192.0.2.1");
    atomicWrite(previous.parent_path()/L"last-error.txt","old");
    atomicWrite(staging/L"last-error.txt","keep");
    atomicWrite(previous.parent_path()/L"other.dat","private");
    startBridge(ctx.cfg,nullptr,previous);
    auto oldPid=one();
    refused([&]{call(Service::Deploy);});
    require(one()==oldPid&&!fs::exists(installed),L"Live legacy installation displaced");
    {
        Handle done{OpenProcess(SYNCHRONIZE,FALSE,oldPid)};
        Handle signal{OpenEventW(EVENT_MODIFY_STATE,FALSE,stopName)};
        check(SetEvent(signal.get()));
        require(WaitForSingleObject(done.get(),3000)==WAIT_OBJECT_0,L"Fixture did not exit");
    }
    require(call(Service::Deploy)==L"运行中"&&tail(staging/L"control-peer.txt",1)==L"192.0.2.1"&&
            fs::exists(previous.parent_path()/L"control-peer.txt")&&tail(staging/L"last-error.txt",1)==L"keep"&&
            !fs::exists(staging/L"other.dat")&&!fs::exists(linkPath()),L"Migration failed");
    call(Service::Stop);
    copy(legacy,installed);
    require(!nativeBridge(installed)&&nativeBridge(artifact),L"Bridge format detection failed");
    {
        MicLease lease;
        refused([&]{MicLease duplicate;});
        refused([&]{call(Service::Start);});
        require(call(Service::Check)==L"互斥量占用",L"Missing lease status");
    }
    {
        Handle owner{CreateMutexW(nullptr,FALSE,ownerName)};
        refused([&]{call(Service::Start);});
    }
    ctx.cfg.port=40001;
    refused([&]{call(Service::Start);});
    ctx.cfg.port=38888;
    require(call(Service::Start)==L"运行中",L"Legacy start failed");
    auto first=one();
    require(call(Service::Start)==L"运行中"&&one()==first,L"Duplicate start disturbed service");
    {
        auto lock=bridgeUpdate();
        refused([&]{call(Service::Stop);});
    }
    auto quick=service(ctx,Service::Status);
    require(quick.at(L"monitor").find(L"旧版")!=S::npos&&quick.at(L"canStart")==L"0"&&
            quick.at(L"canStop")==L"1",L"Legacy listener or controls misreported");
    require(!quick.contains(L"bridgeInfo")&&quick.at(L"bridge")==L"运行中"&&quick.at(L"bridgeSource")==L"安装版"&&
            one()==first,L"Unexpected background detail scan");
    require(service(ctx,Service::Check).contains(L"bridgeInfo"),L"Missing manual diagnostics");
    STARTUPINFOW si{sizeof si};PROCESS_INFORMATION pi{};
    check(CreateProcessW(installed.c_str(),nullptr,nullptr,nullptr,FALSE,CREATE_NO_WINDOW,nullptr,nullptr,&si,&pi));
    Handle other{pi.hProcess},thread{pi.hThread};
    require(call(Service::Check)==L"重复实例",L"Duplicate processes were missed");
    require(call(Service::Start)==L"运行中"&&one()!=first,L"Start did not normalize duplicates");
    require(call(Service::Stop)==L"已停止",L"Legacy shutdown failed");
    require(service(ctx,Service::Link).at(L"linked")==L"1",L"Login toggle did not reflect enabled link");
    for(auto& entry:fs::directory_iterator(staging))require(entry.path().extension()!=L".lnk",L"Shortcut staging file left behind");
    require(readLink(linkPath()).text()==installed.wstring(),L"Legacy link mismatch");
    manifest();
    atomicWrite(artifact,"invalid fixture");
    refused([&]{call(Service::Deploy);});
    require(digest(installed)==digest(legacy),L"Failed deployment did not roll back");
    copy(executable(),artifact);
    manifest();
    require(call(Service::Start)==L"运行中",L"Legacy service not restarted");
    atomicWrite(root/L"fail-start","test");
    refused([&]{call(Service::Deploy);});
    fs::remove(root/L"fail-start");
    require(digest(installed)==digest(legacy)&&call(Service::Check)==L"运行中",L"Legacy rollback failed");
    auto oldLink=digest(linkPath());
    atomicWrite(root/L"fail-link","test");
    ctx.cfg.port=40001;
    refused([&]{call(Service::Deploy);});
    require(digest(linkPath())==oldLink&&readLink(linkPath()).matches(installed,38888)&&digest(installed)==digest(legacy)&&
            inspect(scan(),38888).ready(38888),L"Failed link commit did not roll back deployment");
    fs::remove(root/L"fail-link");
    require(call(Service::Deploy)==L"运行中" && digest(installed)==digest(artifact),L"Deployment failed");
    require(readLink(linkPath()).text()==installed.wstring()+L" --port 40001",L"Link arguments not updated");
    auto second=one();
    atomicWrite(staging/L"last-error.txt","Capture session fixture-detail\n");
    require(service(ctx,Service::Status).at(L"bridgeError")==L"录音监视器异常",L"Session error not classified");
    {
        Handle held{CreateFileW((staging/L"last-error.txt").c_str(),GENERIC_READ,0,nullptr,OPEN_EXISTING,0,nullptr)};
        require(held && service(ctx,Service::Status).at(L"bridgeError")==L"错误记录不可读",L"Unreadable error reported as historical");
    }
    atomicWrite(staging/L"last-error.txt","WASAPI padding 192.0.2.10 private-path\n");
    auto nativeStatus=service(ctx,Service::Status);
    auto report=nativeStatus.at(L"diagnostic");
    require(nativeStatus.at(L"monitor").starts_with(L"正在监听")&&nativeStatus.at(L"canStart")==L"0"&&
            nativeStatus.at(L"canStop")==L"1"&&report.find(L"VB-CABLE")!=S::npos&&
            report.find(L"192.0.2.10")==S::npos&&report.find(L"private-path")==S::npos&&
            report.find(staging.wstring())==S::npos,L"Unsafe diagnostic or incorrect listener");
    auto saved=ownedLink(ctx.cfg);
    auto wrong=ctx.cfg;wrong.port=38888;
    ensureLink(wrong,saved);
    saved=ownedLink(ctx.cfg);
    atomicWrite(root/L"fail-link","test");
    refused([&]{call(Service::Deploy);});
    require(digest(linkPath())==saved&&readLink(linkPath()).matches(installed,38888)&&one()==second,L"Fast path lost link");
    fs::remove(root/L"fail-link");
    call(Service::Deploy);
    atomicWrite(bridgeDir()/L"lx04-stage-12.tmp.bak","stale");
    atomicWrite(bridgeDir()/L"other.bak","keep");
    auto backup=root/L"original.lnk";
    copy(linkPath(),backup);
    atomicWrite(linkPath(),"broken");
    auto broken=bridgeLogin(ctx.cfg);
    require(broken.at(L"linked")==L"1"&&broken.at(L"linkNote").find(L"无法读取")!=S::npos,L"Broken shortcut hidden");
    auto conflict=[&]{
        auto hash=digest(linkPath());
        for(auto op:{Service::Deploy,Service::Link,Service::Unlink}){
            refused([&]{service(ctx,op);});
            require(digest(linkPath())==hash&&one()==second,L"Shortcut conflict damaged original state");
        }
    };
    conflict();
    auto foreign=winrt::create_instance<IShellLinkW>(CLSID_ShellLink,CLSCTX_INPROC_SERVER);
    winrt::check_hresult(foreign->SetPath(legacy.c_str()));
    winrt::check_hresult(foreign.as<IPersistFile>()->Save(linkPath().c_str(),TRUE));
    conflict();
    copy(backup,linkPath());
    require(call(Service::Deploy)==L"运行中"&&one()==second&&readLink(linkPath()).matches(installed,40001),
            L"Idempotent deploy/link repair failed");
    require(!fs::exists(bridgeDir()/L"lx04-stage-12.tmp.bak")&&fs::exists(bridgeDir()/L"other.bak"),L"Backup cleanup failed");
    atomicWrite(artifact.parent_path()/L"SHA256SUMS.txt","invalid");
    refused([&]{call(Service::Deploy);});
    require(one()==second,L"Broken release stopped service");
    manifest();
    ctx.cfg.port=38888;
    require(call(Service::Check)==L"端口不符",L"Wrong port not detected");
    refused([&]{call(Service::Start);});
    require(one()==second,L"Start displaced a single instance with a different port");
    require(call(Service::Restart)==L"运行中"&&one()!=second,L"Restart failed");
    stopped(second);
    auto third=one();
    require(service(ctx,Service::Unlink).at(L"linked")==L"0",L"Login toggle did not reflect removal");
    require(!fs::exists(linkPath())&&one()==third,L"Unlink changed daemon");
    require(call(Service::Stop)==L"已停止",L"Native stop failed");
    auto idle=service(ctx,Service::Status);
    require(idle.at(L"monitor")==L"未监听"&&idle.at(L"canStart")==L"1"&&idle.at(L"canStop")==L"0",
            L"Stopped service still actionable");
    stopped(third);requireFree();
    {
        Handle stopping{CreateEventW(nullptr,TRUE,TRUE,stopName)};
        require(stopping && service(ctx,Service::Status).at(L"canStart")==L"0",L"Start allowed during shutdown");
    }
    atomicWrite(root/L"hold-ready","1");
    S message;
    try{call(Service::Start);}catch(Failure const& e){message=e.message;}
    fs::remove(root/L"hold-ready");
    auto pending=one();
    auto details=service(ctx,Service::Check);
    require(details.at(L"canStart")==L"0"&&details.at(L"canStop")==L"1"&&
            !details.at(L"monitor").starts_with(L"正在监听"),L"Unready service misclassified");
    require(call(Service::Stop)==L"已停止",L"Unready fixture did not exit cooperatively");
    stopped(pending);requireFree();
    require(message.find(L"PID "+to_wstring(pending)+L" 仍在运行")!=S::npos &&
            message.find(L"检查服务")!=S::npos && details.at(L"bridge")!=L"运行中" &&
            details.at(L"bridgeInfo").find(to_wstring(pending))!=S::npos,L"Unready process not reported");
    for(auto name:{bridgeName,L"other.bak",L"control-peer.txt",L"last-error.txt"})fs::remove(staging/name);
    require(fs::is_empty(staging),L"Unexpected deployment residue");
    std::cout<<"service fixture ok - locks, legacy and native start/check/stop/restart, duplicates, --stop, ports, deploy, rollback, isolated link\n";
}
}
int wmain(int argc,wchar_t** argv){
    try{
        if(executable().filename()==bridgeName)return standIn(V(argv+1,argv+argc));
        winrt::init_apartment();
        exercise();winrt::uninit_apartment();return 0;
    }catch(...){
        std::cerr<<"service fixture failed - "<<winrt::to_string(errorText())<<"\n";return 1;
    }
}
