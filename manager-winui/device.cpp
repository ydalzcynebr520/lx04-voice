#include "core.h"
#include <winrt/Windows.Data.Json.h>
#include <regex>
#include <cmath>

namespace lx {
using namespace winrt::Windows::Data::Json;
V apkChoices(Config const& cfg,Command op){
    static const std::array<S,3> prefixes={L"lx04-mic-v",L"daai-ai-core-v",L"daai-ai-settings-v"};
    auto prefix=prefixes.at(int(op)-int(Command::InstallMic));
    std::multimap<std::vector<int>,S,std::greater<>> candidates;
    auto folder=checked(cfg.root(),L"android/artifacts");
    require(fs::is_directory(folder),L"当前项目根目录未包含 android/artifacts。请在“设置”把项目根目录指向包含 android/artifacts 与 pc/artifacts 的源码目录后再安装 APK。");
    static const std::wregex version(LR"(\d{1,6}(\.\d{1,6}){1,3})");
    for(auto const& entry:fs::directory_iterator(folder)){
        auto file=entry.path().filename().wstring();
        auto folded=lower(file);
        if(!folded.starts_with(prefix) || !folded.ends_with(L".apk") || !entry.is_regular_file())continue;
        S number=file.substr(prefix.size(),file.size()-prefix.size()-4);
        if(!std::regex_match(number,version))continue;
        checked(folder,file);
        std::wistringstream input(number);S part;std::vector<int> parts;
        while(std::getline(input,part,L'.'))parts.push_back(std::stoi(part));
        candidates.emplace(parts,file);
    }
    V list;for(auto& [k,name]:candidates)list.push_back(name);
    require(!list.empty(),L"未找到 "+prefix+L"*.apk，请确认项目根目录");
    return list;
}
// Typed intersection with CfgProvider.putCfg / cfgFrom. Never replay the entire Bundle.
const std::vector<Field> schema={
    {L"baseUrl",L"API 地址",L's'},{L"apiKey",L"API Key",L'p'},{L"model",L"模型名称",L's'},
    {L"protocol",L"接口协议",L's'},{L"systemPrompt",L"系统提示词",L's'},
    {L"maxTokens",L"最大输出 Token",L'i',32,4096},{L"temperature",L"温度",L'f',0,2},
    {L"aiTimeoutSec",L"AI 超时（秒）",L'i',5,180},
    {L"enabled",L"启用语音分流",L'b'},{L"continuous",L"连续对话",L'b'},
    {L"continuousSeconds",L"连续聆听（秒）",L'i',5,120},{L"tools",L"允许设备工具",L'b'},
    {L"autoCleanEnabled",L"空闲自动清理",L'b'},{L"autoCleanIdleSeconds",L"空闲时长（秒）",L'i',30,1800},
    {L"screenScheduleEnabled",L"原厂定时屏保",L'b'},{L"screenStandbyStartMinute",L"屏保开始（当天分钟）",L'i',0,1439},
    {L"screenSleepStartMinute",L"睡眠开始（当天分钟）",L'i',0,1439},
    {L"mcpEnabled",L"启用电脑 MCP",L'b'},{L"mcpUrl",L"MCP 地址",L's'},{L"mcpToken",L"MCP Token",L'p'}
};
namespace {
constexpr auto provider=L"content call --uri content://com.lx04.ai.cfg --method ";
S shellArg(S const& s){
    S out=L"'";
    for(auto c:s){if(c==L'\'')out+=L"'\\''";else out+=c;}
    return out+L"'";
}
S value(Fields const& fields,S const& key,S alt=L"未知"){
    auto i=fields.find(key);return i!=fields.end()&&!i->second.empty()?i->second:alt;
}
S match(S const& text,wchar_t const* pattern,S alt=L"未知"){
    std::wsmatch m;return std::regex_search(text,m,std::wregex(pattern))?m[1].str():alt;
}
bool errorOutput(S const& text){
    auto lowered=lower(text);
    for(auto word:{L"error:",L"error type ",L"failure [",L"failed to ",L"permission denial",L"security exception",
                   L"exception occurred",L"java.lang.",L"can't find service",L"cannot connect",L"unable to ",L"permission denied"})
        if(lowered.find(word)!=S::npos)return true;
    return false;
}
bool networkSerial(S const& serial){
    return serial.find(L':')!=S::npos;
}
struct Adb {
    Context const& ctx;
    Path path;
    explicit Adb(Context const& c):ctx(c),path(c.cfg.adbFile()){}
    std::string call(V args,int timeout=6000,bool binary=false,S input={},bool install=false) const{
        args.insert(args.begin(),{L"-s",ctx.cfg.serial});
        auto result=run(ctx,path,args,timeout,winrt::to_string(input),install);
        auto errors=trim(decode(result.err));
        if(binary && !result.code)return result.bytes;
        auto out=trim(decode(result.bytes));
        if(result.code || errorOutput(errors) || (!out.starts_with(L"Result: Bundle[") && errorOutput(out))) {
            if(!input.empty() || out.find(L"Bundle[")!=S::npos)fail(L"设备拒绝请求，请检查 ADB 连接、参数及应用权限");
            S message=trim(errors+L"\n"+out);
            fail(message.empty()?L"ADB 退出码 "+to_wstring(result.code):redact(message).substr(0,420));
        }
        return result.bytes;
    }
    S text(V args,int timeout=6000) const{return trim(decode(call(args,timeout)));}
    S shell(S const& s,int timeout=6000) const{return text({L"shell",s},timeout);}
    S script(S const& s) const{return trim(decode(call({L"shell",L"-T",L"sh"},12000,false,s+L"\n")));}
    S state() const {
        try{
            auto value=text({L"get-state"},3000);
            return value==L"device"?S{}:value;
        }catch(Failure const& e){return e.message;}
    }
    void waitOnline(int timeoutMs) const {
        auto deadline=GetTickCount64()+timeoutMs;
        for(;;){
            ctx.test();
            auto error=state();
            if(error.empty())return;
            if(GetTickCount64()>=deadline)fail(error);
            Sleep(200);
        }
    }
    void online(bool reconnect=false) const {
        auto error=state();
        if(error.empty())return;
        if(reconnect && networkSerial(ctx.cfg.serial)){
            S note;
            try{
                auto result=run(ctx,path,{L"connect",ctx.cfg.serial},5000);
                note=trim(decode(result.bytes)+L" "+decode(result.err));
                if(!note.empty())note=redact(note).substr(0,260);
            }catch(Failure const& e){note=e.message;}
            try{waitOnline(3000);return;}
            catch(Failure const& e){
                auto lowered=lower(note);
                if(!note.empty() && lowered.find(L"connected to")==S::npos)
                    fail(L"自动连接失败 · "+note);
                fail(e.message);
            }
        }
        fail(error);
    }
};

const std::wregex bundleField(LR"((^|, )([A-Za-z_][A-Za-z_0-9]*)=)");
Fields bundle(S const& raw){
    size_t start=raw.find(L"Bundle[{"),end=raw.rfind(L"}]");
    require(start!=S::npos && end!=S::npos && end>start+8,L"Provider 未返回有效的 Bundle");
    S body=raw.substr(start+8,end-start-8);
    Fields result;S key;size_t pos=0;
    bool ambiguousPrompt=false;
    for(std::wsregex_iterator i(body.begin(),body.end(),bundleField),last;i!=last;++i){
        // Bundle.toString has no escaping. A following key may be part of the prompt.
        if(key==L"systemPrompt")ambiguousPrompt=true;
        if(!key.empty())result.emplace(key,body.substr(pos,i->position()-pos));
        key=(*i)[2].str();require(!result.contains(key),L"返回字段有歧义，请在音箱设置页操作");
        pos=i->position()+i->length();
    }
    if(!key.empty())result.emplace(key,body.substr(pos));
    require(value(result,L"ok")==L"true",L"Provider 拒绝请求或不支持该方法");
    if(ambiguousPrompt)result.erase(L"systemPrompt");
    return result;
}
Fields get(Adb const& a,S method){
    return bundle(a.shell(provider+method,8500));
}
Fields visible(Fields const& raw){
    Fields safe;
    for(auto const& f:schema){
        if(!raw.contains(f.name))continue;
        S v=raw.at(f.name);
        if(f.type==L'p')v=v.empty()?L"未设置":L"已设置（保密）";
        if((f.name==L"baseUrl" || f.name==L"mcpUrl") && v.find_first_of(L"@?#")!=S::npos)v=L"地址含私密参数，已隐藏";
        if(f.name==L"systemPrompt") v=redact(v);
        safe.emplace(f.name,v);
    }
    return safe;
}
S validateField(Field const& f,S text){
    text=trim(text);
    require(!text.empty() && text.size()<=8000,L"请输入新值，空白不会覆盖设备设置");
    if(f.name==L"systemPrompt")
        require(!std::regex_search(text,bundleField,std::regex_constants::match_not_bol),
                L"此提示词无法通过旧版接口可靠回读，请在音箱设置页修改");
    for(wchar_t c:text)require((c>=32 && c!=127 && c!=0x2028 && c!=0x2029) ||
        (f.name==L"systemPrompt" && (c=='\r'||c=='\n'||c=='\t')),L"内容含有无效控制字符");
    if(f.type==L'b')require(text==L"true" || text==L"false",L"开关值必须是 true 或 false");
    if(f.type==L'i')text=to_wstring(integer(text,f.min,f.max));
    if(f.type==L'f'){
        static std::wregex number(LR"([0-2](\.[0-9]{1,6})?)");
        require(std::regex_match(text,number) && std::stod(text)<=2,L"温度应为 0 至 2 的小数");
    }
    if(f.name==L"protocol")require(text==L"openai"||text==L"magpie"||text==L"gemini"||text==L"anthropic",L"不支持该协议");
    if(f.name==L"baseUrl"||f.name==L"mcpUrl"){
        static std::wregex url(LR"(https?://[^ /\t?#@]+(/[^ \t?#@]*)?)");
        require(text.size()<=2048&&std::regex_match(text,url),L"请使用不含凭据、查询串或片段的 HTTP(S) 地址");
    }
    if(f.type==L'p')require(text.size()<=4096,L"凭据过长");
    return text;
}
S singleLine(S text){
    text=trim(text);
    require(!text.empty() && text.size()<=200,L"请输入 1 至 200 个字符");
    for(auto c:text)require(c>=32 && c!=127 && c!=0x2028 && c!=0x2029,L"只允许单行文本");
    return text;
}
S version(Adb const& adb,S package){
    auto raw=adb.shell(L"dumpsys package "+package+L" | grep -E 'versionName=|versionCode='; true");
    return match(raw,LR"(versionName=([^\s]+))",L"未读到版本")+L"  ·  "+match(raw,LR"(versionCode=(\d+))",L"—");
}
S boolLabel(Fields const& v,S key){
    auto val=value(v,key);return val==L"true"?L"是":val==L"false"?L"否":L"未知";
}
S statusLine(S text,size_t limit){
    for(auto& c:text)
        if(c<32 || c==0x85 || c==0x2028 || c==0x2029)c=L' ';
    text=trim(redact(text));
    if(text.size()>limit){
        text.resize(limit);
        if(IS_HIGH_SURROGATE(text.back()))text.pop_back();
        text+=L"…";
    }
    return text;
}
int historyNumber(Fields const& fields,S const& key){
    auto text=value(fields,key,L"");
    if(text.empty() || text.size()>9 || text.find_first_not_of(L"0123456789")!=S::npos)return -1;
    return std::stoi(text);
}
S historySize(int bytes){
    if(bytes<1024)return to_wstring(bytes)+L" B";
    if(bytes%1024==0)return to_wstring(bytes/1024)+L" KB";
    wchar_t size[32];
    swprintf_s(size,L"%.1f KB",bytes/1024.0);
    return size;
}
void aiStatus(Adb const& a,Fields& out){
    try{
        auto ping=get(a,L"ping");out[L"ping"]=L"已连接  ·  "+value(ping,L"version");
        auto v=get(a,L"getStatus");
        S running=value(v,L"running");
        out[L"ai"]=running==L"true"?L"运行中":running==L"false"?L"未运行":L"未知";
        auto& status=out[L"status"];
        status=L"语音分流   "+boolLabel(v,L"enabled")+L"      连续对话   "+boolLabel(v,L"continuous")+
           L"      root   "+boolLabel(v,L"rootOk")+L"      实验模式   "+boolLabel(v,L"labOk")+
           L"\n原厂进程   "+statusLine(value(v,L"micoPid"),10)+L"      提醒   "+statusLine(value(v,L"reminderCount"),9)+
           L"      屏保   "+statusLine(value(v,L"screenPhase"),24);
        if(v.contains(L"pcMicHeld") || v.contains(L"manuallyStopped"))
            status+=L"\n电脑占用   "+boolLabel(v,L"pcMicHeld")+L"      手动停止   "+boolLabel(v,L"manuallyStopped");
        if(!value(v,L"lastError",L"").empty())status+=L"\n核心有最近错误，请在音箱端检查";
        status+=L"\n当前状态   "+statusLine(value(v,L"status",L"暂无状态"),72);
        if(v.contains(L"lastTurn")){
            auto turn=statusLine(value(v,L"lastTurn",L"暂无记录"),48);
            status+=L"\n最近一轮   "+turn;
            if(value(v,L"lastTurnOk")==L"false" && turn!=L"暂无记录"){
                auto reason=statusLine(value(v,L"lastTurnReason",L""),24);
                if(!reason.empty() && turn.find(reason)==S::npos)status+=L"（"+reason+L"）";
            }
        }
        int turns=historyNumber(v,L"historyTurns"),bytes=historyNumber(v,L"historyBytes");
        if(turns>=0 && bytes>=0){
            status+=L"\n对话记忆   "+to_wstring(turns)+L" 轮 / "+historySize(bytes);
            int limit=historyNumber(v,L"historyMaxBytes");
            if(limit>0)status+=L"（上限 "+historySize(limit)+L"）";
        }
    }catch(...){out[L"ai"]=L"不可用";if(!out.contains(L"ping"))out[L"ping"]=L"未连接";out[L"status"]=errorText();}
}
}
Fields readConfig(Context const& ctx){
    return visible(get(Adb(ctx),L"getConfig"));
}
Fields changeConfig(Context const& ctx,S key,S value){
    auto it=std::find_if(schema.begin(),schema.end(),[&](auto& f){return key==f.name;});
    require(it!=schema.end(),L"不支持该字段");
    value=validateField(*it,value);
    Adb a(ctx);
    auto current=get(a,L"getConfig");
    require(current.contains(key),key==L"systemPrompt"?L"无法确认提示词边界，已取消修改，请在音箱设置页复核":L"该设备未返回此字段，已取消修改");
    if(key==L"screenStandbyStartMinute"||key==L"screenSleepStartMinute"){
        auto other=key==L"screenStandbyStartMinute"?L"screenSleepStartMinute":L"screenStandbyStartMinute";
        require(current.contains(other) && current[other]!=value,L"屏保和睡眠开始时间不能相同");
    }
    wchar_t type=it->type==L'p'?L's':it->type;
    S arg=key+L":"+type+L":"+value;
    bundle(a.script(S(provider)+L"setConfig --extra "+shellArg(arg)));
    Fields updated;
    try{updated=get(a,L"getConfig");}
    catch(...){fail(L"已提交，回读失败。请重新读取配置确认结果");}
    require(updated.contains(key) && (updated[key]==value || (type==L'f' && std::abs(std::stod(updated[key])-std::stod(value))<0.00001)),
            L"设备回读与提交值不一致，请在音箱检查");
    return visible(updated);
}
Fields device(Context const& ctx,Page page){
    Adb a(ctx);a.online(ctx.autoReconnect);
    Fields out{{L"adb",L"在线"}};
    auto safe=[&](S key,auto fn){
        ctx.test();
        try{out[key]=fn();}catch(...){out[key]=errorText().substr(0,140);}
    };
    if(page!=Page::AI){
        safe(L"model",[&]{return a.shell(L"getprop ro.product.model");});
        safe(L"wake",[&]{auto s=a.shell(L"getprop init.svc.mivpm");return S(s==L"running"?L"运行中":s==L"stopped"?L"已停止":s.empty()?L"未知":s);});
        if(page==Page::Device)safe(L"overlay",[&]{auto s=a.shell(L"appops get com.lx04.mic SYSTEM_ALERT_WINDOW");
            return S(s.find(L": allow")!=S::npos?L"已授权":s.find(L"No operations")!=S::npos||s.find(L"SYSTEM_ALERT_WINDOW:")!=S::npos?L"未授权":L"未知");});
        safe(L"micService",[&]{auto s=a.shell(L"dumpsys activity services com.lx04.mic");static const std::wregex service(LR"(ServiceRecord\{[^\r\n]*com\.lx04\.mic/(?:com\.lx04\.mic)?\.MicService\b)");
            return S(s.empty()?L"未知":std::regex_search(s,service)?L"运行中":L"未运行");});
        safe(L"record",[&]{
            auto s=a.shell(L"for p in $(pidof tinycap); do tr '\\000' ' ' </proc/$p/cmdline; echo; done; true");
            static std::wregex mic(LR"(\btinycap\b[^\n]*\s-d\s+1(\s|$))");
            return S(std::regex_search(s,mic)?L"采集中":s.find(L"denied")!=S::npos?L"未知":L"空闲");
        });
        safe(L"micVersion",[&]{return version(a,L"com.lx04.mic");});
    }
    if(page==Page::Device){
        auto legacyMic=[&]{auto p=out[L"micVersion"].rfind(L"  ·  ");try{return p!=S::npos&&std::stoi(out[L"micVersion"].substr(p+5))<10000;}catch(...){return false;}};
        if(legacyMic()){
            out[L"held"]=out[L"record"]==L"采集中"?L"正在采集":L"旧版无占用接口";
        }else{
            safe(L"held",[&]{
                auto state=a.shell(L"content call --uri content://com.lx04.mic.status/held --method getMicState");
                return S(state.find(L"held=true")!=S::npos?L"电脑已接管":state.find(L"held=false")!=S::npos?L"已释放":L"未知");
            });
        }
        safe(L"system",[&]{
            auto d=a.shell(L"getprop ro.build.version.release; ip -4 addr show wlan0; dumpsys battery; cat /proc/uptime; dumpsys power | grep -E 'mWakefulness=|Display Power: state'; dumpsys window policy | grep -E 'mShowingLockscreen=|mKeyguardShowing='; true");
            return L"Android "+match(d,LR"(^([0-9.]+))")+L"      IPv4   "+match(d,LR"(inet ([0-9.]+)/)")+L"      供电   "+(d.find(L"powered: true")!=S::npos?L"已接入":L"未检测到")+
                L"      电量   "+match(d,LR"(level:\s*(\d+))",L"—")+L"%\n屏幕   "+match(d,LR"((?:mWakefulness|Display Power: state)=(\w+))")+
                L"      锁屏   "+match(d,LR"((?:mShowingLockscreen|mKeyguardShowing)=(\w+))")+
                L"      运行   "+match(d,LR"(\n(\d+)\.\d+ \d+\.)",L"—")+L" 秒";
        });
    }
    if(page==Page::Overview || page==Page::AI){
        safe(L"coreVersion",[&]{return version(a,L"com.lx04.ai");});
        if(page==Page::AI)safe(L"settingsVersion",[&]{return version(a,L"com.lx04.ai.settings");});
        ctx.test();
        if(page==Page::AI)aiStatus(a,out);
        else safe(L"ai",[&]{auto v=value(get(a,L"getStatus"),L"running");
            return S(v==L"true"?L"运行中":v==L"false"?L"未运行":L"未知");});
    }
    return out;
}
std::string screenshot(Context const& ctx){
    auto png=Adb(ctx).call({L"exec-out",L"screencap",L"-p"},9000,true);
    require(png.starts_with("\x89PNG\r\n\x1a\n"),L"未收到有效 PNG 截图");
    return png;
}
S command(Context const& ctx,Command cmd,S value){
    using enum Command;
    Adb a(ctx);
    if(cmd==Connect || cmd==Disconnect){
        if(cmd==Disconnect)return a.text({L"disconnect",ctx.cfg.serial},10000);
        S out;
        try{out=a.text({L"connect",ctx.cfg.serial},10000);}
        catch(Failure const& e){out=e.message;}
        auto lowered=lower(out);
        if(lowered.find(L"failed")!=S::npos || lowered.find(L"cannot")!=S::npos || lowered.find(L"unable")!=S::npos)
            fail(L"无法连接设备 · "+redact(out).substr(0,260));
        try{a.waitOnline(5000);}
        catch(Failure const& e){
            if(lowered.find(L"connected to")!=S::npos)
                fail(L"ADB 已连接但设备尚未就绪 · "+e.message);
            fail(e.message);
        }
        return out.empty()?L"已连接":out;
    }
    a.online();
    if(cmd==Test)return a.shell(L"getprop ro.product.model")+L"  ·  Android "+a.shell(L"getprop ro.build.version.release")+L"  ·  "+ctx.cfg.serial;
    if(cmd>=InstallMic && cmd<=InstallSettings){
        auto files=apkChoices(ctx.cfg,cmd);
        require(std::find(files.begin(),files.end(),value)!=files.end(),L"所选安装包已更改，请重新选择");
        auto path=checked(ctx.cfg.root(),Path(L"android/artifacts")/value);
        require(fs::is_regular_file(path),L"缺少 "+path.wstring());
        auto output=decode(a.call({L"install",L"-r",path.wstring()},90000,false,{},true));
        static std::wregex success(LR"((^|\n)\s*Success\s*($|\n))");
        require(std::regex_search(output,success),L"未收到安装成功回执");
        return path.filename().wstring()+L" 安装完成";
    }
    if(cmd==Firewall){
        S result;
        for(S tool:{L"iptables",L"ip6tables"}){
            result+=tool+L"\n";bool any=false;
            try{
                std::wistringstream raw(a.shell(tool+L" -S"));S line;
                while(std::getline(raw,line))if(line.find(L"LX04_ADB_")!=S::npos||line.find(L"5555")!=S::npos){result+=line+L"\n";any=true;}
                if(!any)result+=L"未发现 5555 规则\n";
            }catch(...){result+=errorText()+L"\n";}
        }
        return result;
    }
    static const std::map<Command,S> shell={
        {Overlay,L"appops set com.lx04.mic SYSTEM_ALERT_WINDOW allow"},
        {MicStart,L"am start-foreground-service -n com.lx04.mic/.MicService"},
        {MicStop,L"am stopservice -n com.lx04.mic/.MicService"},
        {OpenMic,L"am start -n com.lx04.mic/.Main"},{WakeStart,L"start mivpm"},{WakeStop,L"stop mivpm"},
        {SleepScreen,L"input keyevent KEYCODE_SLEEP"},{Home,L"input keyevent KEYCODE_HOME"},
        {OpenAI,L"am start -n com.lx04.ai.settings/.MainActivity"}
    };
    auto invoke=[&](Adb const& client,Command action)->S{
        auto status=client.shell(shell.at(action));
        require(status.find(L"not found")==S::npos && status.find(L"Permission denied")==S::npos,L"设备不支持此操作或权限不足");
        return status.empty()?L"指令已完成，正在刷新状态":status;
    };
    if(cmd==MicRestart){
        Context restart{ctx.cfg};
        Adb guarded(restart);
        ctx.test();
        ctx.protect();
        invoke(guarded,MicStop);
        try{
            ctx.progress(L"已发送停止指令，正在重新启动麦克风服务…");
            Sleep(550);
            return invoke(guarded,MicStart);
        }catch(...){fail(L"停止指令已完成，重新启动未确认。请检查状态并点击「启动麦克风服务」 · "+errorText());}
    }
    if(shell.contains(cmd))return invoke(a,cmd);
    if(cmd==AIClearHistory){
        get(a,L"clearHistory");
        return L"对话记忆已清空";
    }
    if(cmd==Speak||cmd==Quiet){
        JsonObject payload;
        if(cmd==Speak){
            payload.SetNamedValue(L"tts_text",JsonValue::CreateStringValue(singleLine(value)));
            payload.SetNamedValue(L"show_ui",JsonValue::CreateBooleanValue(true));
         }else{
            payload.SetNamedValue(L"for_test",JsonValue::CreateBooleanValue(true));
            for(auto key:{L"nlp",L"tts",L"nlp_execute"})payload.SetNamedValue(key,JsonValue::CreateBooleanValue(false));
            for(auto key:{L"nlp_text",L"uuid"})payload.SetNamedValue(key,JsonValue::CreateStringValue(L""));
        }
        S method=cmd==Speak?L"ai_tts_request":L"ai_service";
        a.script(L"am start -a com.xiaomi.micolauncher.UBUS -n com.xiaomi.micolauncher/.common.schema.SchemaActivity --es path mibrain --es method "+method+L" --es payload "+shellArg(S(payload.Stringify())));
        return L"已发送原厂 TTS 指令，请以设备反馈为准";
    }
    static const std::map<Command,S> actions={{AIStart,L"START"},{AIStop,L"STOP"},{AIReload,L"RELOAD"},{Asr,L"SIMULATE_ASR"}};
    S intent=L"am broadcast -n com.lx04.ai/.ControlReceiver -a com.lx04.ai.action."+actions.at(cmd);
    if(cmd==Asr)intent+=L" --es text "+shellArg(singleLine(value));
    auto receipt=a.script(intent);
    require(receipt.find(L"Broadcast completed: result=-1")==S::npos,
            L"大爱AI 拒绝请求，请检查麦克风占用与服务状态");
    require(std::regex_search(receipt,std::wregex(LR"(Broadcast completed: result=0(,|\s|$))")),L"未收到广播完成回执");
    return L"广播已投递，请以核心状态为准。关闭分流时仅接受停止指令";
}
void deviceTests(){
    auto v=bundle(L"Result: Bundle[{apiKey=hidden, ok=true, model=test, systemPrompt=one, two, extra=untouched}]");
    auto filtered=visible(v);
    require(filtered.size()==2 && filtered[L"apiKey"].find(L"hidden")==S::npos && !filtered.contains(L"systemPrompt"),L"错误返回截断的提示词");
    require(!bundle(L"Bundle[{ok=true, systemPrompt=输出示例, color=blue}]").contains(L"systemPrompt") &&
            !bundle(L"Bundle[{ok=true, systemPrompt=输出示例, model=blue}]").contains(L"systemPrompt"),L"提示词边界有歧义");
    auto prompt=visible(bundle(L"Bundle[{ok=true, systemPrompt=one, two\n第三行}]"));
    require(validateField(schema[4],prompt.at(L"systemPrompt"))==L"one, two\n第三行",L"多行提示词解析失败");
    bool duplicate=false,ambiguous=false;
    try{bundle(L"Bundle[{ok=true, systemPrompt=a, systemPrompt=b}]");}catch(Failure const&){duplicate=true;}
    try{validateField(schema[4],L"one, color=blue");}catch(Failure const&){ambiguous=true;}
    require(duplicate&&ambiguous,L"重复字段或无法回读的提示词未拒绝");
    require(shellArg(L"it's $x")==LR"('it'\''s $x')" && validateField(schema[5],L"640")==L"640",L"参数引用失败");
}
}
