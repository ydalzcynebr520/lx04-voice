#include "core.h"
#include <winrt/Windows.Data.Json.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <bcrypt.h>
#include <cmath>
#include <regex>
namespace lx {
using namespace winrt::Windows::Data::Json;
S errorText() {
    try { throw; }
    catch(Failure const& ex){return ex.message;}
    catch(winrt::hresult_error const& e){return S(e.message())+L" ("+to_wstring(e.code().value)+L")";}
    catch(fs::filesystem_error const& e){return L"文件操作失败 · "+e.path1().wstring()+L" ("+to_wstring(e.code().value())+L")";}
    catch(std::exception const& e){return decode(e.what());}
    catch(...){return L"操作异常，请重试";}
}
S trim(S s) {
    auto start=s.find_first_not_of(L" \t\r\n\ufeff");
    return start==S::npos ? S() : s.substr(start,s.find_last_not_of(L" \t\r\n")-start+1);
}
S lower(S s){ CharLowerBuffW(s.data(),static_cast<DWORD>(s.size())); return s; }
S decode(std::string_view data){
    if(data.empty()) return {};
    int n=MultiByteToWideChar(CP_UTF8,0,data.data(),(int)data.size(),nullptr,0);
    S text(n,0);
    MultiByteToWideChar(CP_UTF8,0,data.data(),(int)data.size(),text.data(),n);
    return text;
}
S redact(S text) {
    // Omit whole suspect lines, including the rest of a potentially malformed Bundle.
    S out, line;
    std::wistringstream lines(text);
    while(std::getline(lines,line)) {
        S test=lower(line);
        bool secret=false;
        for(auto word:{L"apikey",L"api_key",L"api-key",L"api key",L"token",L"authorization",
                       L"bearer ",L"password",L"secret",L"sk-",L"key=",L"bundle[",L"cookie:",L"://"})
            if(test.find(word)!=S::npos) {secret=true;break;}
        if(!out.empty()) out+=L"\n";
        out+=secret ? L"[已隐藏可能含有凭据的内容]" : line;
    }
    return out;
}
S stamp(){
    SYSTEMTIME t;GetLocalTime(&t);
    wchar_t b[16];swprintf_s(b,L"%02u:%02u:%02u",t.wHour,t.wMinute,t.wSecond);return b;
}
S env(wchar_t const* key){
    S buf(32768,0);auto n=GetEnvironmentVariableW(key,buf.data(),(DWORD)buf.size());
    return n && n<buf.size()? buf.substr(0,n):S();
}
Path executable(){
    wchar_t buf[32768]{};auto n=GetModuleFileNameW(nullptr,buf,32768);
    check(n!=0 && n<32768);return Path(buf).lexically_normal();
}
Path local(){Path p=env(L"LOCALAPPDATA");require(p.is_absolute(),L"LOCALAPPDATA 不可用");return p;}
Path bridgeDir(){return checked(dataDir(),L"bridge");}
Path checked(Path const& root,Path const& rel){
    require(root.is_absolute() && !rel.has_root_path(),L"路径无效");
    auto p=root;
    for(auto const& part:rel){
        S name=part.wstring();
        require(!name.empty() && name!=L"." && name!=L".." && name.find(L':')==S::npos &&
                name.back()!=L'.' && name.back()!=L' ',L"不支持的目录项");
        p/=part;
        auto attr=GetFileAttributesW(p.c_str());
        require(attr==INVALID_FILE_ATTRIBUTES || !(attr&FILE_ATTRIBUTE_REPARSE_POINT),L"拒绝重定向路径 · "+p.wstring());
    }
    return p;
}
Path dataDir(){return checked(executable().parent_path(),L"data");}
Path ensureDataDir(){
    auto dir=dataDir();
    try{fs::create_directories(dir);}
    catch(...){fail(L"无法创建程序数据目录，请检查写入权限 · "+dir.wstring()+L" · "+errorText());}
    require(fs::is_directory(dataDir()),L"程序数据路径不是目录 · "+dir.wstring());
    return dir;
}
Path configFile(){return checked(dataDir(),L"config.json");}
Path smokeLogFile(){return checked(dataDir(),L"logs/LX04Manager-smoke-test.log");}
Path captureDir(){return checked(dataDir(),L"capture");}
static Path outputUnder(Path const& app,Path const& requested){
    require(!requested.empty(),L"冒烟输出路径为空");
    auto output=fs::absolute(requested).lexically_normal();
    if(!output.has_filename())output=output.parent_path();
    auto under=[&](Path const& root)->Path{
        auto prefix=lower(root.wstring())+L"\\";
        if(!lower(output.wstring()).starts_with(prefix))return {};
        return checked(root,output.wstring().substr(prefix.size()));
    };
    if(auto file=under(checked(app,L"data"));!file.empty())return file;
    // Development output is tied to the packaged EXE's project checkout, never to --suite-root.
    auto repo=app.parent_path().parent_path().parent_path();
    if(lower(app.wstring())==lower((repo/L"pc/artifacts/LX04Manager").make_preferred().wstring())){
        auto build=checked(repo,L"build");
        if(fs::is_regular_file(repo/L"build.ps1"))
            if(auto file=under(build);!file.empty())return file;
    }
    fail(L"冒烟日志和截图仅允许写入程序 data 或所属项目的 build 目录");
}
Path smokeOutput(Path const& requested){return outputUnder(executable().parent_path(),requested);}
void atomicWrite(Path const& file,std::string_view data){
    fs::create_directories(file.parent_path());
    Path tmp=file.wstring()+L"."+to_wstring(GetCurrentProcessId())+L".tmp";
    winrt::file_handle h{CreateFileW(tmp.c_str(),GENERIC_WRITE,0,nullptr,CREATE_NEW,FILE_ATTRIBUTE_NORMAL,nullptr)};
    if(!h) winrt::throw_last_error();
    try {
        DWORD n=0;
        check(WriteFile(h.get(),data.data(),(DWORD)data.size(),&n,nullptr) && n==data.size());
        check(FlushFileBuffers(h.get())); h.close();
        check(MoveFileExW(tmp.c_str(),file.c_str(),MOVEFILE_REPLACE_EXISTING|MOVEFILE_WRITE_THROUGH));
    }catch(...){h.close();DeleteFileW(tmp.c_str());throw;}
}
S tail(Path const& file,int count){
    winrt::file_handle h{CreateFileW(file.c_str(),GENERIC_READ,FILE_SHARE_READ|FILE_SHARE_WRITE|FILE_SHARE_DELETE,
        nullptr,OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr)};
    if(!h)return L"尚无可读文件 · "+file.filename().wstring();
    BY_HANDLE_FILE_INFORMATION info{};check(GetFileInformationByHandle(h.get(),&info));
    require(!(info.dwFileAttributes&FILE_ATTRIBUTE_REPARSE_POINT),L"拒绝重定向日志文件");
    LARGE_INTEGER size{},offset{};check(GetFileSizeEx(h.get(),&size));
    auto n=(DWORD)std::min<LONGLONG>(size.QuadPart,512*1024);
    offset.QuadPart=size.QuadPart-n;check(SetFilePointerEx(h.get(),offset,nullptr,FILE_BEGIN));
    std::string raw(n,0);DWORD got=0;
    check(ReadFile(h.get(),raw.data(),n,&got,nullptr));raw.resize(got);
    if(offset.QuadPart>0){
        auto newline=raw.find('\n');
        if(newline==std::string::npos)return L"日志行过长，已省略";
        raw.erase(0,newline+1);
    }
    while(!raw.empty() && (raw.back()=='\r'||raw.back()=='\n'))raw.pop_back();
    size_t start=raw.size();
    while(start>0 && count>0) {if(raw[--start]=='\n' && --count==0){++start;break;}}
    return redact(trim(decode(std::string_view(raw).substr(start))));
}
static S hex(BYTE const* p,size_t n){
    S out;auto digits=L"0123456789abcdef";
    for(size_t i=0;i<n;i++){out+=digits[p[i]>>4];out+=digits[p[i]&15];}return out;
}
S digest(Path const& f){
    std::ifstream in(f,std::ios::binary);require(bool(in),L"不能读取 "+f.wstring());
    BCRYPT_HASH_HANDLE h{};
    require(BCryptCreateHash(BCRYPT_SHA256_ALG_HANDLE,&h,nullptr,0,nullptr,0,0)>=0,L"无法初始化 SHA-256");
    struct Release{ BCRYPT_HASH_HANDLE h; ~Release(){BCryptDestroyHash(h);} } cleanup{h};
    std::vector<BYTE> buf(256*1024);
    while(in){
        in.read((char*)buf.data(),buf.size());
        require(BCryptHashData(h,buf.data(),(ULONG)in.gcount(),0)>=0,L"摘要计算失败");
    }
    BYTE sum[32];require(in.eof() && BCryptFinishHash(h,sum,32,0)>=0,L"文件读取失败");
    return hex(sum,32);
}
int integer(S const& text,int min,int max){
    S msg=L"请输入 "+to_wstring(min)+L" 至 "+to_wstring(max)+L" 的整数";
    require(!text.empty() && text.size()<=9 && text.find_first_not_of(L"0123456789")==S::npos,msg);
    auto x=std::stoi(text);require(x>=min && x<=max,msg);return x;
}
static bool validPath(S const& s){
    if(s.empty())return true;
    if(s.size()>1024 || s.size()<3 || !iswalpha(s[0]) || s[1]!=L':' ||
       (s[2]!=L'\\' && s[2]!=L'/') || s.find_first_of(L":\"<>|?*",2)!=S::npos)return false;
    for(auto c:s)if(c<32)return false;
    for(auto const& part:Path(s))if(part==L"..")return false;
    return true;
}
void Config::validate() const {
    static std::wregex serialRule(LR"([a-zA-Z0-9_\[][a-zA-Z0-9_.:\[\]-]{0,127})");
    require(std::regex_match(serial,serialRule),L"设备序列号无效，例如 192.0.2.10:5555");
    require(port>0 && port<=65535,L"UDP 控制端口范围为 1 至 65535");
    require(validPath(adb) && (adb.empty()||lower(Path(adb).filename().wstring())==L"adb.exe"),L"请输入本机 adb.exe 绝对路径或留空");
    require(validPath(suite),L"项目根目录应为本机绝对路径");
}
Path Config::root() const {
    S path=suite.empty()?env(L"LX04_SUITE_ROOT"):suite;
    if(!path.empty()){require(validPath(path),L"LX04_SUITE_ROOT 无效");return Path(path).lexically_normal();}
    auto bin=executable().parent_path();
    return bin.parent_path().parent_path().parent_path();
}
Path Config::adbFile() const {
    if(!adb.empty()){require(fs::is_regular_file(adb),L"未找到设置中的 adb.exe");return adb;}
    V files{env(L"LX04_ADB")};
    std::wistringstream paths(env(L"PATH"));S dir;
    while(std::getline(paths,dir,L';'))if(validPath(dir)&&!dir.empty())files.push_back((Path(dir)/L"adb.exe").wstring());
    for(auto rel:{L"Android\\Sdk\\platform-tools\\adb.exe",L"AndroidTools\\platform-tools\\adb.exe"})
        files.push_back((local()/rel).wstring());
    for(auto& item:files){
        std::error_code ec;
        if(validPath(item)&&lower(Path(item).filename().wstring())==L"adb.exe"&&fs::is_regular_file(item,ec))return item;
    }
    fail(L"未找到 adb.exe，请在设置指定路径");
}
constexpr auto runKey=LR"(Software\Microsoft\Windows\CurrentVersion\Run)";
constexpr auto appKey=LR"(Software\LX04Suite\Manager)";
constexpr auto runName=L"LX04Manager";
static void regCheck(LSTATUS status){if(status!=ERROR_SUCCESS)winrt::throw_hresult(HRESULT_FROM_WIN32(status));}
static std::optional<bool> readLegacyTray(){
    DWORD b=1,n=sizeof b;
    auto rc=RegGetValueW(HKEY_CURRENT_USER,appKey,L"CloseToTray",RRF_RT_REG_DWORD,nullptr,&b,&n);
    if(rc==ERROR_FILE_NOT_FOUND || rc==ERROR_PATH_NOT_FOUND)return {};
    regCheck(rc);return b!=0;
}
static void removeLegacyTray(bool expected){
    HKEY key{};
    auto rc=RegOpenKeyExW(HKEY_CURRENT_USER,appKey,0,KEY_QUERY_VALUE|KEY_SET_VALUE,&key);
    if(rc==ERROR_FILE_NOT_FOUND || rc==ERROR_PATH_NOT_FOUND)return;
    regCheck(rc);
    struct Close{HKEY key;~Close(){RegCloseKey(key);}} close{key};
    require(readLegacyTray()==expected,L"旧托盘设置已变化，已保留");
    regCheck(RegDeleteValueW(key,L"CloseToTray"));
    DWORD children=0,values=0;
    regCheck(RegQueryInfoKeyW(key,nullptr,nullptr,nullptr,&children,nullptr,nullptr,&values,nullptr,nullptr,nullptr,nullptr));
    if(!children&&!values)regCheck(RegDeleteKeyW(HKEY_CURRENT_USER,appKey));
}
const LegacyTray registryTray{readLegacyTray,removeLegacyTray};

// Serialize reads, migrations and saves within this session. Copies share the legacy file and HKCU value.
struct ConfigLock {
    Handle mutex{CreateMutexW(nullptr,FALSE,L"Local\\LX04ManagerPortableConfig")};
    winrt::file_handle writer;
    ConfigLock(){
        if(!mutex)winrt::throw_last_error();
        auto rc=WaitForSingleObject(mutex.get(),5000);
        require(rc==WAIT_OBJECT_0||rc==WAIT_ABANDONED,L"程序配置正由其他实例更新，请稍后重试");
    }
    // The same portable directory may also be open in another Windows session.
    void forWrite(){
        auto file=checked(ensureDataDir(),L"config.json.lock");
        auto until=GetTickCount64()+5000;
        do{
            writer.attach(CreateFileW(file.c_str(),GENERIC_WRITE|DELETE,0,nullptr,CREATE_NEW,
                FILE_ATTRIBUTE_TEMPORARY|FILE_FLAG_DELETE_ON_CLOSE|FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
            if(writer)return;
            auto code=GetLastError();
            if(code!=ERROR_FILE_EXISTS && code!=ERROR_SHARING_VIOLATION && code!=ERROR_ACCESS_DENIED)
                winrt::throw_hresult(HRESULT_FROM_WIN32(code));
            Sleep(30);
        }while(GetTickCount64()<until);
        fail(L"无法锁定配置文件，请检查目录权限或稍后重试 · "+file.wstring());
    }
    ~ConfigLock(){writer.close();ReleaseMutex(mutex.get());}
};
constexpr DWORD maxConfigBytes=1024*1024;
static JsonObject readJson(Path const& file,bool repair=false,winrt::file_handle* imported=nullptr){
    // Keep the original open until commit. Delete by handle so a replacement cannot be removed.
    winrt::file_handle h{CreateFileW(file.c_str(),GENERIC_READ|(imported?DELETE:0),
        FILE_SHARE_READ|(imported?0:FILE_SHARE_DELETE),nullptr,OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr)};
    if(!h){
        auto code=GetLastError();
        fail(L"无法打开配置文件，请检查权限或文件占用 · "+file.wstring()+L" ("+to_wstring(code)+L")");
    }
    BY_HANDLE_FILE_INFORMATION info{};check(GetFileInformationByHandle(h.get(),&info));
    require(!(info.dwFileAttributes&FILE_ATTRIBUTE_REPARSE_POINT),L"拒绝重定向配置文件 · "+file.wstring());
    require(!info.nFileSizeHigh&&info.nFileSizeLow<=maxConfigBytes,L"配置文件过大 · "+file.wstring());
    std::string raw(info.nFileSizeLow,0);DWORD n=0;
    require(ReadFile(h.get(),raw.data(),info.nFileSizeLow,&n,nullptr)&&n==info.nFileSizeLow,L"配置读取不完整 · "+file.wstring());
    JsonObject j{nullptr};
    if(!MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,raw.data(),(int)n,nullptr,0) ||
       !JsonObject::TryParse(trim(decode(raw)),j)){
        if(repair)return JsonObject(); // Only an explicit connection save can replace broken JSON.
        fail(L"配置文件不是有效的 UTF-8 JSON · "+file.wstring());
    }
    if(imported)*imported=std::move(h);
    return j;
}
static Config connection(JsonObject const& j){
    Config c;
    if(j.HasKey(L"serial"))c.serial=trim(S(j.GetNamedString(L"serial")));
    if(j.HasKey(L"adb_path"))c.adb=trim(S(j.GetNamedString(L"adb_path")));
    if(j.HasKey(L"suite_root"))c.suite=trim(S(j.GetNamedString(L"suite_root")));
    if(j.HasKey(L"control_port")){
        double n=j.GetNamedNumber(L"control_port");
        require(n>=1 && n<=65535 && std::floor(n)==n,L"端口无效");c.port=int(n);
    }
    c.validate();return c;
}
static bool trayValue(JsonObject const& j){
    if(!j.HasKey(L"close_to_tray"))return true;
    require(j.GetNamedValue(L"close_to_tray").ValueType()==JsonValueType::Boolean,L"配置 close_to_tray 必须是布尔值");
    return j.GetNamedBoolean(L"close_to_tray");
}
static void storeConfig(JsonObject const& j,Config const& c,bool tray){
    c.validate();
    j.SetNamedValue(L"serial",JsonValue::CreateStringValue(c.serial));
    j.SetNamedValue(L"adb_path",JsonValue::CreateStringValue(c.adb));
    j.SetNamedValue(L"suite_root",JsonValue::CreateStringValue(c.suite));
    j.SetNamedValue(L"control_port",JsonValue::CreateNumberValue(c.port));
    j.SetNamedValue(L"close_to_tray",JsonValue::CreateBooleanValue(tray));
    auto bytes=winrt::to_string(j.Stringify());
    require(bytes.size()<=maxConfigBytes,L"保存后的配置超过 1 MB");
    auto file=configFile();
    try{
        atomicWrite(file,bytes);
        auto saved=readJson(configFile());
        require(winrt::to_string(saved.Stringify())==bytes,L"配置回读验证失败");
    }catch(...){fail(L"无法保存程序配置，请检查写入权限 · "+file.wstring()+L" · "+errorText());}
}
static Config loadSettings(S& warning,LegacyTray const& legacy,bool* initialTray,std::optional<bool> trayChange){
    ConfigLock lock;
    warning.clear();
    auto file=configFile();
    bool existing=fs::exists(file);
    std::optional<bool> previous;
    if(!trayChange)try{previous=legacy.read();}
    catch(...){
        if(!existing)fail(L"无法读取旧托盘设置，未迁移 · "+errorText());
        warning=L"无法检查旧托盘设置 · "+errorText();
    }
    JsonObject j;
    Path old;
    winrt::file_handle imported;
    if(!existing)old=checked(local(),L"LX04Suite/config.json");
    if(trayChange || previous || (!existing&&fs::exists(old)))lock.forWrite();
    // Recheck after acquiring the writer lock. Another session may have imported it.
    existing=fs::exists(file);
    if(existing)j=readJson(file);
    else if(lock.writer && !old.empty() && fs::exists(old))j=readJson(old,false,&imported);
    Config c;bool tray;
    try{c=connection(j);tray=trayValue(j);}
    catch(...){fail(L"配置字段无效 · "+(existing?file:old).wstring()+L" · "+errorText());}
    if(trayChange || imported || (previous && !j.HasKey(L"close_to_tray"))){
        tray=trayChange.value_or(previous.value_or(tray));
        storeConfig(j,c,tray);
    }
    if(initialTray)*initialTray=tray;
    // Only dispose of a file that this call actually imported. A pre-existing portable
    // config may belong to a different installation than the user's legacy file.
    try{
        if(imported){
            FILE_DISPOSITION_INFO remove{TRUE};
            check(SetFileInformationByHandle(imported.get(),FileDispositionInfo,&remove,sizeof remove));
            imported.close();
            auto parent=old.parent_path();
            if(!RemoveDirectoryW(parent.c_str()) && GetLastError()!=ERROR_DIR_NOT_EMPTY)winrt::throw_last_error();
        }
        if(previous)legacy.remove(*previous);
    }catch(...){warning=L"已使用便携配置，旧设置未完全清理 · "+errorText();}
    return c;
}
Config Config::load(S& warning,LegacyTray const& legacy,bool* initialTray){
    return loadSettings(warning,legacy,initialTray,{});
}
void Config::save() const{
    ConfigLock lock;lock.forWrite();
    auto file=configFile();
    auto j=fs::exists(file)?readJson(file,true):JsonObject();
    storeConfig(j,*this,j.GetNamedBoolean(L"close_to_tray",true));
}
bool closeTray(){
    ConfigLock lock;
    auto file=configFile();
    return !fs::exists(file)||trayValue(readJson(file));
}
static void writeTray(bool enabled){
    S warning;
    loadSettings(warning,registryTray,nullptr,enabled);
}
static S loginCommand(bool minimized){
    return quote(executable().wstring())+(minimized?L" --minimized":L"");
}
static S readLogin(){
    wchar_t buf[32768]{};DWORD n=sizeof buf;
    auto rc=RegGetValueW(HKEY_CURRENT_USER,runKey,runName,RRF_RT_REG_SZ,nullptr,buf,&n);
    if(rc==ERROR_FILE_NOT_FOUND || rc==ERROR_PATH_NOT_FOUND)return {};
    regCheck(rc);return buf;
}
static void writeLogin(S const& cmd){
    if(!cmd.empty()){
        regCheck(RegSetKeyValueW(HKEY_CURRENT_USER,runKey,runName,REG_SZ,cmd.c_str(),(DWORD)(cmd.size()+1)*2));
    }else{
        auto result=RegDeleteKeyValueW(HKEY_CURRENT_USER,runKey,runName);
        if(result!=ERROR_FILE_NOT_FOUND)regCheck(result);
    }
}
struct Preferences {
    std::function<S()> readLogin;
    std::function<bool()> readTray;
    std::function<void(S const&)> login;
    std::function<void(bool)> tray;
    Startup get() const {
        Startup s;
        s.target=readLogin();s.tray=readTray();
        auto cmd=lower(s.target);
        s.enabled=cmd==lower(loginCommand(false))||cmd==lower(loginCommand(true));
        s.minimized=!s.enabled||cmd==lower(loginCommand(true));
        return s;
    }
    void setLogin(bool on,bool minimized) const {
        S cmd=on?loginCommand(minimized):L"";
        require(cmd.size()<260,L"登录自启动命令过长，请缩短程序目录");
        login(cmd);
        require(readLogin()==cmd,L"登录自启动项验证失败");
    }
    void setTray(bool enabled) const {
        tray(enabled);
        require(readTray()==enabled,L"关闭行为设置验证失败");
    }
};
static const Preferences userPrefs{readLogin,closeTray,writeLogin,writeTray};
Startup startup(){return userPrefs.get();}
void setStartup(bool on,bool minimized){userPrefs.setLogin(on,minimized);}
void setCloseTray(bool enabled){userPrefs.setTray(enabled);}
S quote(S const& value){
    S arg=L"\"";size_t back=0;
    for(auto c:value){
        if(c==L'\\'){++back;continue;}
        arg.append(c==L'"'?back*2+1:back,L'\\');back=0;arg+=c;
    }
    arg.append(back*2,L'\\');arg+=L'"';return arg;
}
void coreTests(){
    auto dir=executable().parent_path()/L"data";
    require(dataDir()==dir && configFile()==dir/L"config.json" &&
            smokeLogFile()==dir/L"logs/LX04Manager-smoke-test.log" && captureDir()==dir/L"capture",
            L"程序数据目录或冒烟默认输出位置错误");
    require(smokeOutput(smokeLogFile())==smokeLogFile() && smokeOutput(captureDir())==captureDir(),L"默认冒烟路径被拒绝");
    for(auto const& bad:{dir/L"../outside.log",dir.parent_path()/L"data-old/test.log",dir/L"logs/test:stream"}){
        bool refused=false;
        try{smokeOutput(bad);}catch(Failure const&){refused=true;}
        require(refused,L"未拒绝越界的冒烟输出");
    }
    Config c;c.validate();
    c.serial=L"x;unsafe";bool caught=false;
    try{c.validate();}catch(Failure const&){caught=true;}
    require(caught && redact(L"apiKey=private").find(L"private")==S::npos,L"输入校验失败");
    Snapshot s;
    s.processes={{42,{42,1,L"X"}},{43,{43,42,L"x"}}};s.group();
    require(s.healthy(L"x") && s.roots.size()==1,L"父子合并失败");
    s.processes[44]={44,1,L"X"};s.group();require(s.roots.size()==2&&!s.healthy(L"x"),L"重复检测失败");
    s.processes.erase(44);s.processes[43].path=L"Y";s.group();require(s.roots.size()==2&&!s.healthy(L"x"),L"路径验证失败");
    require(loginCommand(false)==quote(executable().wstring())&&loginCommand(true)==loginCommand(false)+L" --minimized"&&
            S(runName)==L"LX04Manager"&&loginCommand(true).find(L"LX04 Mic.lnk")==S::npos,L"管理中心登录命令错误");
    Startup memory;
    Preferences prefs{[&]{return memory.target;},[&]{return memory.tray;},
                      [&](S const& cmd){memory.target=cmd;},[&](bool on){memory.tray=on;}};
    require(!prefs.get().enabled&&prefs.get().tray&&prefs.get().minimized,L"默认启动设置异常");
    memory.target=L"\"D:\\moved\\LX04Manager.exe\" --minimized";
    require(!prefs.get().enabled && !prefs.get().target.empty(),L"未识别失效登录项");
    prefs.setLogin(true,true);prefs.setTray(false);
    require(prefs.get().enabled&&prefs.get().minimized&&!prefs.get().tray,L"最小化登录设置异常");
    prefs.setLogin(true,false);
    require(prefs.get().enabled&&!prefs.get().minimized&&!prefs.get().tray,L"常规登录设置异常");
    prefs.setLogin(false,false);prefs.setTray(true);
    require(!prefs.get().enabled&&prefs.get().tray,L"关闭登录自启动设置异常");
    bridgeTests();
    require(digest(executable()).size()==64,L"SHA-256 失败");
    extern void decoderTests();decoderTests();protocolTests();deviceTests();
}
}
