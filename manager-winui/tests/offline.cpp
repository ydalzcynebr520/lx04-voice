// Local integration checks. The only subprocess is a copy of this test program.
#include "../core.h"
#include <winrt/Windows.Data.Json.h>
#include <iostream>
using namespace lx;

namespace {
int standIn(V const& args){
    if(args==V{L"delay"}){Sleep(5000);return 1;}
    if(args==V{L"pipes",L"a b",L"end\\",L"quo\"te"}){
        std::cout<<std::string(160000,'a');
        std::cerr<<std::string(90000,'b');
        return 7;
    }
    auto folder=executable().parent_path();
    if(args.size()==2 && args[0]==L"connect" && args[1]==L"fixture:5555"){
        std::ofstream(folder/L"connect.log",std::ios::binary|std::ios::app)<<"connect\n";
        fs::remove(folder/L"net-offline");
        if(fs::exists(folder/L"net-slow"))atomicWrite(folder/L"net-warmup","2");
        std::cout<<"connected to fixture:5555\n";
        return 0;
    }
    if(args.size()<3 || args[0]!=L"-s" || (args[1]!=L"fixture" && args[1]!=L"fixture:5555"))return 20;
    auto serial=args[1];
    auto& op=args[2];
    if(op==L"get-state"){
        if(serial==L"fixture:5555"){
            if(fs::exists(folder/L"net-offline")){
                std::cerr<<"error: device 'fixture:5555' not found\n";return 1;
            }
            auto warm=folder/L"net-warmup";
            if(fs::exists(warm)){
                std::ifstream in(warm);int remaining=0;in>>remaining;in.close();
                if(remaining>0){
                    std::ofstream(warm)<<(remaining-1);
                    std::cerr<<"error: device offline\n";return 1;
                }
                fs::remove(warm);
            }
        }
        std::cout<<"device\n";
    }
    else if((op==L"connect"||op==L"disconnect")&&args.size()==4&&args[3]==serial){
        if(serial==L"fixture:5555" && op==L"connect"){
            std::ofstream(folder/L"connect.log",std::ios::binary|std::ios::app)<<"connect\n";
            fs::remove(folder/L"net-offline");
            if(fs::exists(folder/L"net-slow"))atomicWrite(folder/L"net-warmup","2");
            std::cout<<"connected to fixture:5555\n";
        }else std::cout<<"ok\n";
    }
    else if(op==L"shell" && args.size()>=4){
        auto& s=args[3];
        if(s==L"getprop ro.product.model")std::cout<<"LX04\n";
        else if(s==L"getprop ro.build.version.release")std::cout<<"8.1.0\n";
        else if(s==L"getprop init.svc.mivpm")std::cout<<"running\n";
        else if(s.starts_with(L"appops get com.lx04.mic"))std::cout<<"SYSTEM_ALERT_WINDOW: allow\n";
        else if(s.starts_with(L"dumpsys package com.lx04.mic"))std::cout<<"versionName=1.0.0\nversionCode=10000\n";
        else if(s.starts_with(L"dumpsys activity services com.lx04.mic"))
            std::cout<<"* ServiceRecord{ab12 u0 com.lx04.mic/.MicService}\n";
        else if(s.starts_with(L"for p in $(pidof tinycap)"))std::cout<<"tinycap /proc/self/fd/1 -D 0 -d 1 -c 1\n";
        else if(s.starts_with(L"content call --uri content://com.lx04.mic.status/held"))std::cout<<"Result: Bundle[{held=true}]\n";
        else if(s.starts_with(L"getprop ro.build.version.release; ip -4"))std::cout<<"8.1.0\ninet 192.0.2.1/24\nlevel: 60\n";
        else if(s.starts_with(L"dumpsys package com.lx04.ai"))std::cout<<"versionName=1.0.0\nversionCode=10000\n";
        else if(s==L"content call --uri content://com.lx04.ai.cfg --method ping")
            std::cout<<"Result: Bundle[{ok=true, version=1.0.0}]\n";
        else if(s==L"content call --uri content://com.lx04.ai.cfg --method getStatus"){
            auto folder=executable().parent_path();
            std::ofstream(folder/L"provider.log",std::ios::binary|std::ios::app)<<"getStatus\n";
            std::ifstream status(folder/L"status.txt");
            if(status)std::cout<<status.rdbuf();
            else std::cout<<"Result: Bundle[{ok=true, enabled=true, running=true, continuous=true, rootOk=true, labOk=false, "
                "micoPid=1234, reminderCount=1, screenPhase=待机, status=等待唤醒, pcMicHeld=false, manuallyStopped=false, "
                "lastTurn=模型 1.2s · 播报 2.4s · 总 4.0s · 已完成, lastTurnOk=true, lastTurnReason=native-tts-finish, "
                "historyTurns=2, historyBytes=1229, historyMaxBytes=65536}]\n";
        }else if(s==L"content call --uri content://com.lx04.ai.cfg --method clearHistory"){
            auto folder=executable().parent_path();
            std::ofstream(folder/L"provider.log",std::ios::binary|std::ios::app)<<"clearHistory\n";
            if(fs::exists(folder/L"reject-clear"))std::cout<<"Result: Bundle[{ok=false}]\n";
            else{
                atomicWrite(folder/L"status.txt","Result: Bundle[{ok=true, running=true, lastTurn=暂无记录, "
                    "lastTurnOk=false, lastTurnReason=topic-reset, historyTurns=0, historyBytes=0, historyMaxBytes=65536}]");
                std::cout<<"Result: Bundle[{ok=true}]\n";
            }
        }else if(s==L"content call --uri content://com.lx04.ai.cfg --method getConfig"){
            std::cout<<"Result: Bundle[{ok=true, model=test, apiKey=fixture-value, mcpToken=fixture-value, maxTokens=640, systemPrompt=";
            std::ifstream prompt(executable().parent_path()/L"prompt.txt",std::ios::binary);
            if(prompt)std::cout<<prompt.rdbuf();else std::cout<<"initial";
            std::cout<<"}]\n";
        }
        else if(s==L"am start -n com.lx04.ai.settings/.MainActivity")std::cout<<"ok\n";
        else if(s==L"am start-foreground-service -n com.lx04.mic/.MicService" ||
                s==L"am stopservice -n com.lx04.mic/.MicService"){
            auto folder=executable().parent_path();
            bool start=s.starts_with(L"am start-");
            std::ofstream(folder/L"restart.log",std::ios::binary|std::ios::app)<<(start?"start\n":"stop\n");
            if(start&&fs::exists(folder/L"reject-start"))return 35;
            std::cout<<"ok\n";
        }
        else if(s==L"-T" && args.size()==5 && args[4]==L"sh"){
            std::string body;
            std::getline(std::cin,body);
            std::string prefix="am broadcast -n com.lx04.ai/.ControlReceiver -a com.lx04.ai.action.";
            if(body=="content call --uri content://com.lx04.ai.cfg --method setConfig --extra 'maxTokens:i:640'")
                std::cout<<"Result: Bundle[{ok=true}]\n";
            else if(body=="content call --uri content://com.lx04.ai.cfg --method setConfig --extra 'systemPrompt:s:one, two"){
                if(!std::getline(std::cin,body)||body!="second'")return 36;
                atomicWrite(executable().parent_path()/L"prompt.txt","one, two\nsecond");
                std::cout<<"Result: Bundle[{ok=true}]\n";
            }else if(body==prefix+"START"||body==prefix+"STOP"||body==prefix+"RELOAD"||
                    body==prefix+R"(SIMULATE_ASR --es text 'it'\''s $x')")
                std::cout<<"Broadcast completed: result=0\n";
            else if(body==prefix+"SIMULATE_ASR --es text 'busy'")std::cout<<"Broadcast completed: result=-1\n";
            else if(body.starts_with("am start -a com.xiaomi.micolauncher.UBUS ") &&
                    (body.find(" --es method ai_tts_request --es payload ")!=std::string::npos ||
                     body.find(" --es method ai_service --es payload ")!=std::string::npos))std::cout<<"ok\n";
            else return 21;
        }else return 22;
    }else if(op==L"install" && args.size()==5 && args[3]==L"-r"){
        auto file=Path(args[4]).filename();
        if(file!=L"daai-ai-core-v1.0.0.apk"&&file!=L"daai-ai-settings-v1.0.0.apk"&&
           file!=L"lx04-mic-v1.0.0.apk")return 23;
        std::cout<<"Performing Streamed Install\nSuccess\n";
    }else return 24;
    return 0;
}
template<typename F> void rejects(F operation,S const& label){
    try{operation();}catch(Failure const&){return;}
    fail(label);
}
// Run only in a fresh copy of this executable. Even the real path helpers and
// atomic writes must never see an existing user's portable directory or HKCU.
void portableTests(){
    auto dir=executable().parent_path();
    require(executable().filename()==L"portable-fixture.exe" && dir==local() &&
            dir.filename().wstring().starts_with(L"LX04-Fixture-"),L"Unexpected fixture root");
    auto home=checked(dir,L"profile");
    require(fs::create_directory(home)&&!fs::exists(dataDir()),L"Config fixture must start empty");
    rejects([&]{smokeOutput(home/L"bad.log");},L"Explicit smoke output outside data accepted");
    check(SetEnvironmentVariableW(L"LOCALAPPDATA",home.c_str()));
    auto old=checked(local(),L"LX04Suite/config.json"),file=configFile();
    require(dataDir()==dir/L"data"&&file==dir/L"data/config.json"&&bridgeDir()==dir/L"data/bridge"&&
            smokeLogFile()==dir/L"data/logs/LX04Manager-smoke-test.log"&&captureDir()==dir/L"data/capture",
            L"Portable paths are not executable-relative");
    std::optional<bool> previous;
    bool refuseCleanup=false;
    LegacyTray tray{[&]{
        Handle mutex{OpenMutexW(SYNCHRONIZE,FALSE,L"Local\\LX04ManagerPortableConfig")};
        require(bool(mutex),L"Missing session-local config mutex during load");
        return previous;
    },[&](bool value){
        require(fs::is_regular_file(file)&&previous==value,L"Premature cleanup");
        require(!refuseCleanup,L"Fixture cleanup refused");
        previous.reset();
    }};
    S warning;
    auto load=[&]{return Config::load(warning,tray);};
    auto json=[&]{return winrt::Windows::Data::Json::JsonObject::Parse(tail(file,1));};
    require(load().port==38888&&closeTray()&&!fs::exists(dataDir()),L"Default reads must not create files");
    Config c{L"fixture",(dir/L"adb.exe").wstring(),dir.wstring(),40001};
    c.save();
    auto saved=load();
    require(saved.serial==c.serial&&saved.port==c.port&&saved.adb==c.adb&&saved.suite==c.suite&&
            json().GetNamedBoolean(L"close_to_tray")&&fs::is_empty(home),L"Config round trip or legacy write");
    setCloseTray(false);c.port=41234;c.save();
    bool initial=true;
    require(!closeTray()&&Config::load(warning,tray,&initial).port==41234&&!initial&&fs::is_empty(home),L"Tray preference lost on save");
    fs::remove(file);

    previous=false;
    atomicWrite(old,R"({"serial":"old","adb_path":"D:\\Tools\\adb.exe","suite_root":"D:\\Suite","control_port":40011,"extra":{"id":9}})");
    auto before=digest(old);
    // Block the same-directory staging file and verify that migration is retryable.
    auto tmp=Path(file.wstring()+L"."+to_wstring(GetCurrentProcessId())+L".tmp");
    fs::create_directory(tmp);
    rejects(load,L"Migration ignored write failure");
    rejects([]{setCloseTray(false);},L"Tray save ignored migration write failure");
    require(digest(old)==before&&previous==false&&!fs::exists(file),L"Migration failure destroyed legacy settings");
    fs::remove(tmp);
    setCloseTray(false);
    require(json().GetNamedObject(L"extra").GetNamedNumber(L"id")==9&&!closeTray(),L"Tray retry lost legacy data");
    saved=load();
    require(warning.empty()&&saved.serial==L"old"&&saved.adb==LR"(D:\Tools\adb.exe)"&&saved.suite==LR"(D:\Suite)"&&
            saved.port==40011&&!closeTray()&&!previous&&!fs::exists(old.parent_path()),L"Legacy migration or cleanup");
    c.save();setCloseTray(true);setCloseTray(false);
    require(json().GetNamedObject(L"extra").GetNamedNumber(L"id")==9&&load().serial==L"fixture"&&!closeTray(),
            L"Unknown fields or connection settings lost");
    atomicWrite(old,"broken");
    previous=true;before=digest(file);
    require(load().port==41234&&!previous&&!closeTray()&&digest(file)==before&&tail(old,1)==L"broken",
            L"Existing config must win and skip the old file");
    atomicWrite(file,R"({"serial":"local","other":17})");
    previous=false;refuseCleanup=true;
    require(load().serial==L"local"&&!warning.empty()&&previous==false&&!closeTray(),L"Missing cleanup warning");
    refuseCleanup=false;
    require(load().serial==L"local"&&warning.empty()&&!previous&&json().GetNamedNumber(L"other")==17,
            L"Failed tray-only retry");
    fs::remove(file);previous=true;
    rejects(load,L"Accepted malformed legacy JSON");
    rejects([]{setCloseTray(true);},L"Tray update bypassed broken legacy config");
    require(tail(old,1)==L"broken"&&previous==true&&!fs::exists(file),L"Invalid legacy data removed");
    atomicWrite(old,R"({"control_port":1.5})");
    rejects(load,L"Accepted invalid legacy port");
    require(previous==true&&fs::exists(old)&&!fs::exists(file),L"Invalid port triggered cleanup");
    auto other=old.parent_path()/L"other.dat";
    atomicWrite(other,"keep");
    atomicWrite(old,R"({"serial":"legacy"})");
    require(load().serial==L"legacy"&&closeTray()&&!previous&&!fs::exists(old)&&tail(other,1)==L"keep"&&warning.empty(),
            L"Unrelated legacy file changed");
    fs::remove(file);previous=false;
    require(load().port==38888&&!closeTray()&&!previous,L"Registry-only migration");
    atomicWrite(file,R"({"close_to_tray":"false"})");
    rejects(load,L"Non-boolean tray accepted");
    atomicWrite(file,"broken");
    rejects(load,L"Malformed portable JSON accepted");
    rejects([]{setCloseTray(false);},L"Tray update overwrote corrupt JSON");
    require(tail(file,1)==L"broken",L"Malformed config changed on read");
    c.save();
    require(closeTray()&&load().port==c.port&&tail(other,1)==L"keep"&&!fs::exists(old),L"Explicit repair failed");
    fs::remove(file);
    previous=false;atomicWrite(old,R"({"serial":"concurrent","extra":42})");
    auto launch=[&](S& error,bool save){
        try{
            winrt::init_apartment();
            struct Cleanup{~Cleanup(){winrt::uninit_apartment();}} cleanup;
            S notice;
            auto current=Config::load(notice,tray);
            require(current.serial==L"concurrent"&&notice.empty(),L"Concurrent import failed");
            if(save){current.port=40002;current.save();}
            else setCloseTray(true);
        }catch(...){error=errorText();}
    };
    S first,second;
    std::jthread writer(launch,std::ref(first),true),toggle(launch,std::ref(second),false);
    writer.join();toggle.join();
    require(first.empty()&&second.empty()&&!previous&&!fs::exists(old)&&closeTray()&&load().port==40002&&
            json().GetNamedNumber(L"extra")==42,L"Concurrent update lost data · "+first+second);
    // Simulate a different session: hold only the directory lock, not the Local mutex.
    auto guard=checked(dataDir(),L"config.json.lock");
    winrt::file_handle held{CreateFileW(guard.c_str(),GENERIC_WRITE|DELETE,0,nullptr,CREATE_NEW,FILE_FLAG_DELETE_ON_CLOSE,nullptr)};
    require(bool(held),L"Could not acquire fixture writer lock");
    auto line=quote(executable().wstring())+L" --tray-child";
    STARTUPINFOW si{sizeof si};PROCESS_INFORMATION pi{};
    check(CreateProcessW(executable().c_str(),line.data(),nullptr,nullptr,FALSE,CREATE_NO_WINDOW,nullptr,nullptr,&si,&pi));
    Handle child{pi.hProcess},thread{pi.hThread};
    auto until=GetTickCount64()+4000;
    while(!fs::exists(dir/L"tray-started") && GetTickCount64()<until)Sleep(10);
    require(fs::exists(dir/L"tray-started") && WaitForSingleObject(child.get(),150)==WAIT_TIMEOUT,
            L"Tray writer ignored interprocess file lock");
    atomicWrite(file,R"({"serial":"parent","control_port":40123,"extra":43,"close_to_tray":true})");
    held.close();
    DWORD code{};
    require(WaitForSingleObject(child.get(),6000)==WAIT_OBJECT_0 && GetExitCodeProcess(child.get(),&code) && !code &&
            !closeTray() && load().port==40123 && json().GetNamedNumber(L"extra")==43,L"Interprocess merge failed");
    for(auto const& entry:fs::directory_iterator(dataDir()))require(entry.path()==file,L"Leftover portable staging file");
    auto log=bridgeDir()/L"lx04-mic.log";
    atomicWrite(log,"old\napiKey=fixture\nlatest\n");
    auto lines=tail(log,2);
    require(lines.ends_with(L"latest")&&lines.find(L"old")==S::npos&&lines.find(L"fixture")==S::npos,L"Log tail or redaction");
    atomicWrite(log,std::string(530000,'x')+"\nlast line\n");
    require(tail(log,10)==L"last line",L"Partial line exposed from truncated log");
    atomicWrite(log,"");
    require(tail(log,1).empty(),L"Empty log failed");
}
void exerciseAI(Context const& ctx,Path const& folder){
    auto ai=device(ctx,Page::AI);
    auto& status=ai.at(L"status");
    require(ai.at(L"ai")==L"运行中" && ai.at(L"ping").ends_with(L"1.0.0") &&
            ai.at(L"coreVersion")==L"1.0.0  ·  10000",L"AI version or state");
    for(auto text:{L"语音分流",L"连续对话",L"root",L"实验模式",L"原厂进程",L"提醒",L"待机",L"等待唤醒",
                   L"电脑占用",L"手动停止",L"最近一轮",L"模型 1.2s",L"对话记忆",L"2 轮 / 1.2 KB（上限 64 KB）"})
        require(status.find(text)!=S::npos,S(L"Missing AI status: ")+text);

    auto calls=folder/L"provider.log";
    // One getStatus on Overview and one on AI. Only the normal post-command refresh should read again.
    require(command(ctx,Command::AIClearHistory)==L"对话记忆已清空" &&
            tail(calls,10)==L"getStatus\ngetStatus\nclearHistory",L"Unexpected clearHistory calls or receipt");
    auto cleared=device(ctx,Page::AI).at(L"status");
    require(cleared.find(L"最近一轮   暂无记录")!=S::npos && cleared.find(L"0 轮 / 0 B")!=S::npos &&
            cleared.find(L"topic-reset")==S::npos,L"Empty AI history");
    atomicWrite(folder/L"reject-clear","1");
    rejects([&]{command(ctx,Command::AIClearHistory);},L"Accepted clearHistory ok=false");
    require(tail(calls,10)==L"getStatus\ngetStatus\nclearHistory\ngetStatus\nclearHistory",L"Unexpected retry or probe");

    auto reply=folder/L"status.txt";
    atomicWrite(reply,"Result: Bundle[{ok=true, running=true, pcMicHeld=true, manuallyStopped=false, lastError=private}]");
    auto legacy=device(ctx,Page::AI);
    require(legacy.at(L"ai")==L"运行中" && legacy.at(L"status").find(L"对话记忆")==S::npos &&
            legacy.at(L"status").find(L"核心有最近错误")!=S::npos,L"Legacy AI status");
    atomicWrite(reply,"Result: Bundle[{ok=true, running=true, lastTurn=播报失败\n"+std::string(500,'x')+
        ", lastTurnOk=false, lastTurnReason=tts-send-failed, historyTurns=1, historyBytes=512}]");
    auto failed=device(ctx,Page::AI).at(L"status");
    require(failed.find(L"播报失败 ")!=S::npos && failed.find(L"…（tts-send-failed）")!=S::npos &&
            failed.find(L"已完成")==S::npos && failed.ends_with(L"1 轮 / 512 B") && failed.size()<300,L"Failed or long AI turn");
    atomicWrite(reply,"Result: Bundle[{ok=true, running=true, lastTurn=apiKey=private, historyTurns=2, historyBytes=invalid}]");
    auto masked=device(ctx,Page::AI).at(L"status");
    require(masked.find(L"已隐藏")!=S::npos && masked.find(L"private")==S::npos &&
            masked.find(L"对话记忆")==S::npos,L"AI redaction or invalid history count");
}
void exercise(Path const& suite){
    auto folder=fs::temp_directory_path()/(L"LX04-Fixture-"+to_wstring(GetCurrentProcessId())+L"-"+to_wstring(GetTickCount64()));
    require(fs::create_directory(folder),L"Cannot isolate fixture");
    struct Cleanup{ Path dir; ~Cleanup(){std::error_code ec;fs::remove_all(dir,ec);} } cleanup{folder};
    require(!(GetFileAttributesW(folder.c_str()) & FILE_ATTRIBUTE_REPARSE_POINT),L"Unexpected redirected fixture directory");
    auto apkDir=checked(folder,L"android/artifacts");
    fs::create_directories(apkDir);
    for(auto name:{L"daai-ai-core-v1.0.0.apk",
                   L"daai-ai-core-v1.0.bad.apk",L"daai-ai-core-v1.0.0.apk.bak",L"daai-ai-settings-v1.0.0.apk",
                   L"daai-ai-settings-v1.0.bad.apk",L"daai-ai-settings-v1.0.0.apk.bak",
                   L"lx04-mic-v1.0.0.apk",L"lx04-mic-v1.0.bad.apk",L"lx04-mic-v1.0.0.apk.bak"})
        atomicWrite(checked(apkDir,name),"fixture");
    auto stub=checked(folder,L"adb.exe");
    fs::copy_file(executable(),stub,fs::copy_options::overwrite_existing);
    check(SetEnvironmentVariableW(L"LOCALAPPDATA",folder.c_str()));
    Context ctx{Config{L"fixture",stub.wstring(),folder.wstring(),40001}};
    auto portable=checked(folder,L"portable-fixture.exe");
    fs::copy_file(executable(),portable);
    auto test=run(ctx,portable,{},15000);
    require(test.code==0,L"Portable settings failed · "+decode(test.err));
    std::cout<<"portable ok - paths, session-local mutex, merge, migration, write failure, cleanup, retry, concurrent launch, corrupt JSON and explicit repair\n";
    auto& saved=ctx.cfg;
    auto core=apkChoices(saved,Command::InstallCore);
    require(core==V{L"daai-ai-core-v1.0.0.apk"} &&
            apkChoices(saved,Command::InstallMic)==V{L"lx04-mic-v1.0.0.apk"} &&

            apkChoices(saved,Command::InstallSettings)==V{L"daai-ai-settings-v1.0.0.apk"},L"APK ordering or filtering");

    require(command(ctx,Command::Test).find(L"LX04")!=S::npos,L"ADB test read");
    Context network{Config{L"fixture:5555",stub.wstring(),folder.wstring(),40001}};
    atomicWrite(folder/L"net-offline","1");
    rejects([&]{device(network,Page::Device);},L"Offline network ADB accepted without reconnect");
    require(!fs::exists(folder/L"connect.log")&&fs::exists(folder/L"net-offline"),L"Automatic reconnect ran while disabled");
    network.autoReconnect=true;
    auto reconnected=device(network,Page::Device);
    require(reconnected.at(L"model")==L"LX04"&&fs::exists(folder/L"connect.log")&&!fs::exists(folder/L"net-offline"),
            L"Network ADB did not reconnect automatically");
    fs::remove(folder/L"connect.log");
    atomicWrite(folder/L"net-offline","1");atomicWrite(folder/L"net-slow","1");
    auto connectReceipt=command(network,Command::Connect);
    require(connectReceipt.find(L"connected to")!=S::npos&&!fs::exists(folder/L"net-offline")&&!fs::exists(folder/L"net-warmup")&&
            fs::exists(folder/L"connect.log"),L"Manual connect did not wait for transport readiness");
    fs::remove(folder/L"net-slow");
    static_assert(pageCount==5&&interval(Page::Settings,Probe::Login)==UINT64_MAX);
    static_assert(interval(Page::Settings,Probe::Preferences)==UINT64_MAX&&interval(Page::Overview,Probe::Preferences)==0);
    static_assert(interval(Page::AI,Probe::Device)==12000);
    static_assert(interval(Page::Audio,Probe::Sound,false)==9000 && interval(Page::Overview,Probe::Bridge,false)==4000);
    for(int i=0;i<pageCount;++i){
        auto page=Page(i);
        require(!interval(page,Probe::Network,false)&&!interval(page,Probe::Device,false),L"Fallback target was polled");
        for(auto probe:{Probe::Bridge,Probe::Network})
            require(bool(interval(page,probe))==(page==Page::Overview||page==Page::Audio),L"Unexpected bridge polling");
        require(bool(interval(page,Probe::Sound))==(page==Page::Audio),L"Unexpected endpoint scan");
        require(bool(interval(page,Probe::Device))==(page==Page::Overview||page==Page::Device||page==Page::AI)&&
                bool(interval(page,Probe::Login))==(page==Page::Settings),L"Unexpected device/login polling");
    }
    auto overview=device(ctx,Page::Overview);
    require(overview.at(L"micService")==L"运行中"&&overview.at(L"record")==L"采集中"&&overview.at(L"ai")==L"运行中"&&
            !overview.contains(L"overlay")&&!overview.contains(L"held")&&!overview.contains(L"ping")&&
            !overview.contains(L"system")&&!overview.contains(L"settingsVersion"),L"Overview probes");
    auto mic=device(ctx,Page::Device);
    require(mic.at(L"held")==L"电脑已接管"&&mic.at(L"overlay")==L"已授权"&&mic.at(L"wake")==L"运行中"&&
            mic.at(L"system").find(L"192.0.2.1")!=S::npos&&!mic.contains(L"ai"),L"Device probes");
    exerciseAI(ctx,folder);
    Context restart{ctx.cfg};
    restart.cancel->stop=true;
    rejects([&]{command(restart,Command::MicRestart);},L"Restart ignored early cancellation");
    require(!fs::exists(folder/L"restart.log"),L"Cancelled restart stopped device");
    restart.cancel->stop=false;
    bool protectedPhase=false;
    restart.protect=[&]{protectedPhase=true;};
    restart.progress=[&](S){restart.cancel->stop=true;};
    command(restart,Command::MicRestart);
    require(protectedPhase && restart.cancel->stop && tail(folder/L"restart.log",3)==L"stop\nstart",
            L"Cancellation interrupted protected restart");
    atomicWrite(folder/L"reject-start","1");
    S failure;
    try{command(ctx,Command::MicRestart);}catch(Failure const& ex){failure=ex.message;}
    require(failure.find(L"停止指令已完成")!=S::npos,L"Partial restart was not reported");
    fs::remove(folder/L"reject-start");
    for(auto op:{Command::Connect,Command::Disconnect,Command::MicStart,Command::MicStop,Command::MicRestart,
                 Command::OpenAI,Command::AIStart,Command::AIStop,Command::AIReload,Command::Asr,Command::Speak,Command::Quiet})
        require(!command(ctx,op,L"it's $x").empty(),L"Missing device receipt");
    rejects([&]{command(ctx,Command::Asr,L"busy");},L"Failed broadcast accepted");
    require(command(ctx,Command::InstallCore,core.front()).starts_with(core.front()),L"APK argument forwarding");
    
    require(command(ctx,Command::InstallSettings,apkChoices(saved,Command::InstallSettings).front()).starts_with(L"daai-ai-settings-v1.0.0.apk"),L"Settings choice ignored");
    
    rejects([&]{command(ctx,Command::InstallCore,L"../other.apk");},L"Invalid APK accepted");
    auto cfg=readConfig(ctx);
    require(cfg.at(L"model")==L"test" && cfg.at(L"apiKey").find(L"fixture-value")==S::npos &&
            cfg.at(L"mcpToken").find(L"fixture-value")==S::npos,L"Private field handling");
    require(changeConfig(ctx,L"maxTokens",L"640").at(L"maxTokens")==L"640",L"Single field write and readback");
    S multiline=L"one, two\r\nsecond";
    require(changeConfig(ctx,L"systemPrompt",multiline).at(L"systemPrompt")==multiline,L"Multiline prompt round trip");
    atomicWrite(folder/L"prompt.txt","one, color=blue");
    require(!readConfig(ctx).contains(L"systemPrompt"),L"Truncated prompt exposed");
    rejects([&]{changeConfig(ctx,L"systemPrompt",multiline);},L"Ambiguous prompt overwritten");
    require(tail(folder/L"prompt.txt",1)==L"one, color=blue",L"Unexpected prompt write");
    rejects([&]{changeConfig(ctx,L"maxTokens",L"9999");},L"Invalid field accepted");
    auto result=run(ctx,stub,{L"pipes",L"a b",L"end\\",L"quo\"te"},4000);
    require(result.code==7 && result.bytes==std::string(160000,'a') && result.err==std::string(90000,'b'),L"Pipe draining or argv quoting");
    auto start=GetTickCount64();
    rejects([&]{run(ctx,stub,{L"delay"},150);},L"Missing process timeout");
    std::jthread cancel([&]{Sleep(100);ctx.cancel->stop=true;});
    rejects([&]{run(ctx,stub,{L"delay"},4000);},L"Missing process cancellation");
    require(GetTickCount64()-start<3000,L"Process did not exit promptly");
    std::cout<<"offline ok - APK version selection, isolated config, ADB stand-in, MicService, AI diagnostics/clearHistory/actions/ASR/TTS, private fields, pipes, timeout and cancellation\n";
    Config actual;actual.suite=suite.wstring();
    for(auto path:{L"README.md",L"android/artifacts",L"pc/artifacts/lx04-mic.exe"})
        require(fs::exists(checked(actual.root(),path)),L"Missing local resource");
    {
        for(auto op:{Command::InstallMic,Command::InstallCore,Command::InstallSettings}){
            auto files=apkChoices(actual,op);
            std::cout<<files.size()<<" APK(s), first "<<winrt::to_string(files.front())<<"\n";
        }
    }
    auto bridge=suite/L"pc/artifacts/lx04-mic.exe";
    require(nativeBridge(bridge),L"Missing native release bridge");
}
}

int wmain(int argc,wchar_t** argv){
    try{
        if(executable().filename()==L"adb.exe")return standIn(V(argv+1,argv+argc));
        if(executable().filename()==L"portable-fixture.exe"){
            if(argc==2 && S(argv[1])==L"--tray-child"){
                auto root=executable().parent_path();
                require(root.filename().wstring().starts_with(L"LX04-Fixture-") && local()==root/L"profile" &&
                        fs::is_regular_file(configFile()),L"Unisolated tray child");
                winrt::init_apartment();atomicWrite(root/L"tray-started","1");setCloseTray(false);
                winrt::uninit_apartment();return 0;
            }
            winrt::init_apartment();portableTests();winrt::uninit_apartment();return 0;
        }
        require(argc==2,L"Expected suite path");
        winrt::init_apartment();
        coreTests();
        exercise(argv[1]);
        winrt::uninit_apartment();
        return 0;
    }catch(...){std::cerr<<"offline failed - "<<winrt::to_string(errorText())<<'\n';return 1;}
}
