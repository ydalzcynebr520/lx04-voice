#pragma once
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <objbase.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <memory>
#include <optional>
#include <stdexcept>
#include <string>
#include <vector>

namespace lx {
using std::string;
using std::wstring;
using std::vector;
using std::to_string;
using std::to_wstring;
using Tick = ULONGLONG;
inline Tick now() { return GetTickCount64(); }
inline DWORD remaining(Tick deadline, Tick t = now()) {
    return deadline <= t ? 0 : static_cast<DWORD>(std::min<Tick>(deadline - t, INFINITE - 1));
}
[[noreturn]] inline void fail(string message, DWORD code) {
    char hex[16];
    sprintf_s(hex, "0x%08lX", code);
    throw std::runtime_error(message + " (" + hex + ")");
}
inline void check(HRESULT h, const char* what) { if (FAILED(h)) fail(what, h); }
struct Close { void operator()(HANDLE h) const { if (h != INVALID_HANDLE_VALUE) CloseHandle(h); } };
using Handle = std::unique_ptr<void, Close>;
inline Handle event(bool manual = true) {
    Handle h(CreateEventW(nullptr, manual, FALSE, nullptr));
    if (!h) fail("CreateEvent", GetLastError());
    return h;
}
inline bool signaled(HANDLE h) { return h && WaitForSingleObject(h, 0) == WAIT_OBJECT_0; }
struct Socket {
    SOCKET fd;
    explicit Socket(SOCKET s) : fd(s) { if (fd == INVALID_SOCKET) fail("socket", WSAGetLastError()); }
    ~Socket() { closesocket(fd); }
    Socket(const Socket&) = delete;
};
struct Com {
    Com() { check(CoInitializeEx(nullptr, COINIT_MULTITHREADED), "CoInitializeEx"); }
    ~Com() { CoUninitialize(); }
};
struct Winsock {
    Winsock() {
        WSADATA data;
        if (int err = WSAStartup(MAKEWORD(2, 2), &data)) fail("WSAStartup", err);
    }
    ~Winsock() { WSACleanup(); }
};
wstring env(const wchar_t* key);
wstring folder();
void requireStorage();
void log(const string& message, bool error = false);
void output(const string& line, bool error = false);
string utf8(const wstring& text);

// Only the CLI test binary gets a separate namespace, including its stop event.
#ifdef LX04_TEST_CLI
constexpr wchar_t daemonName[] = L"Local\\LX04MicTestDaemon";
constexpr wchar_t ownerName[] = L"Global\\LX04MicTestOwner";
constexpr wchar_t stopName[] = L"Local\\LX04MicTestStop";
constexpr wchar_t imageName[] = L"lx04-test-mic.exe";
constexpr wchar_t markerName[] = L"Global\\LX04MicTestNative.";
constexpr wchar_t logName[] = L"Local\\LX04MicTestLog";
#else
constexpr wchar_t daemonName[] = L"Local\\LX04MicBridgeDaemon";
constexpr wchar_t ownerName[] = L"Global\\LX04MicBridgeOwner";
constexpr wchar_t stopName[] = L"Local\\LX04MicNativeStop";
constexpr wchar_t imageName[] = L"lx04-mic.exe";
constexpr wchar_t markerName[] = L"Global\\LX04MicNative.";
constexpr wchar_t logName[] = L"Local\\LX04MicBridgeLog";
#endif
struct Lease {
    Handle global, local;
    bool acquire(const wchar_t* shared = ownerName, const wchar_t* compat = daemonName);
};
struct Process { DWORD pid, parent; wstring path; };
vector<DWORD> roots(const vector<Process>& rows);
vector<DWORD> legacy(const wchar_t* image = imageName);
bool mutexPresent(const wchar_t* name);
Handle identify();

enum class Mode { automatic, ping, on, off, simulate, local, hardware, status, stop, help };
struct Options {
    Mode mode = Mode::automatic;
    bool adb = false, noAudio = false;
    wstring path, serial, peer;
    DWORD debounce = 1200, retry = 3000, poll = 2000, simulate = 0, linger = 0;
    USHORT port = 38888;
};
Options parse(int argc, wchar_t** argv);

enum Action : BYTE { On = 1, Off = 2, Ping = 3 };
using Packet = std::array<BYTE, 37>;
using Reply = std::array<BYTE, 38>;
Packet request(Action action, const std::array<BYTE, 12>& token);
Reply ack(const Packet& p, BYTE status = 0);
bool valid(const Packet& p, const BYTE* data, int length);
bool unicast(ULONG ip);
bool addResponder(ULONG& found, ULONG src);
bool adbSuccess(string response);
string runAdb(const wstring& path, const vector<wstring>& args, HANDLE cancel, DWORD timeout = 8000,
              bool* launched = nullptr);

class Control {
    Options options;
    ULONG pinned = 0;
    wstring adbPath;
    ULONG discover(HANDLE cancel, bool release);
    void adbSend(Action action, HANDLE cancel);
public:
    explicit Control(const Options& o) : options(o) {}
    // Set before the first state-changing send, including the ambiguous ACK-loss case.
    bool pending = false;
    void prepare(HANDLE cancel);
    void send(Action action, HANDLE cancel = nullptr);
    bool release() noexcept;
};

constexpr unsigned packetBytes = 320, frames = packetBytes * 2, rate = 16000;
struct Decoder {
    int value = 0, index = 0;
    short sample(int code);
};
struct AudioStats {
    Tick first = 0, last = 0, gap = 0;
    unsigned packets = 0, peak = 0, underruns = 0, drops = 0;
};
class Buffer {
    static constexpr size_t capacity = frames * 10;
    std::array<short, capacity> pcm{};
    std::array<BYTE, packetBytes> partial{};
    size_t used = 0, head = 0, count = 0;
    Decoder decoder;
    bool playing = false;
public:
    AudioStats stats;
    void feed(const BYTE* bytes, size_t n, Tick arrival);
    void render(short* out, size_t n);
    size_t available() const { return count; }
};
std::array<BYTE, 8> timestamp(uint64_t seconds);
struct Devices { wstring endpoint; uint64_t address; };
wstring cable();
uint64_t speaker();
struct Sink {
    virtual HANDLE ready() const = 0;
    virtual void start(Buffer& b) = 0;
    virtual bool write(Buffer& b) = 0;
    virtual ~Sink() = default;
};
std::unique_ptr<Sink> renderer(const wstring& id);
struct StreamProgress {
    Handle wake = event(false);
    std::atomic<Tick> connected{0}, packet{0}, rendering{0};
    void mark(std::atomic<Tick>& slot, Tick t) { slot.store(t); SetEvent(wake.get()); }
    void report(Tick detect);
};
AudioStats stream(SOCKET s, const sockaddr* addr, int len, Sink& sink, HANDLE stop, DWORD duration = 0,
                  std::atomic_bool* stable = nullptr, StreamProgress* progress = nullptr);
class Session {
    Handle cancel = event(), worker;
    Devices devices;
    DWORD duration;
    static unsigned __stdcall run(void* arg);
public:
    string error;
    StreamProgress progress;
    std::atomic_bool stable{false};
    AudioStats stats;
    explicit Session(Devices devices, DWORD ms = 0);
    HANDLE thread() const { return worker.get(); }
    void requestStop() { SetEvent(cancel.get()); }
    void stop();
    ~Session() { stop(); }
};

bool cableOutputLabel(const wchar_t* name) noexcept;
class Monitor {
    friend void sessionTests();
    struct Impl;
    std::unique_ptr<Impl> impl;
public:
    explicit Monitor(bool observe = true);
    ~Monitor();
    bool busy();
    HANDLE changed() const;
    void invalidate();
    DWORD watchdog(DWORD requested) const;
};
inline bool application(bool active, HRESULT system, DWORD pid) {
    return active && system == S_FALSE && pid != 0 && pid != GetCurrentProcessId();
}

// The main loop is the sole writer. All deadlines use the same monotonic millisecond clock.
enum class Task { wait, activate, release };
enum class Release { idle, unknownGrace, link, reset, stop, startup };
const char* reasonName(Release reason);
string timing(const char* stage, Tick detect, Tick at);
struct Switch {
    DWORD debounce, retry;
    DWORD linger = 0;
    bool active = false, pending = false;
    unsigned failures = 0, ons = 0, offs = 0;
    Tick retryAt = 0, due = 0, activated = 0, offDeadline = 0;
    std::optional<Tick> since, unknown, uncertainUntil;
    Release reason = Release::idle;
    void clearTimers();
    Task sample(std::optional<bool> busy, Tick t, bool lost = false);
    bool controlOnly = false;
    void started(Tick t, bool noAudio = false);
    void finished(Tick t, bool failed, bool offPending);
};
void vectors();
int execute(const Options& o, HANDLE stop);
} // namespace lx
