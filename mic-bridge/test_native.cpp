#include "bridge.hpp"
#include <ws2bth.h>
#include <thread>
#include <ctime>
#include <fstream>

using namespace lx;
namespace lx { void sessionTests(); }
static int passed = 0;
#define REQUIRE(expr) do { if (!(expr)) throw std::runtime_error( \
    "line " + to_string(__LINE__) + " " #expr); ++passed; } while (0)

static void protocol() {
    vectors();
    auto p = request(On, {});
    auto a = ack(p);
    for (size_t i = 0; i < a.size(); ++i) {
        a[i] ^= 1;
        REQUIRE(!valid(p, a.data(), 38));
        a[i] ^= 1;
    }
    REQUIRE(!valid(p, a.data(), 37));
    REQUIRE(!valid(p, a.data(), 39));
    REQUIRE(!valid(p, ack(p, 1).data(), 38));
    REQUIRE(!valid(request(Ping, {}), a.data(), 38));
    REQUIRE(!valid(request(On, {1}), a.data(), 38));
    REQUIRE(!valid(request(On, {0,0,0,0,1}), a.data(), 38));
    REQUIRE(!unicast(0) && !unicast(INADDR_BROADCAST) && !unicast(htonl(0xe0000001)));
    REQUIRE(unicast(htonl(0xc0a80106)));
    ULONG found = 0;
    REQUIRE(!addResponder(found, htonl(INADDR_LOOPBACK)));
    REQUIRE(addResponder(found, htonl(0xc0a80106)));
    REQUIRE(!addResponder(found, htonl(0xc0a80106)));
    bool conflict = false;
    try { addResponder(found, htonl(0xc0a80107)); }
    catch (const std::runtime_error&) { conflict = true; }
    REQUIRE(conflict && found == htonl(0xc0a80106));
    REQUIRE((timestamp(0x0102030405060708) == std::array<BYTE,8>{1,2,3,4,5,6,7,8}));
}
static void arguments() {
    auto cli = [](vector<wstring> args) {
        vector<wchar_t*> argv;
        for (auto& a : args) argv.push_back(a.data());
        return parse(static_cast<int>(argv.size()), argv.data());
    };
    auto defaults = cli({L"lx04-mic"});
    REQUIRE(defaults.mode == Mode::automatic && !defaults.adb && defaults.port == 38888);
    bool conflict = false;
    try { cli({L"lx04-mic", L"--no-audio", L"--check"}); }
    catch (const std::runtime_error&) { conflict = true; }
    REQUIRE(conflict);
    auto sim = cli({L"lx04-mic", L"--simulate-busy=.15", L"--debounce", L"0", L"--no-audio"});
    REQUIRE(sim.mode == Mode::simulate && sim.simulate == 150 && !sim.debounce && sim.noAudio);
    auto debug = cli({L"lx04-mic", L"--transport", L"adb", L"--serial", L"other", L"--mic=off"});
    REQUIRE(debug.adb && debug.serial == L"other" && debug.mode == Mode::off);
    REQUIRE(cli({L"mic", L"--linger=.8"}).linger == 800 && !defaults.linger);
    REQUIRE(cli({L"mic", L"--linger", L"5"}).linger == 5000);
    REQUIRE(cli({L"mic", L"--linger=.0001"}).linger == 1);
    for (auto arg : {L"--poll=nan", L"--retry=-1", L"--port=65536", L"--mic=talk", L"--check=0", L"--linger=5.1"}) {
        bool rejected = false;
        try { cli({L"lx04-mic", arg}); } catch (const std::runtime_error&) { rejected = true; }
        REQUIRE(rejected);
    }
}
static void audio() {
    std::ifstream f("../tests/adpcm_ref.txt");
    string hex;
    f >> hex;
    REQUIRE(hex.starts_with("HEX=") && hex.size() == 4 + 2 * packetBytes);
    std::array<BYTE,packetBytes> data{};
    DWORD hash = 1;
    Decoder dec;
    for (int i = 0; i < static_cast<int>(data.size()); ++i) {
        data[i] = static_cast<BYTE>(std::stoi(hex.substr(4 + i * 2, 2), nullptr, 16));
        hash = 31 * hash + static_cast<signed char>(data[i]);
        dec.sample(data[i] >> 4);
        dec.sample(data[i] & 15);
        if (i == 63) REQUIRE(dec.value == 352 && dec.index == 56);
    }
    REQUIRE(hash == 0x6997b840);
    REQUIRE(dec.value == -3552 && dec.index == 56);
    Buffer b;
    b.feed(data.data(), 1, 1);
    REQUIRE(!b.stats.packets);
    b.feed(data.data() + 1, 319, 10);
    b.feed(data.data(), 320, 50);
    b.feed(data.data(), 320, 110);
    short buf[2000]{};
    b.render(buf, 151);
    b.render(buf+151, 1849);
    REQUIRE(buf[0] == 0 && buf[1] == 11 && buf[2] == 41 && buf[3] == 104);
    REQUIRE(buf[639] == -3552 && buf[1920] == 0);
    REQUIRE(b.stats.underruns == 1 && b.stats.gap == 60 && !b.available());
    b.feed(data.data(), 320, 150);
    b.render(buf, 160);
    REQUIRE(b.available() == frames && !buf[1] && b.stats.underruns == 1);
    data.fill(0x77);
    for (int i = 0; i < 20; ++i) b.feed(data.data(), 320, 190 + i * 40);
    REQUIRE(b.stats.drops == 11 && b.available() == frames * 10);
    b.render(buf, 2000);
    REQUIRE(buf[1999] == 32767);
    for (int i = 0; i < 100; ++i) dec.sample(15);
    REQUIRE(dec.value == -32768 && dec.index == 88);
    for (int i = 0; i < 100; ++i) dec.sample(0);
    REQUIRE(dec.index == 0);
}
static void switching() {
    REQUIRE(remaining(200, 100) == 100 && !remaining(100, 100) && !remaining(99, 100));
    REQUIRE(remaining(UINT64_MAX, 0) == INFINITE - 1);
    Switch s{1000, 3000};
    REQUIRE(s.sample(true, 0) == Task::wait);
    REQUIRE(s.sample({}, 900) == Task::wait);
    REQUIRE(s.sample(true, 1000) == Task::wait);
    REQUIRE(s.sample(false, 1100) == Task::wait);
    REQUIRE(s.sample(true, 2000) == Task::wait);
    REQUIRE(s.sample(true, 2999) == Task::wait && s.due == 3000);
    REQUIRE(s.sample(true, 3000) == Task::activate);
    s.started(3000);
    REQUIRE(s.sample(true, 3999) == Task::wait);
    REQUIRE(s.sample(false, 4000) == Task::wait);
    REQUIRE(s.sample({}, 4999) == Task::wait);
    REQUIRE(s.sample(false, 6000) == Task::wait);
    REQUIRE(s.sample(true, 6999) == Task::wait);
    REQUIRE(s.sample({}, 7000) == Task::wait);
    REQUIRE(s.sample({}, 11999) == Task::wait);
    REQUIRE(s.sample({}, 12000) == Task::release);
    REQUIRE(s.reason == Release::unknownGrace && string(reasonName(s.reason)) == "unknown_grace");
    s.finished(12000, false, true);
    REQUIRE(s.offDeadline == 37000);
    REQUIRE(s.sample(true, 13000) == Task::wait && s.due == 15000);
    REQUIRE(s.sample(true, 15000) == Task::release);
    Switch stale = s;
    stale.finished(35500, false, true);
    REQUIRE(stale.offDeadline == 37000 && stale.retryAt == 37000);
    stale.finished(38000, false, true);
    REQUIRE(stale.retryAt > 38000);
    s.finished(15000, false, false);
    REQUIRE(s.sample(true, 15001) == Task::wait);
    REQUIRE(s.sample(true, 16001) == Task::activate);
    s.started(16001);
    REQUIRE(s.sample({}, 16002, true) == Task::release);
    REQUIRE(s.reason == Release::link && string(reasonName(s.reason)) == "link");
    s.finished(16002, true, false);
    REQUIRE(s.retryAt == 19002 && s.ons == 2 && s.offs == 2);
    REQUIRE(s.sample(true, 16003) == Task::wait && s.due == 19002);
    REQUIRE(s.sample(true, 19002) == Task::activate);
    s.finished(19002, true, false);
    REQUIRE(s.retryAt == 25002);
    for (int i = 0; i < 100; ++i) s.finished(25002, true, false);
    REQUIRE(s.retryAt == 55002);
    Switch slow{0,3000};
    slow.started(0);
    slow.finished(10001,true,false);
    REQUIRE(slow.retryAt == 13001);
    slow.started(13001);
    slow.sample(true,23001);
    slow.finished(23002,true,false);
    REQUIRE(slow.retryAt == 29002);
    slow.started(29002,true);
    slow.finished(39002,true,false);
    REQUIRE(slow.retryAt == 42002);
    Switch fast{0,0};
    REQUIRE(fast.sample(true, 0) == Task::activate);
    fast.started(0);
    REQUIRE(fast.sample(false, 0) == Task::release);
    Switch jitter{1200,3000,800};
    jitter.sample({}, 10);
    jitter.due = 42;
    jitter.started(20);
    REQUIRE(!jitter.unknown && !jitter.since && !jitter.due && !jitter.retryAt);
    REQUIRE(jitter.sample(false, 30) == Task::wait && jitter.due == 2030);
    REQUIRE(jitter.sample(true, 2029) == Task::wait && !jitter.due);
    REQUIRE(jitter.sample({}, 3000) == Task::wait && jitter.due == 8000);
    REQUIRE(jitter.sample(false, 4500) == Task::wait);
    REQUIRE(jitter.sample({}, 6000) == Task::wait && jitter.due == 8000);
    REQUIRE(jitter.sample(false, 7999) == Task::wait);
    REQUIRE(jitter.sample(false, 8000) == Task::release && jitter.reason == Release::unknownGrace);
    REQUIRE(jitter.sample(true, 8000) == Task::wait && !jitter.uncertainUntil);
    REQUIRE(jitter.sample(false, 8100) == Task::wait);
    REQUIRE(jitter.sample(false, 10100) == Task::release && jitter.reason == Release::idle);
    REQUIRE(timing("control_ack", 10, 313) == "stage=control_ack elapsed_ms=303");
    REQUIRE(timing("first_packet", 10, 9) == "stage=first_packet elapsed_ms=0");
    DWORD other = GetCurrentProcessId() + 1;
    REQUIRE(application(true,S_FALSE,other));
    REQUIRE(!application(false,S_FALSE,other));
    REQUIRE(!application(true,S_OK,other));
    REQUIRE(!application(true,S_FALSE,0));
    REQUIRE(!application(true,S_FALSE,GetCurrentProcessId()));
}
static void ownership() {
    wstring name = L"Local\\LX04Test." + to_wstring(GetCurrentProcessId());
    wstring second = name + L".legacy";
    Lease next;
    {
        Lease a;
        REQUIRE(a.acquire(name.c_str(), second.c_str()));
        REQUIRE(mutexPresent(second.c_str()));
        REQUIRE(!next.acquire(name.c_str(), second.c_str()));
    }
    {
        Handle legacyMutex(CreateMutexW(nullptr, FALSE, second.c_str()));
        REQUIRE(!next.acquire(name.c_str(), second.c_str()));
        REQUIRE(!mutexPresent(name.c_str()));
    }
    REQUIRE(next.acquire(name.c_str(), second.c_str()));
    vector<Process> rows{{1,0,L"C:\\app"},{2,1,L"c:\\App"},{3,1,L"D:\\app"},{4,3,L"D:\\app"},{5,0,L""}};
    REQUIRE((roots(rows) == vector<DWORD>{1,3,5}));
}
static void adb() {
    Options missing;
    missing.adb = true;
    missing.path = L".\\missing-offline-adb.exe";
    missing.serial = L"fixture";
    Control ctl(missing);
    bool rejected = false;
    try { ctl.send(On); } catch (const std::exception&) { rejected = true; }
    REQUIRE(rejected && !ctl.pending && ctl.release());
    REQUIRE(adbSuccess("Broadcast completed: result=0\r\n"));
    REQUIRE(adbSuccess("Broadcasting: ...\nBroadcast completed: result=0, data=ok"));
    REQUIRE(!adbSuccess("Broadcast completed: result=-1\n"));
    REQUIRE(!adbSuccess("Broadcast completed: result=01\n"));
    REQUIRE(!adbSuccess("Broadcast completed: result=0\nPermission Denial"));
    REQUIRE(!adbSuccess("Broadcast completed: result=0\nEXCEPTION"));
    REQUIRE(!adbSuccess("fake Broadcast completed: result=0\n"));
    REQUIRE(runAdb(L".\\test_native.exe", {L"--child", L"space \\"}, nullptr) == "ok");
    REQUIRE(runAdb(L".\\test_native.exe", {L"--full"}, nullptr) == string(65536, 'x'));
    bool overflow = false;
    try { runAdb(L".\\test_native.exe", {L"--overflow"}, nullptr, 2000); }
    catch (const std::exception& e) { overflow = string(e.what()).find("过长") != string::npos; }
    REQUIRE(overflow);
    Handle cancel(CreateWaitableTimerW(nullptr, TRUE, nullptr));
    LARGE_INTEGER due{};
    due.QuadPart = -1000000;
    REQUIRE(SetWaitableTimer(cancel.get(), &due, 0, nullptr, nullptr, FALSE));
    Tick start = now();
    bool cancelled = false;
    try { runAdb(L".\\test_native.exe", {L"--sleep"}, cancel.get()); }
    catch (const std::exception& e) { cancelled = string(e.what()).find("取消") != string::npos; }
    REQUIRE(cancelled && now() - start < 2000);
    DWORD before = 0, after = 0;
    GetProcessHandleCount(GetCurrentProcess(), &before);
    for (int i = 0; i < 3; ++i) {
        bool timeout = false;
        try { runAdb(L".\\test_native.exe", {L"--sleep"}, nullptr, 100); }
        catch (const std::exception& e) { timeout = string(e.what()).find("超时") != string::npos; }
        REQUIRE(timeout);
    }
    GetProcessHandleCount(GetCurrentProcess(), &after);
    REQUIRE(before == after);
}

// The production connect, time header, event wait, recv, jitter buffer, EOF and stop
// paths run on loopback. No microphone, paired device or audio output is opened.
struct FakeSink final : Sink {
    Handle wake{CreateWaitableTimerW(nullptr, FALSE, nullptr)};
    unsigned rendered = 0;
    bool audible = false, started = false, blocked = false, failStart = false;
    HANDLE ready() const override { return wake.get(); }
    void start(Buffer& buffer) override {
        if (buffer.available() < 3 * frames) throw std::runtime_error("early render");
        if (failStart) throw std::runtime_error("start failure");
        started = true;
        LARGE_INTEGER due{};
        due.QuadPart = -100000;
        if (!SetWaitableTimer(wake.get(), &due, 10, nullptr, nullptr, FALSE)) fail("timer", GetLastError());
    }
    bool write(Buffer& buffer) override {
        if (blocked) return false;
        short data[160]{};
        buffer.render(data, 160);
        audible |= data[159] != 0;
        ++rendered;
        return true;
    }
};
enum class Scenario { normal, cancel, eof, partial, blocked, failStart };
static void loopback(Scenario mode) {
    Socket listener(socket(AF_INET, SOCK_STREAM, 0)), client(socket(AF_INET, SOCK_STREAM, 0));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    auto raw = reinterpret_cast<sockaddr*>(&addr);
    int len = sizeof(addr);
    REQUIRE(!bind(listener.fd, raw, len) && !listen(listener.fd, 1) && !getsockname(listener.fd, raw, &len));
    Handle stop = event(), exit = event();
    uint64_t received = 0;
    std::thread responder([&] {
        WSAPOLLFD fd{listener.fd, POLLRDNORM, 0};
        if (WSAPoll(&fd, 1, 2000) != 1) return;
        Socket peer(accept(listener.fd, nullptr, nullptr));
        DWORD ms = 2000;
        setsockopt(peer.fd, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<char*>(&ms), sizeof(ms));
        BYTE stamp[8];
        if (recv(peer.fd, reinterpret_cast<char*>(stamp), 8, MSG_WAITALL) != 8) return;
        for (BYTE b : stamp) received = (received << 8) | b;
        char chunk[959];
        memset(chunk, 0x77, sizeof(chunk));
        send(peer.fd, chunk, 1, 0);
        if (mode == Scenario::eof) return;
        Sleep(10);
        if (mode != Scenario::partial) send(peer.fd, chunk, sizeof(chunk), 0);
        if (mode == Scenario::cancel) SetEvent(stop.get());
        WaitForSingleObject(exit.get(), 6500);
    });
    FakeSink sink;
    sink.blocked = mode == Scenario::blocked;
    sink.failStart = mode == Scenario::failStart;
    StreamProgress progress;
    string error;
    Tick start = now();
    AudioStats stats;
    try { stats = stream(client.fd, raw, len, sink, stop.get(), mode == Scenario::normal ? 250 : 6000,
                         nullptr, &progress); }
    catch (const std::exception& e) { error = e.what(); }
    SetEvent(exit.get());
    responder.join();
    REQUIRE(received && std::abs(std::time(nullptr) - static_cast<int64_t>(received)) < 15);
    if (mode == Scenario::normal) {
        REQUIRE(error.empty() && stats.packets == 3 && stats.peak == 32767);
        REQUIRE(sink.audible && sink.rendered > 3);
        REQUIRE(start <= progress.connected && progress.connected <= progress.packet &&
                progress.packet == stats.first && progress.packet <= progress.rendering);
    } else if (mode == Scenario::cancel) REQUIRE(error.empty() && now() - start < 2000);
    else if (mode == Scenario::eof) REQUIRE(!error.empty() && now() - start < 2000);
    else if (mode == Scenario::blocked) REQUIRE(error.find("输出超时") != string::npos && now() - start >= 2900);
    else if (mode == Scenario::failStart) REQUIRE(error == "start failure" && !progress.rendering && progress.packet);
    else REQUIRE(error.find("完整音频包") != string::npos && now() - start >= 4900 && !sink.started && !progress.packet);
}

static void interfaces() {
    Com com;
    Monitor m;
    auto id = cable();
    REQUIRE(speaker());
    DWORD before = 0, after = 0;
    for (int i = 0; i < 110; ++i) {
        if (i == 10) GetProcessHandleCount(GetCurrentProcess(), &before);
        if (i % 5 == 0) m.invalidate();
        m.busy();
        auto sink = renderer(id); // Construction is lazy. No render client or stream is opened.
        Socket bt(socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM));
        auto ready = event();
        REQUIRE(!WSAEventSelect(bt.fd, ready.get(), FD_CONNECT | FD_READ | FD_WRITE | FD_CLOSE));
        WSAEventSelect(bt.fd, nullptr, 0);
    }
    GetProcessHandleCount(GetCurrentProcess(), &after);
    output("shared WASAPI init without Start, AF_BTH events without connect, handles " +
        to_string(before) + " -> " + to_string(after));
}

int wmain(int argc, wchar_t** argv) {
    try {
        if (argc > 1) {
            wstring cmd(argv[1]);
            if (cmd == L"--sleep") { Sleep(10000); return 0; }
            if (cmd == L"--slow-contender") { Sleep(900); return 0; }
            if (cmd == L"--full" || cmd == L"--overflow") {
                string data(cmd == L"--full" ? 65536 : 65537, 'x');
                return fwrite(data.data(), 1, data.size(), stdout) == data.size() ? 0 : 1;
            }
            if (cmd == L"--child" && argc == 3 && wstring(argv[2]) == L"space \\") { printf("ok"); return 0; }
            if (cmd == L"connect" && argc == 3 && wstring(argv[2]) == L"slow:5555") {
                Sleep(6000);
                return 0;
            }
            if (cmd == L"-s" && argc == 10 && wstring(argv[3]) == L"shell" && wstring(argv[4]) == L"am"
                && wstring(argv[5]) == L"broadcast" && wstring(argv[6]) == L"-n"
                && wstring(argv[7]) == L"com.lx04.mic/.ControlReceiver" && wstring(argv[8]) == L"-a"
                && (wstring(argv[9]) == L"com.lx04.mic.action.MIC_ON" ||
                    wstring(argv[9]) == L"com.lx04.mic.action.MIC_OFF")) {
                if (wstring(argv[2]) == L"slow:5555" && wstring(argv[9]).ends_with(L"MIC_OFF")) {
                    Sleep(6000);
                    return 1;
                }
                printf("Broadcast completed: result=0\n"); return 0;
            }
            if (cmd == L"--interfaces") { Winsock ws; interfaces(); return 0; }
            return 2;
        }
        Winsock ws;
        protocol();
        arguments();
        audio();
        switching();
        sessionTests();
        ownership();
        adb();
        for (auto s : {Scenario::normal, Scenario::cancel, Scenario::eof, Scenario::partial,
                       Scenario::blocked, Scenario::failStart}) loopback(s);
        output("native offline passed, assertions=" + to_string(passed));
        return 0;
    } catch (const std::exception& e) { output(e.what(), true); return 1; }
}
