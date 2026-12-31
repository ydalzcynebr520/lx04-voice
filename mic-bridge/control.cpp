#include "bridge.hpp"
#include <bcrypt.h>
#include <iphlpapi.h>
#include <mstcpip.h>
#include <cctype>
#ifndef SIO_UDP_CONNRESET
#define SIO_UDP_CONNRESET _WSAIOW(IOC_VENDOR, 12)
#endif

namespace lx {
static void sign(BYTE* data, ULONG len) {
#ifndef LX04_OFFLINE_TEST
    BYTE key[] = "LX04-MIC-BROADCAST-V1-2026";
#endif
    BYTE digest[32];
    check(BCryptHash(BCRYPT_HMAC_SHA256_ALG_HANDLE,
#ifdef LX04_OFFLINE_TEST
                     nullptr, 0,
#else
                     key, sizeof(key) - 1,
#endif
                     data, len,
                     digest, sizeof(digest)), "HMAC-SHA256");
    memcpy(data + len, digest, 16);
}
Packet request(Action action, const std::array<BYTE, 12>& token) {
    if (action < On || action > Ping) throw std::runtime_error("invalid action");
    Packet p{};
    memcpy(p.data(), "LX04MIC1", 8);
    p[8] = action;
    memcpy(&p[9], token.data(), token.size());  // sequence (4 BE bytes), nonce (8 bytes)
    sign(p.data(), 21);
    return p;
}
Reply ack(const Packet& p, BYTE status) {
    Reply a{};
    memcpy(a.data(), p.data(), 21);
    a[8] |= 128;
    a[21] = status;
    sign(a.data(), 22);
    return a;
}
static bool equal(const Reply& expected, const BYTE* data, int n) {
    if (n != static_cast<int>(expected.size())) return false;
    volatile unsigned diff = 0;
    for (size_t i = 0; i < expected.size(); ++i) diff = diff | (expected[i] ^ data[i]);
    return diff == 0;
}
bool valid(const Packet& p, const BYTE* data, int n) { return equal(ack(p), data, n); }

bool unicast(ULONG ip) {
    unsigned first = ntohl(ip) >> 24;
    return first > 0 && first < 224;
}
bool addResponder(ULONG& found, ULONG src) {
    if (!unicast(src) || (ntohl(src) >> 24) == 127 || found == src) return false;
    if (found) throw std::runtime_error("多台 LX04 应答，请用 --peer 选择单台设备");
    found = src;
    return true;
}
static string ipText(ULONG ip) {
    char text[INET_ADDRSTRLEN]{};
    return InetNtopA(AF_INET, &ip, text, sizeof(text)) ? text : "?";
}
static vector<ULONG> broadcasts() {
    vector<ULONG> targets{INADDR_BROADCAST};
#ifndef LX04_OFFLINE_TEST
    ULONG bytes = 0;
    if (GetIpAddrTable(nullptr, &bytes, FALSE) == ERROR_INSUFFICIENT_BUFFER) {
        vector<BYTE> buf(bytes);
        auto table = reinterpret_cast<MIB_IPADDRTABLE*>(buf.data());
        if (GetIpAddrTable(table, &bytes, FALSE) == NO_ERROR) {
            for (DWORD i = 0; i < table->dwNumEntries; ++i) {
                auto& row = table->table[i];
                ULONG addr = ntohl(row.dwAddr);
                if (!addr || !row.dwMask || (addr >> 24) == 127 || (addr >> 16) == 0xa9fe
                    || ntohl(row.dwMask) >= 0xfffffffe) continue;
                ULONG target = row.dwAddr | ~row.dwMask;
                if (std::find(targets.begin(), targets.end(), target) == targets.end())
                    targets.push_back(target);
            }
        }
    }
#endif
    return targets;
}
static wstring peerPath(USHORT port) {
    return folder() + (port == 38888 ? L"\\control-peer.txt" : L"\\control-peer-" + to_wstring(port) + L".txt");
}
static ULONG cached(USHORT port) {
    Handle file(CreateFileW(peerPath(port).c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_DELETE,
                            nullptr, OPEN_EXISTING, 0, nullptr));
    char data[64]{};
    DWORD n = 0;
    if (file.get() == INVALID_HANDLE_VALUE || !ReadFile(file.get(), data, sizeof(data), &n, nullptr)
        || n == sizeof(data) || memchr(data, '\0', n)) return 0;
    while (n && (data[n-1] == '\r' || data[n-1] == '\n' || data[n-1] == ' ')) data[--n] = 0;
    ULONG ip = 0;
    if (InetPtonA(AF_INET, data, &ip) != 1 || !unicast(ip) || (ntohl(ip) >> 24) == 127) return 0;
    return ip;
}
static void remember(USHORT port, ULONG ip) {
    if (cached(port) == ip) return;
    wstring path = peerPath(port), temp = path + L"." + to_wstring(GetCurrentProcessId()) + L".tmp";
    Handle h(CreateFileW(temp.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr));
    if (h.get() == INVALID_HANDLE_VALUE) { log("地址缓存不可写", true); return; }
    string bytes = ipText(ip) + "\n";
    DWORD written;
    bool ok = WriteFile(h.get(), bytes.data(), static_cast<DWORD>(bytes.size()), &written, nullptr)
              && written == bytes.size();
    h.reset();
    if (!ok || !MoveFileExW(temp.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING)) {
        DeleteFileW(temp.c_str());
        log("无法更新地址缓存", true);
    }
}

static void cancelled(HANDLE h) {
    if (signaled(h)) throw std::runtime_error("操作已取消");
}
static bool waitOrCancel(HANDLE target, HANDLE cancel, DWORD ms) {
    HANDLE handles[]{cancel, target};
    DWORD r = cancel ? WaitForMultipleObjects(2, handles, FALSE, ms) : WaitForSingleObject(target, ms);
    if (r == WAIT_FAILED) fail("等待控制事件", GetLastError());
    if (cancel && r == WAIT_OBJECT_0) throw std::runtime_error("操作已取消");
    return r != WAIT_TIMEOUT;
}
// A retry is byte-identical, so Android's nonce cache acknowledges it without a second action.
// Only PING uses broadcast. ON/OFF never enable SO_BROADCAST, even for a stale cache file.
static ULONG exchange(Action action, const vector<ULONG>& targets, USHORT port, HANDLE cancel,
                      bool discovery, int attempts, bool* pending = nullptr) {
    cancelled(cancel);
    if (!discovery) {
        auto directed = broadcasts();
        if (targets.size() != 1 || !unicast(targets.front()) ||
            std::find(directed.begin(), directed.end(), targets.front()) != directed.end())
            return 0;
    }
#ifdef LX04_OFFLINE_TEST
    if (discovery || targets.front() != htonl(INADDR_LOOPBACK))
        throw std::runtime_error("离线测试只允许回环地址");
#endif
    Handle ready = event();
    Socket s(socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP));
    BOOL yes = TRUE, no = FALSE;
    DWORD bytes;
    if (discovery && (action != Ping || setsockopt(s.fd, SOL_SOCKET, SO_BROADCAST,
            reinterpret_cast<const char*>(&yes), sizeof(yes)))) fail("SO_BROADCAST", WSAGetLastError());
    WSAIoctl(s.fd, SIO_UDP_CONNRESET, &no, sizeof(no), nullptr, 0, &bytes, nullptr, nullptr);
    sockaddr_in local{};
    local.sin_family = AF_INET;
    if (bind(s.fd, reinterpret_cast<sockaddr*>(&local), sizeof(local))
        || WSAEventSelect(s.fd, ready.get(), FD_READ)) fail("UDP 临时端口", WSAGetLastError());
    std::array<BYTE,12> token;
    check(BCryptGenRandom(nullptr, token.data(), static_cast<ULONG>(token.size()),
                          BCRYPT_USE_SYSTEM_PREFERRED_RNG), "BCryptGenRandom");
    Packet p = request(action, token);
    Reply expected = ack(p);
    const USHORT networkPort = htons(port);
    for (int attempt = 0; attempt < attempts; ++attempt) {
        cancelled(cancel);
        bool sent = false;
        int error = 0;
        for (ULONG ip : targets) {
            cancelled(cancel);
            sockaddr_in dst{};
            dst.sin_family = AF_INET;
            dst.sin_addr.s_addr = ip;
            dst.sin_port = networkPort;
            if (sendto(s.fd, reinterpret_cast<const char*>(p.data()), static_cast<int>(p.size()), 0,
                       reinterpret_cast<sockaddr*>(&dst), sizeof(dst)) == SOCKET_ERROR)
                error = WSAGetLastError();
            else {
                sent = true;
                if (pending) *pending = true;
            }
        }
        if (!sent) {
            if (action == Ping && !discovery) return 0;
            fail("UDP sendto", error);
        }
        Tick end = now() + 450;
        ULONG found = 0;
        while (DWORD ms = remaining(end)) {
            if (!waitOrCancel(ready.get(), cancel, ms)) break;
            WSANETWORKEVENTS events{};
            if (WSAEnumNetworkEvents(s.fd, ready.get(), &events)) fail("UDP events", WSAGetLastError());
            sockaddr_in from{};
            int len = sizeof(from);
            BYTE reply[128];
            int n = recvfrom(s.fd, reinterpret_cast<char*>(reply), sizeof(reply), 0,
                             reinterpret_cast<sockaddr*>(&from), &len);
            ULONG src = from.sin_addr.s_addr;
            if (n < 0 || from.sin_port != networkPort || !unicast(src) ||
                !equal(expected, reply, n)) continue;
            if (!discovery) {
                if (src == targets.front()) return src;
                continue;
            }
            if (addResponder(found, src)) end = now() + 180;
        }
        if (found) return found;
    }
    return 0;
}
ULONG Control::discover(HANDLE cancel, bool release) {
    ULONG ip = 0;
    if (!options.peer.empty()) {
        if (InetPtonW(AF_INET, options.peer.c_str(), &ip) != 1) throw std::runtime_error("无效的 --peer");
        return exchange(Ping, {ip}, options.port, cancel, false, 3);
    }
    ip = cached(options.port);
    if (ip && exchange(Ping, {ip}, options.port, cancel, false, release ? 3 : 1)) return ip;
    if (ip && release) return 0; // Never turn off an unrelated device after losing the original one.
    ip = exchange(Ping, broadcasts(), options.port, cancel, true, 3);
    if (ip) remember(options.port, ip);
    return ip;
}
void Control::prepare(HANDLE cancel) {
    if (options.adb) return;
    pinned = discover(cancel, false);
    if (!pinned) throw std::runtime_error("PING 发现失败，未收到认证 ACK，端口 " + to_string(options.port));
}
void Control::send(Action action, HANDLE cancel) {
    if (options.adb) {
        adbSend(action, cancel);
    } else {
        if (!pinned || action == Ping) pinned = discover(cancel, action == Off);
        const char* name = action == On ? "MIC_ON" : action == Off ? "MIC_OFF" : "PING";
        if (!pinned || (action != Ping && !exchange(action, {pinned}, options.port, cancel, false, 3,
                                                     action == On ? &pending : nullptr))) {
            throw std::runtime_error(string("UDP ") + name + " 未收到匹配的认证 ACK，端口 " + to_string(options.port));
        }
        log(string(name) + " (udp ack)");
    }
    if (action == Off) {
        pending = false;
        pinned = 0;
    }
}
bool Control::release() noexcept {
    if (pending) {
        try { send(Off); }
        catch (const std::exception& e) { log(string("MIC_OFF 待恢复 ") + e.what(), true); }
    }
    return !pending;
}

static wstring resolveAdb(const wstring& explicitPath) {
    if (!explicitPath.empty()) return explicitPath;
    auto local = env(L"LOCALAPPDATA");
    vector<wstring> paths = {env(L"LX04_ADB")};
    wchar_t path[32768];
    DWORD n = SearchPathW(env(L"PATH").c_str(), L"adb.exe", nullptr, 32768, path, nullptr);
    if (n && n < 32768) paths.emplace_back(path);
    paths.push_back(local + L"\\Android\\Sdk\\platform-tools\\adb.exe");
    paths.push_back(local + L"\\AndroidTools\\platform-tools\\adb.exe");
    for (auto& p : paths) if (!p.empty() && GetFileAttributesW(p.c_str()) != INVALID_FILE_ATTRIBUTES) return p;
    throw std::runtime_error("未找到 adb.exe，请指定 --adb 路径");
}
static wstring quote(const wstring& arg) {
    wstring result = L"\"";
    size_t slashes = 0;
    for (wchar_t c : arg) {
        if (c == L'\\') { ++slashes; continue; }
        result.append(c == L'"' ? slashes * 2 + 1 : slashes, L'\\');
        result += c;
        slashes = 0;
    }
    result.append(2 * slashes, L'\\');
    return result + L"\"";
}
string runAdb(const wstring& path, const vector<wstring>& args, HANDLE cancel, DWORD timeout, bool* launched) {
    cancelled(cancel);
    wstring cmd = quote(path);
    for (auto& v : args) cmd += L" " + quote(v);
    SECURITY_ATTRIBUTES sa{sizeof(sa), nullptr, TRUE};
    HANDLE read, write;
    constexpr DWORD maxReply = 65536;
    if (!CreatePipe(&read, &write, &sa, maxReply + 1)) fail("adb pipe", GetLastError());
    Handle rx(read), tx(write);
    Handle input(CreateFileW(L"NUL", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, OPEN_EXISTING, 0, nullptr));
    STARTUPINFOEXW si{};
    si.StartupInfo.cb = sizeof(si);
    si.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    si.StartupInfo.hStdInput = input.get();
    si.StartupInfo.hStdOutput = si.StartupInfo.hStdError = write;
    SIZE_T size = 0;
    InitializeProcThreadAttributeList(nullptr, 1, 0, &size);
    vector<BYTE> attrs(size);
    si.lpAttributeList = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(attrs.data());
    if (!InitializeProcThreadAttributeList(si.lpAttributeList, 1, 0, &size)) fail("adb attributes", GetLastError());
    struct Cleanup {
        LPPROC_THREAD_ATTRIBUTE_LIST list;
        ~Cleanup() { DeleteProcThreadAttributeList(list); }
    } freeList{si.lpAttributeList};
    HANDLE handles[]{input.get(), write};
    if (!UpdateProcThreadAttribute(si.lpAttributeList, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
            handles, sizeof(handles), nullptr, nullptr)) fail("adb handles", GetLastError());
    PROCESS_INFORMATION pi{};
    cancelled(cancel);
    if (!CreateProcessW(path.c_str(), cmd.data(), nullptr, nullptr, TRUE,
                        CREATE_NO_WINDOW | EXTENDED_STARTUPINFO_PRESENT, nullptr, nullptr, &si.StartupInfo, &pi))
        fail("无法启动 adb", GetLastError());
    if (launched) *launched = true;
    Handle process(pi.hProcess), thread(pi.hThread);
    tx.reset();
    string response;
    try {
        Tick deadline = now() + timeout;
        bool done = false;
        for (;;) {
            cancelled(cancel);
            if (!remaining(deadline)) throw std::runtime_error("adb 执行超时");
            DWORD available = 0;
            if (!PeekNamedPipe(read, nullptr, 0, nullptr, &available, nullptr) && GetLastError() != ERROR_BROKEN_PIPE)
                fail("adb pipe size", GetLastError());
            if (available) {
                if (available > maxReply - response.size()) throw std::runtime_error("adb 输出过长");
                char chunk[8192];
                DWORD got = 0;
                if (!ReadFile(read, chunk, std::min<DWORD>(available, sizeof(chunk)), &got, nullptr))
                    fail("adb read", GetLastError());
                response.append(chunk, got);
                continue;
            }
            // An adb server descendant can retain a writer. Never wait for EOF.
            if (done) break;
            done = waitOrCancel(process.get(), cancel, std::min<DWORD>(20, remaining(deadline)));
        }
    } catch (...) {
        // Only this command's client handle. Never kill a shared adb server or another bridge.
        if (TerminateProcess(process.get(), ERROR_CANCELLED)) WaitForSingleObject(process.get(), 1000);
        throw;
    }
    DWORD code = 0;
    if (!GetExitCodeProcess(process.get(), &code) || code != 0)
        throw std::runtime_error("adb 退出码 " + to_string(code));
    return response;
}
bool adbSuccess(string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    if (s.find("exception") != string::npos || s.find("permission denial") != string::npos ||
        s.find("error:") != string::npos) return false;
    s = "\n" + s + "\n";
    const string expected = "\nbroadcast completed: result=0";
    size_t pos = s.find(expected);
    return pos != string::npos && string(",\r\n").find(s[pos + expected.size()]) != string::npos;
}
void Control::adbSend(Action action, HANDLE cancel) {
    if (action == Ping) throw std::runtime_error("--ping 仅支持 UDP");
    if (adbPath.empty()) adbPath = resolveAdb(options.path);
    wstring name = action == On ? L"MIC_ON" : L"MIC_OFF";
    // One OFF budget across broadcast, reconnect and retry. Installers wait 15 s for exit.
    Tick end = action == Off ? now() + 11000 : UINT64_MAX;
    auto budget = [&]() {
        DWORD ms = std::min<DWORD>(8000, remaining(end));
        if (!ms) throw std::runtime_error("MIC_OFF 清理超时");
        return ms;
    };
    for (int attempt = 0; ; ++attempt) {
        cancelled(cancel);
        try {
            string s = runAdb(adbPath, {L"-s", options.serial, L"shell", L"am", L"broadcast",
                L"-n", L"com.lx04.mic/.ControlReceiver", L"-a", L"com.lx04.mic.action." + name}, cancel, budget(),
                action == On ? &pending : nullptr);
            if (!adbSuccess(s)) throw std::runtime_error("adb 广播未确认 " + utf8(name));
            log("adb " + utf8(name) + " OK");
            return;
        } catch (const std::exception&) {
            if (attempt || options.serial.find(L':') == wstring::npos || signaled(cancel)) throw;
            runAdb(adbPath, {L"connect", options.serial}, cancel, budget());
        }
    }
}
} // namespace lx
