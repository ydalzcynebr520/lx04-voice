#include "bridge.hpp"
#include <tlhelp32.h>
#include <cwctype>

namespace lx {
wstring env(const wchar_t* key) {
    DWORD n = GetEnvironmentVariableW(key, nullptr, 0);
    if (!n) return {};
    wstring s(n, 0);
    DWORD used = GetEnvironmentVariableW(key, s.data(), n);
    if (used >= n) return {};
    s.resize(used);
    return s;
}
string utf8(const wstring& w) {
    int n = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), -1, nullptr, 0, nullptr, nullptr);
    if (!n) return {};
    string s(n, 0);
    WideCharToMultiByte(CP_UTF8, 0, w.c_str(), -1, s.data(), n, nullptr, nullptr);
    s.pop_back();
    return s;
}
wstring folder() {
    wstring path(32768, 0);
    DWORD n = GetModuleFileNameW(nullptr, path.data(), static_cast<DWORD>(path.size()));
    if (!n || n >= path.size()) fail("无法定位桥接程序目录", GetLastError());
    path.resize(n);
    return path.substr(0, path.rfind(L'\\'));
}
void requireStorage() {
    auto dir = folder();
    auto temp = dir + L"\\.lx04-test-" + to_wstring(GetCurrentProcessId()) + L".tmp";
    Handle probe(CreateFileW(temp.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW, FILE_FLAG_DELETE_ON_CLOSE, nullptr));
    auto path = dir + L"\\lx04-mic.log";
    Handle file(CreateFileW(path.c_str(), FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                            nullptr, OPEN_ALWAYS, 0, nullptr));
    if (probe.get() == INVALID_HANDLE_VALUE || file.get() == INVALID_HANDLE_VALUE)
        throw std::runtime_error("桥接程序目录或日志不可写，请检查权限 " + utf8(dir));
}
void output(const string& line, bool error) {
    HANDLE h = GetStdHandle(error ? STD_ERROR_HANDLE : STD_OUTPUT_HANDLE);
    if (h && h != INVALID_HANDLE_VALUE) {
        DWORD written;
        string bytes = line + "\r\n";
        WriteFile(h, bytes.data(), static_cast<DWORD>(bytes.size()), &written, nullptr);
    }
}

static void writeLog(const wstring& path, const string& line, bool append) {
    // logName serializes writers. A concurrent launch also briefly opens the
    // log for append to verify storage before competing for the daemon lease.
    Handle file(CreateFileW(path.c_str(), append ? FILE_APPEND_DATA : GENERIC_WRITE,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr,
        append ? OPEN_ALWAYS : CREATE_ALWAYS, 0, nullptr));
    if (file.get() != INVALID_HANDLE_VALUE) {
        DWORD written;
        WriteFile(file.get(), line.data(), static_cast<DWORD>(line.size()), &written, nullptr);
    }
}
void log(const string& message, bool error) {
    output(message, error);
    try {
        Handle lock(CreateMutexW(nullptr, FALSE, logName));
        DWORD r = WaitForSingleObject(lock.get(), 500);
        if (r != WAIT_OBJECT_0 && r != WAIT_ABANDONED) return;
        struct Unlock { HANDLE h; ~Unlock() { ReleaseMutex(h); } } unlock{lock.get()};
        wstring dir = folder(), path = dir + L"\\lx04-mic.log";
        SYSTEMTIME t;
        GetLocalTime(&t);
        char stamp[48];
        sprintf_s(stamp, "%04u-%02u-%02u %02u:%02u:%02u ", t.wYear, t.wMonth, t.wDay,
                  t.wHour, t.wMinute, t.wSecond);
        string line = stamp + message.substr(0, 4096) + "\r\n";
        if (error) writeLog(dir + L"\\last-error.txt", line, false);
        WIN32_FILE_ATTRIBUTE_DATA attrs{};
        bool append = true;
        if (GetFileAttributesExW(path.c_str(), GetFileExInfoStandard, &attrs)
            && (attrs.nFileSizeHigh || attrs.nFileSizeLow >= 256 * 1024)) {
            if (!MoveFileExW(path.c_str(), (path + L".old").c_str(), MOVEFILE_REPLACE_EXISTING))
                append = false;
        }
        writeLog(path, line, append);
    } catch (...) { /* Diagnostics must never interrupt OFF. */ }
}

// The v2 Python daemon checks existence, without taking ownership. Keep exactly that contract.
static Handle claim(const wchar_t* name) {
    Handle h(CreateMutexW(nullptr, FALSE, name));
    DWORD err = GetLastError();
    if (!h && err != ERROR_ACCESS_DENIED) fail("CreateMutexW", err);
    if (err == ERROR_ALREADY_EXISTS) return {};
    return h;
}
bool Lease::acquire(const wchar_t* shared, const wchar_t* compat) {
    auto first = claim(shared);
    if (!first) return false;
    auto second = claim(compat);
    if (!second) return false;
    global = std::move(first);
    local = std::move(second);
    return true;
}
bool mutexPresent(const wchar_t* name) {
    Handle h(OpenMutexW(SYNCHRONIZE, FALSE, name));
    return h || GetLastError() != ERROR_FILE_NOT_FOUND;
}
static wstring marker(DWORD pid) { return markerName + to_wstring(pid); }
Handle identify() { return claim(marker(GetCurrentProcessId()).c_str()); }

vector<DWORD> roots(const vector<Process>& rows) {
    vector<DWORD> result;
    for (auto& row : rows) {
        // Only collapse an actual same-image parent/child pair (PyInstaller bootloader).
        bool child = std::any_of(rows.begin(), rows.end(), [&](auto& parent) {
            return row.parent == parent.pid && row.pid != row.parent && !row.path.empty()
                   && !_wcsicmp(parent.path.c_str(), row.path.c_str());
        });
        if (!child) result.push_back(row.pid);
    }
    return result;
}
vector<DWORD> legacy(const wchar_t* image) {
    Handle snap(CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0));
    PROCESSENTRY32W item{};
    item.dwSize = sizeof(item);
    if (!Process32FirstW(snap.get(), &item)) fail("进程快照", GetLastError());
    vector<Process> rows;
    const DWORD self = GetCurrentProcessId();
    constexpr DWORD markerGrace = 1500;
    constexpr DWORD markerRecheck = 50;
    const Tick deadline = now() + markerGrace;
    do {
        DWORD pid = item.th32ProcessID;
        if (pid == self || _wcsicmp(item.szExeFile, image)) continue;
        wstring name = marker(pid);
        Handle tag(OpenMutexW(SYNCHRONIZE, FALSE, name.c_str()));
        if (tag) continue;
        Handle process(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE, FALSE, pid));
        if (!process && GetLastError() == ERROR_INVALID_PARAMETER) continue;
        // Keep the same process object while it enters or leaves the native marker
        // lifetime. Use one deadline for the entire snapshot, even under launch bursts.
        if (process) {
            DWORD result;
            do {
                result = WaitForSingleObject(process.get(), std::min(remaining(deadline), markerRecheck));
                if (result == WAIT_OBJECT_0) break;
                tag.reset(OpenMutexW(SYNCHRONIZE, FALSE, name.c_str()));
            } while (result == WAIT_TIMEOUT && !tag && now() < deadline);
            if (result == WAIT_OBJECT_0 || tag || signaled(process.get())) continue;
        }
        wstring path(32768, 0);
        DWORD n = static_cast<DWORD>(path.size());
        if (process && QueryFullProcessImageNameW(process.get(), 0, path.data(), &n))
            path.resize(n);
        else path.clear();
        rows.push_back({pid, item.th32ParentProcessID, path});
    } while (Process32NextW(snap.get(), &item));
    if (GetLastError() != ERROR_NO_MORE_FILES) fail("进程枚举", GetLastError());
    return roots(rows);
}

Options parse(int argc, wchar_t** argv) {
    Options o;
    o.serial = env(L"LX04_SERIAL");
    if (o.serial.empty()) o.serial = L"192.0.2.10:5555";
    auto mode = [&](Mode m) {
        if (o.mode != Mode::automatic) throw std::runtime_error("不能同时指定多个操作");
        o.mode = m;
    };
    for (int i = 1; i < argc; ++i) {
        wstring key(argv[i]), assigned;
        auto eq = key.find(L'=');
        if (eq != wstring::npos) { assigned = key.substr(eq + 1); key.resize(eq); }
        auto invalid = [&]() { return std::runtime_error("参数无效 " + utf8(key)); };
        auto arg = [&]() -> wstring {
            if (eq != wstring::npos) {
                eq = wstring::npos;
                if (assigned.empty()) throw invalid();
                return assigned;
            }
            if (++i >= argc || !argv[i][0] || wcsncmp(argv[i], L"--", 2) == 0) throw invalid();
            return argv[i];
        };
        auto seconds = [&]() {
            auto s = arg();
            wchar_t* end = nullptr;
            double v = wcstod(s.c_str(), &end);
            if (*end || !std::isfinite(v) || v < 0 || v > 4294967.0) throw invalid();
            return static_cast<DWORD>(std::ceil(v * 1000));
        };
        if (key == L"--help" || key == L"-h") mode(Mode::help);
        else if (key == L"--ping") mode(Mode::ping);
        else if (key == L"--status") mode(Mode::status);
        else if (key == L"--stop") mode(Mode::stop);
        else if (key == L"--check") mode(Mode::hardware);
        else if (key == L"--check-local") mode(Mode::local);
        else if (key == L"--mic") {
            wstring v = arg();
            if (v == L"on") mode(Mode::on);
            else if (v == L"off") mode(Mode::off);
            else throw invalid();
        } else if (key == L"--transport") {
            wstring v = arg();
            if (v != L"udp" && v != L"adb") throw invalid();
            o.adb = v == L"adb";
        } else if (key == L"--no-audio") o.noAudio = true;
        else if (key == L"--simulate-busy") { mode(Mode::simulate); o.simulate = seconds(); }
        else if (key == L"--poll") {
            o.poll = seconds();
            if (!o.poll) throw invalid();
        } else if (key == L"--retry") o.retry = seconds();
        else if (key == L"--debounce") o.debounce = seconds();
        else if (key == L"--linger") {
            o.linger = seconds();
            if (o.linger > 5000) throw invalid();
        }
        else if (key == L"--adb") o.path = arg();
        else if (key == L"--serial") o.serial = arg();
        else if (key == L"--peer") {
            o.peer = arg();
            IN_ADDR a{};
            if (InetPtonW(AF_INET, o.peer.c_str(), &a) != 1 || !unicast(a.S_un.S_addr)) throw invalid();
        } else if (key == L"--port") {
            auto v = arg();
            if (v.size() > 5 || v.find_first_not_of(L"0123456789") != wstring::npos) throw invalid();
            int port = _wtoi(v.c_str());
            if (port <= 0 || port > 65535) throw invalid();
            o.port = static_cast<USHORT>(port);
        } else throw invalid();
        if (eq != wstring::npos) throw invalid();
    }
    if (o.noAudio && o.mode == Mode::hardware)
        throw std::runtime_error("--check 需要音频，--no-audio 用于自动或模拟模式");
    if (o.adb && (o.mode == Mode::ping || !o.peer.empty()))
        throw std::runtime_error("--ping 和 --peer 仅支持 UDP");
    return o;
}

const char* reasonName(Release reason) {
    switch (reason) {
        case Release::idle: return "idle";
        case Release::unknownGrace: return "unknown_grace";
        case Release::link: return "link";
        case Release::reset: return "reset";
        case Release::stop: return "stop";
        case Release::startup: return "startup";
    }
    return "unknown";
}
string timing(const char* stage, Tick detect, Tick at) {
    return string("stage=") + stage + " elapsed_ms=" + to_string(at >= detect ? at - detect : 0);
}
void Switch::clearTimers() {
    since.reset();
    unknown.reset();
    uncertainUntil.reset();
    due = 0;
}
Task Switch::sample(std::optional<bool> busy, Tick t, bool lost) {
    due = 0;
    if (active && lost) { reason = Release::link; return Task::release; }
    if (pending) {
        if (t >= retryAt) return Task::release;
        due = retryAt;
        return Task::wait;
    }
    if (!busy.has_value()) {
        since.reset();
        if (!unknown) unknown = t;
        if (active) {
            // Alternating scan failures and brief idle samples must not renew the lease forever.
            if (!uncertainUntil) uncertainUntil = t + 5000;
            due = *uncertainUntil;
            if (t >= due) { reason = Release::unknownGrace; return Task::release; }
        }
        return Task::wait;
    }
    unknown.reset();
    if (*busy == active) {
        clearTimers();
        if (!active || (controlOnly && t - activated >= 10000)) failures = 0;
        return Task::wait;
    }
    if (!since) since = t;
    due = *since + debounce;
    if (!active) due = std::max(due, retryAt);
    else {
        due += linger;
        reason = Release::idle;
        if (uncertainUntil && *uncertainUntil < due) {
            due = *uncertainUntil;
            reason = Release::unknownGrace;
        }
    }
    if (t < due) return Task::wait;
    return active ? Task::release : Task::activate;
}
void Switch::started(Tick t, bool noAudio) {
    controlOnly = noAudio;
    active = true;
    activated = t;
    clearTimers();
    retryAt = offDeadline = 0;
    ++ons;
}
void Switch::finished(Tick t, bool failed, bool offPending) {
    if (active) ++offs;
    if (!failed && !offPending) failures = 0;
    if (active && controlOnly && t - activated >= 10000) failures = 0;
    active = false;
    // An unreachable DHCP address must not prevent all future discovery or receive
    // stale OFF commands indefinitely. Android's no-peer timeout is 20 seconds.
    if (!pending && offPending) offDeadline = t + 25000;
    pending = offPending;
    clearTimers();
    if (!pending) offDeadline = 0;
    retryAt = t;
    if (failed || pending) {
        // Bound repeated orb/mivpm toggles when the radio is down.
        Tick base = std::max<DWORD>(retry, 250);
        retryAt += std::min<Tick>(base << std::min(failures, 6u), std::max<Tick>(base, 30000));
        // ADB may stay unavailable beyond the UDP peer deadline. Never schedule an
        // already expired retry in that case.
        if (pending && t < offDeadline) retryAt = std::min(retryAt, offDeadline);
        if (failures < 6) ++failures;
    }
}
} // namespace lx
