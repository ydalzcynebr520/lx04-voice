#pragma once
#include <winsock2.h>
#include <windows.h>
#undef GetCurrentTime
#include <winrt/base.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <filesystem>
#include <functional>
#include <fstream>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <set>
#include <sstream>
#include <thread>
#include <vector>

namespace lx {
using S = std::wstring;
using V = std::vector<S>;
using Fields = std::map<S,S>;
namespace fs = std::filesystem;
using Path = fs::path;
using std::to_wstring;
using namespace std::chrono_literals;
using Handle = winrt::handle;
struct Failure { S message; };
[[noreturn]] inline void fail(S s) { throw Failure{std::move(s)}; }
inline void require(bool ok,S const& s){ if (!ok) fail(s); }
inline void check(BOOL ok){if(!ok) winrt::throw_last_error();}
S errorText();
S trim(S s);
S lower(S s);
S decode(std::string_view data);
S redact(S text);
S stamp();
S env(wchar_t const* key);
Path executable();
Path dataDir();
Path ensureDataDir();
Path configFile();
Path smokeLogFile();
Path captureDir();
Path smokeOutput(Path const& requested);
Path local();
Path bridgeDir();
Path checked(Path const& root,Path const& rel);
S tail(Path const& file,int count);
S digest(Path const& file);
void atomicWrite(Path const& file,std::string_view data);
int integer(S const& text,int min,int max);
S quote(S const& text);
struct LegacyTray {
    std::function<std::optional<bool>()> read;
    std::function<void(bool)> remove;
};
extern const LegacyTray registryTray;
struct Config {
    S serial=L"192.0.2.10:5555", adb, suite;
    int port=38888;
    void validate() const;
    Path root() const;
    Path adbFile() const;
    Path bridge() const;
    void save() const;
    static Config load(S& warning,LegacyTray const& legacy=registryTray,bool* initialTray=nullptr);
};
struct Startup { bool enabled=false,minimized=true,tray=true; S target; };
Startup startup();
void setStartup(bool on,bool minimized);
bool closeTray();
void setCloseTray(bool enabled);

struct Cancel {
    std::atomic<bool> stop=false;
    void test() const { if(stop) fail(L"已取消操作"); }
};
using Notify = std::function<void(S)>;
struct Context {
    Config cfg;
    std::shared_ptr<Cancel> cancel=std::make_shared<Cancel>();
    Notify progress=[](S){};
    std::function<void()> protect=[]{};
    bool autoReconnect=false;
    void test() const { cancel->test(); }
};
struct Output { DWORD code; std::string bytes,err; };
Output run(Context const&,Path const&,V const&,int timeoutMs,std::string input={},bool stream=false);
struct Process { DWORD pid,parent; S path; };
struct Snapshot {
    std::map<DWORD,Process> processes;
    std::set<DWORD> roots;
    std::set<S> paths;
    void group();
    bool healthy(Path const& expected) const;
};
enum class Service { Check, Start, Stop, Restart, Deploy, Link, Unlink, Status };
Snapshot scan();
Fields bridgeLogin(Config const&);
Fields service(Context const&,Service action);
Path bridgeLogs(Config const&);
Handle bridgeUpdate();
void stopBridge(Context const&);
void bridgeTests();
Fields endpoints();
S captureHint(S const& defaultName);
void checkControlPort(int port);
struct ControlTarget { S address; int port=0; };
Fields udp(Context const&,int action,ControlTarget const& confirmed={});
S audioJob(Context const&,int seconds,bool audio,bool full);
enum class Page { Overview, Audio, Device, AI, Settings };
constexpr int pageCount=int(Page::Settings)+1;
enum class Probe { Bridge, Network, Sound, Device, Login, Preferences, User };
// Zero skips a probe. Settings reads the shortcut once, on entry or explicit refresh.
constexpr ULONGLONG interval(Page page,Probe probe,bool targetReady=true){
    if(!targetReady && (probe==Probe::Network || probe==Probe::Device))return 0;
    bool mic=page==Page::Overview || page==Page::Audio;
    switch(probe){
    case Probe::Bridge: return mic?4000:0;
    case Probe::Network: return mic?6000:0;
    case Probe::Sound: return page==Page::Audio?9000:0;
    case Probe::Device: return page==Page::Overview||page==Page::Device||page==Page::AI?12000:0;
    case Probe::Login: case Probe::Preferences: return page==Page::Settings?UINT64_MAX:0;
    default: return 0;
    }
}
enum class Command {
    Connect, Disconnect, Test, Overlay, MicStart, MicStop, MicRestart, OpenMic,
    WakeStart, WakeStop, SleepScreen, Home, Firewall, OpenAI, AIStart, AIStop,
    AIReload, AIClearHistory, Asr, Speak, Quiet, InstallMic, InstallCore, InstallSettings
};
struct Field { S name,label; wchar_t type; int min=0,max=0; };
extern const std::vector<Field> schema;
V apkChoices(Config const& cfg,Command op);
bool nativeBridge(Path const& path);
struct MicLease { Handle global,local; MicLease(); };
Fields device(Context const&,Page);
S command(Context const&,Command,S value={});
std::string screenshot(Context const&);
Fields readConfig(Context const&);
Fields changeConfig(Context const&,S key,S value);
void protocolTests();
void deviceTests();
void coreTests();
}
