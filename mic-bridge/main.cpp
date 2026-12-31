#include "bridge.hpp"
#include <shellapi.h>

namespace lx {
static HANDLE quit;
static bool resumed = false;
static BOOL WINAPI interrupt(DWORD) {
    SetEvent(quit);
    return TRUE;
}
static LRESULT CALLBACK windowProc(HWND window, UINT message, WPARAM w, LPARAM l) {
    switch (message) {
        case WM_CLOSE: SetEvent(quit); return 0;
        case WM_QUERYENDSESSION: SetEvent(quit); return TRUE;
        case WM_ENDSESSION: if (w) SetEvent(quit); return 0;
        case WM_POWERBROADCAST:
            if (w == PBT_APMSUSPEND || w == PBT_APMRESUMEAUTOMATIC || w == PBT_APMRESUMESUSPEND)
                resumed = true;
            return TRUE;
    }
    return DefWindowProcW(window, message, w, l);
}
struct Window {
    HWND window;
    Window() {
        WNDCLASSW cls{};
        cls.lpfnWndProc = windowProc;
        cls.hInstance = GetModuleHandleW(nullptr);
        cls.lpszClassName = L"LX04MicBridgeWindow";
        if (!RegisterClassW(&cls)) fail("RegisterClass", GetLastError());
        window = CreateWindowExW(0, cls.lpszClassName, L"LX04 Mic", WS_POPUP,
            0, 0, 0, 0, nullptr, nullptr, cls.hInstance, nullptr);
        if (!window) fail("CreateWindow", GetLastError());
    }
    ~Window() { DestroyWindow(window); }
};
enum class Wake { stop, audio, changed, power, timeout };
static Wake waitFor(HANDLE stop, HANDLE changed, Session* session, Tick deadline) {
    HANDLE handles[] = {stop, changed, nullptr};
    DWORD n = changed ? 2 : 1;
    if (session) handles[n++] = session->thread();
    for (;;) {
        DWORD result = MsgWaitForMultipleObjectsEx(n, handles, remaining(deadline), QS_ALLINPUT, MWMO_INPUTAVAILABLE);
        if (result == WAIT_FAILED) fail("等待桥接事件", GetLastError());
        if (result == WAIT_OBJECT_0) return Wake::stop;
        if (result == WAIT_TIMEOUT) return Wake::timeout;
        if (result != WAIT_OBJECT_0 + n)
            return changed && result == WAIT_OBJECT_0 + 1 ? Wake::changed : Wake::audio;
        // Ordinary window traffic must neither trigger an audio scan nor extend a deadline.
        MSG message;
        while (PeekMessageW(&message, nullptr, 0, 0, PM_REMOVE)) {
            if (message.message == WM_QUIT) SetEvent(stop);
            DispatchMessageW(&message);
        }
        if (resumed) return Wake::power;
        if (now() >= deadline) return Wake::timeout;
    }
}

static string boolean(bool b) { return b ? "true" : "false"; }
static void local(Monitor& monitor) {
    vectors();
    bool busy = monitor.busy();
    log("player and ADPCM ok, broadcast control protocol ok, switcher debounce ok, "
        "Core Audio monitor ok, busy=" + boolean(busy) + ", local check passed");
}
static void status(Monitor& monitor) {
    auto old = legacy();
    string pids;
    for (auto pid : old) pids += (pids.empty() ? "" : ",") + to_string(pid);
    bool bt = false, render = false;
#ifndef LX04_TEST_CLI
    try { bt = speaker() != 0; } catch (...) {}
    try { render = !cable().empty(); } catch (...) {}
#endif
    string busy = "null";
    try { busy = boolean(monitor.busy()); } catch (...) {}
    output("{\"native\":true,\"owner\":" + boolean(mutexPresent(ownerName) || mutexPresent(daemonName))
        + ",\"legacy_roots\":[" + pids + "],\"busy\":" + busy + ",\"speaker\":" + boolean(bt)
        + ",\"cable_input\":" + boolean(render) + "}");
}

// Signal cancellation before OFF. Keep both locks until the audio thread has joined.
struct Operation {
    Control& control;
    std::unique_ptr<Session> session;
    bool attempted = false;
    explicit Operation(Control& c) : control(c) {}
    bool release() {
        attempted = true;
        if (session) session->requestStop();
        bool off = control.release();
        session.reset();
        return off;
    }
    ~Operation() { if (!attempted && (session || control.pending)) release(); }
};

static void hardware(Control& control, HANDLE stop) {
    Monitor monitor(false);
    local(monitor);
    Devices devices{cable(), speaker()};
    Operation op(control);
    Tick started = now();
    control.send(On, stop);
    if (signaled(stop)) throw std::runtime_error("自检取消");
    op.session = std::make_unique<Session>(devices, 15000);
    auto wake = waitFor(stop, nullptr, op.session.get(), started + 35000);
    if (wake == Wake::stop) throw std::runtime_error("自检取消");
    if (wake != Wake::audio) throw std::runtime_error("自检中断或超时");
    if (!op.session->error.empty()) throw std::runtime_error(op.session->error);
    auto stats = op.session->stats;
    if (!op.release()) throw std::runtime_error("自检结束时 MIC_OFF 失败");
    if (stats.packets <= 50) throw std::runtime_error("采集太短");
    if (stats.peak <= 20) throw std::runtime_error("录到的是静音");
    log("OK 首包 " + to_string(stats.first - started) + " ms，包数 " + to_string(stats.packets)
        + "，峰值 " + to_string(stats.peak) + "，最大间隔 " + to_string(stats.gap)
        + " ms，断续 " + to_string(stats.underruns) + "，丢包 " + to_string(stats.drops));
}

static void run(const Options& o, Control& control, HANDLE stop) {
    bool simulate = o.mode == Mode::simulate;
    std::unique_ptr<Monitor> monitor;
    wstring readyName;
    if (!simulate) {
        monitor = std::make_unique<Monitor>();
        readyName = wstring(stopName) + L".Ready." + to_wstring(GetCurrentProcessId()) +
                    L"." + (o.adb ? L"adb" : to_wstring(o.port));
    }
    Operation op(control);
    Handle ready;
    Switch state{o.debounce, o.retry};
    Tick nextError = 0, previous = now();
    const Tick end = previous + o.simulate;
    const Tick limit = end + o.debounce + 15000;
    log(string(simulate ? "start simulation" : "start auto mode") +
        (o.adb ? " control=adb" : " control=udp port=" + to_string(o.port)) +
        " no_audio=" + boolean(o.noAudio));
    bool linkError = false;
    while (!signaled(stop)) {
        Tick t = now();
        bool reset = resumed || (!simulate && !state.pending && t - previous > 12000);
        resumed = false;
        previous = t;
        if (reset) {
            if (monitor) monitor->invalidate();
            ready.reset();
            state.since.reset();
            log("电源状态变化，重新检查录音端点");
        }
        bool lost = op.session && signaled(op.session->thread());
        if (op.session && op.session->stable.load()) state.failures = 0;
        if (lost) {
            linkError = true;
            log(op.session->error.empty() ? "蓝牙链路关闭" : op.session->error, true);
        }
        std::optional<bool> busy;
        if (simulate) {
            busy = t < end;
            if (t >= limit) throw std::runtime_error("模拟切换超时");
            if (!*busy && !state.active && !state.pending) break;
        } else if (!state.pending && !lost && !(reset && state.active)) {
            try { busy = monitor->busy(); }
            catch (const std::exception& e) {
                ready.reset();
                if (t >= nextError) { log(e.what(), true); nextError = t + 15000; }
            }
            // Even an idle sample must succeed before publishing a usable monitor.
            if (busy.has_value() && !ready && !signaled(stop)) {
                ready.reset(CreateMutexW(nullptr, FALSE, readyName.c_str()));
                if (!ready) fail("创建后台就绪标记", GetLastError());
            }
        }
        t = now();
        auto task = state.sample(busy, t, lost || reset);
        if (task == Task::activate) {
            try {
                if (!legacy().empty()) throw std::runtime_error("检测到旧桥接进程，暂缓 MIC_ON");
                Devices selected{};
                if (!o.noAudio) selected = {cable(), speaker()};
                control.prepare(stop);
                // Discovery can take longer than a short recording. Recheck before ON.
                if ((simulate && now() >= end) || (monitor && !monitor->busy())) {
                    state.since.reset();
                    continue;
                }
                op.attempted = false;
                control.send(On, stop);
                if (signaled(stop)) break;
                if (!o.noAudio) op.session = std::make_unique<Session>(selected);
                state.started(now(), o.noAudio);
                linkError = false;
                log("mic_on");
            } catch (const std::exception& e) {
                if (!signaled(stop)) log(e.what(), true);
                bool off = op.release();
                state.finished(now(), true, !off);
            }
            continue;
        }
        if (task == Task::release) {
            if (state.pending && !simulate && !o.adb && t >= state.offDeadline) {
                log("MIC_OFF 连续 25 秒未确认，音频已关闭，停止向旧地址重发，下次占用重新发现设备", true);
                control.pending = false;
                state.finished(now(), true, false);
                continue;
            }
            bool off = op.release();
            state.finished(now(), lost || reset, !off);
            log(string("mic_off (") + (lost ? "link" : reset ? "resume" : !busy ? "monitor" : "idle")
                + (off ? ")" : ") pending"));
            continue;
        }
        Tick deadline = state.due ? state.due : UINT64_MAX;
        HANDLE changed = nullptr;
        if (simulate) {
            deadline = std::min(deadline, *busy ? end : limit);
        } else if (!state.pending) {
            changed = monitor->changed();
            DWORD interval = monitor->watchdog(o.poll);
            if (!busy) interval = std::min<DWORD>(interval, 1000);
            deadline = std::min(deadline, t + interval);
        }
        if (waitFor(stop, changed, op.session.get(), deadline) == Wake::stop) break;
    }
    ready.reset();
    bool off = op.attempted ? !control.pending : op.release();
    if (!off) throw std::runtime_error("关闭时 MIC_OFF 未确认");
    if (simulate) {
        log("simulation done: mic_on=" + to_string(state.ons) + " mic_off=" + to_string(state.offs));
        if (!state.ons || linkError || signaled(stop)) throw std::runtime_error("模拟未成功完成");
    }
}

int execute(const Options& o, HANDLE stop) {
    if (o.mode == Mode::help) {
        output("lx04-mic [--ping | --mic on|off | --check | --check-local | --simulate-busy SECONDS | "
               "--status | --stop] [--no-audio] [--transport udp|adb] [--adb PATH] [--serial SERIAL] "
               "[--port PORT] [--peer IPv4] [--debounce 1.2] [--retry 3] [--poll 2]");
        return 0;
    }
    if (o.mode == Mode::stop) {
        Handle signal(OpenEventW(EVENT_MODIFY_STATE, FALSE, stopName));
        if (!signal || !SetEvent(signal.get())) fail("没有可协作停止的本会话原生后台实例", GetLastError());
        output("stop requested");
        return 0;
    }
    if (o.mode == Mode::local || o.mode == Mode::status) {
        Com com;
        Monitor monitor(false);
        if (o.mode == Mode::local) local(monitor); else status(monitor);
        return 0;
    }
    Control control(o);
    if (o.mode == Mode::ping) {
        control.send(Ping, stop);
        output("OK");
        return 0;
    }
    Lease owner;
    bool daemon = o.mode == Mode::automatic;
    if (!owner.acquire()) {
        if (daemon) { log("another bridge instance already running; exit"); return 0; }
        log("桥接服务或其他麦克风操作正在运行，已拒绝抢占。请先结束原操作", true);
        return 3;
    }
    auto old = legacy();
    if (!old.empty()) {
        log("发现未参加互斥的旧桥接 PID " + to_string(old.front()) +
            "，逻辑实例数 " + to_string(old.size()) + "，已拒绝抢占", true);
        return 3;
    }
    if (o.mode == Mode::on || o.mode == Mode::off) {
        try { control.send(o.mode == Mode::on ? On : Off, stop); }
        catch (...) { control.release(); throw; }
        output("OK");
        return 0; // intentional manual ON, Android owns the no-peer timeout
    }
    Com com;
    Window window;
    Handle signal;
    if (daemon) {
        HANDLE created = CreateEventW(nullptr, TRUE, FALSE, stopName);
        DWORD status = GetLastError();
        signal.reset(created);
        if (!signal || status == ERROR_ALREADY_EXISTS) fail("创建停止事件", status);
        quit = stop = signal.get();
    }
    if (o.mode == Mode::hardware) hardware(control, stop);
    else run(o, control, stop);
    return 0;
}
} // namespace lx

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    using namespace lx;
    try {
        auto marker = identify();
        int count;
        auto args = CommandLineToArgvW(GetCommandLineW(), &count);
        if (!args) fail("CommandLineToArgvW", GetLastError());
        std::unique_ptr<LPWSTR, decltype(&LocalFree)> freeArgs(args, LocalFree);
        auto o = parse(count, args);
        if (o.mode != Mode::help && o.mode != Mode::stop && o.mode != Mode::status && o.mode != Mode::off)
            requireStorage();
        // Read-only commands and cooperative stop need no network or cancellation setup.
        if (o.mode == Mode::help || o.mode == Mode::stop || o.mode == Mode::status || o.mode == Mode::local)
            return execute(o, nullptr);
        Winsock ws;
        auto stop = event();
        quit = stop.get();
        SetConsoleCtrlHandler(interrupt, TRUE);
        return execute(o, stop.get());
    } catch (const std::exception& e) {
        lx::log(e.what(), true);
        return 1;
    }
}
