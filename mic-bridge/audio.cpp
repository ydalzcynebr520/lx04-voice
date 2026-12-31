#include "bridge.hpp"
#include <ws2bth.h>
#include <audioclient.h>
#include <mmdeviceapi.h>
#include <functiondiscoverykeys_devpkey.h>
#include <wrl/client.h>
#include <ctime>
#include <process.h>

namespace lx {
using Microsoft::WRL::ComPtr;

short Decoder::sample(int code) {
    static constexpr int steps[] = {
        7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,97,107,
        118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,658,724,796,876,
        963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,3327,3660,4026,4428,
        4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,15289,16818,18500,
        20350,22385,24623,27086,29794,32767
    };
    static constexpr int move[] = {-1,-1,-1,-1,2,4,6,8};
    int step = steps[index], change = step >> 3;
    if (code & 4) change += step;
    if (code & 2) change += step >> 1;
    if (code & 1) change += step >> 2;
    value = std::clamp(value + ((code & 8) ? -change : change), -32768, 32767);
    index = std::clamp(index + move[code & 7], 0, 88);
    return static_cast<short>(value);
}

void Buffer::feed(const BYTE* bytes, size_t n, Tick arrival) {
    while (n) {
        size_t take = std::min(n, packetBytes - used);
        memcpy(partial.data() + used, bytes, take);
        used += take;
        bytes += take;
        n -= take;
        if (used != packetBytes) break;
        used = 0;
        if (stats.packets) stats.gap = std::max(stats.gap, arrival - stats.last);
        else stats.first = arrival;
        stats.last = arrival;
        ++stats.packets;
        if (count + frames > capacity) {
            head = (head + frames) % capacity;
            count -= frames;
            ++stats.drops;
        }
        for (BYTE b : partial) {
            for (int code : {b >> 4, b & 15}) {
                short x = decoder.sample(code);
                pcm[(head + count++) % capacity] = x;
                stats.peak = std::max(stats.peak, static_cast<unsigned>(std::abs(static_cast<int>(x))));
            }
        }
    }
}
void Buffer::render(short* out, size_t n) {
    if (!playing && count >= 3 * frames) playing = true;
    while (playing && n && count) {
        size_t take = std::min({count, n, capacity - head});
        memcpy(out, pcm.data() + head, take * sizeof(short));
        head = (head + take) % capacity;
        count -= take;
        out += take;
        n -= take;
    }
    if (n) {
        if (playing) ++stats.underruns;
        playing = false;
        std::fill_n(out, n, short{});
    }
}
std::array<BYTE, 8> timestamp(uint64_t seconds) {
    std::array<BYTE, 8> result{};
    for (int i = 7; i >= 0; --i, seconds >>= 8) result[i] = static_cast<BYTE>(seconds);
    return result;
}

uint64_t speaker() {
    // Windows caches the paired name in UTF-8. No radio inquiry, pairing or A2DP changes.
    HKEY key;
    LSTATUS status = RegOpenKeyExW(HKEY_LOCAL_MACHINE,
        L"SYSTEM\\CurrentControlSet\\Services\\BTHPORT\\Parameters\\Devices", 0, KEY_READ, &key);
    if (status) fail("读取蓝牙设备", status);
    struct Closer { HKEY k; ~Closer() { RegCloseKey(k); } } close{key};
    uint64_t match = 0;
    for (DWORD i = 0; ; ++i) {
        wchar_t mac[256];
        DWORD len = 256;
        status = RegEnumKeyExW(key, i, mac, &len, nullptr, nullptr, nullptr, nullptr);
        if (status == ERROR_NO_MORE_ITEMS) break;
        if (status) fail("枚举蓝牙设备", status);
        if (len != 12 || wcsspn(mac, L"abcdefABCDEF0123456789") != 12) continue;
        wchar_t name[512]{};
        DWORD type{}, bytes = sizeof(name) - 2;
        if (RegGetValueW(key, mac, L"Name", RRF_RT_REG_BINARY | RRF_RT_REG_SZ,
                         &type, name, &bytes)) continue;
        string label = type == REG_SZ ? utf8(name) : string(reinterpret_cast<char*>(name));
        if (!label.starts_with("小爱触屏音箱")) continue;
        if (match) throw std::runtime_error("找到多台同名小爱触屏音箱，无法唯一确定蓝牙地址");
        match = wcstoull(mac, nullptr, 16);
    }
    if (!match) throw std::runtime_error("未找到已配对的小爱触屏音箱");
    return match;
}

wstring cable() {
    ComPtr<IMMDeviceEnumerator> devices;
    check(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                           IID_PPV_ARGS(&devices)), "MMDeviceEnumerator");
    ComPtr<IMMDeviceCollection> list;
    check(devices->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, &list), "EnumAudioEndpoints");
    UINT n;
    check(list->GetCount(&n), "render endpoints");
    wstring result;
    for (UINT i = 0; i < n; ++i) {
        ComPtr<IMMDevice> device;
        ComPtr<IPropertyStore> props;
        if (FAILED(list->Item(i, &device)) || FAILED(device->OpenPropertyStore(STGM_READ, &props))) continue;
        for (auto& key : {PKEY_Device_FriendlyName, PKEY_Device_DeviceDesc}) {
            PROPVARIANT value{};
            bool found = SUCCEEDED(props->GetValue(key, &value)) && value.vt == VT_LPWSTR
                && value.pwszVal && !_wcsnicmp(value.pwszVal, L"CABLE Input", 11)
                && wcschr(L" (", value.pwszVal[11]);
            PropVariantClear(&value);
            if (!found) continue;
            if (!result.empty()) throw std::runtime_error("多个 CABLE Input 输出端点");
            LPWSTR id;
            check(device->GetId(&id), "CABLE Input ID");
            std::unique_ptr<wchar_t, decltype(&CoTaskMemFree)> freeId(id, CoTaskMemFree);
            result = id;
            break;
        }
    }
    if (result.empty()) throw std::runtime_error("未找到活动的 CABLE Input，请检查 VB-CABLE");
    return result;
}

class Wasapi final : public Sink {
    wstring id;
    Handle wake = event(false);
    ComPtr<IAudioClient> client;
    ComPtr<IAudioRenderClient> render;
    UINT32 size = 0;
    bool running = false;
public:
    explicit Wasapi(const wstring& endpoint) : id(endpoint) {}
    HANDLE ready() const override { return wake.get(); }
    void start(Buffer& buffer) override {
        ComPtr<IMMDeviceEnumerator> enumerator;
        check(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                               IID_PPV_ARGS(&enumerator)), "MMDeviceEnumerator");
        ComPtr<IMMDevice> dev;
        check(enumerator->GetDevice(id.c_str(), &dev), "CABLE Input");
        check(dev->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, &client), "CABLE Activate");
        WAVEFORMATEX fmt{WAVE_FORMAT_PCM, 1, rate, rate * 2, 2, 16, 0};
        DWORD flags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM
                    | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY | AUDCLNT_STREAMFLAGS_NOPERSIST;
        check(client->Initialize(AUDCLNT_SHAREMODE_SHARED, flags, 300000, 0, &fmt, nullptr), "WASAPI Initialize");
        check(client->GetBufferSize(&size), "WASAPI GetBufferSize");
        check(client->SetEventHandle(wake.get()), "WASAPI SetEventHandle");
        check(client->GetService(IID_PPV_ARGS(&render)), "WASAPI GetService");
        if (!size || !write(buffer)) throw std::runtime_error("WASAPI 无可用预填缓冲");
        check(client->Start(), "WASAPI Start");
        running = true;
    }
    bool write(Buffer& buffer) override {
        UINT32 padding;
        check(client->GetCurrentPadding(&padding), "WASAPI padding");
        if (padding >= size) return false;
        UINT32 count = size - padding;
        BYTE* data;
        check(render->GetBuffer(count, &data), "WASAPI GetBuffer");
        buffer.render(reinterpret_cast<short*>(data), count);
        check(render->ReleaseBuffer(count, 0), "WASAPI ReleaseBuffer");
        return true;
    }
    ~Wasapi() { if (running) client->Stop(); }
};
std::unique_ptr<Sink> renderer(const wstring& id) { return std::make_unique<Wasapi>(id); }

static WSANETWORKEVENTS network(SOCKET s, HANDLE ready) {
    WSANETWORKEVENTS events{};
    if (WSAEnumNetworkEvents(s, ready, &events)) fail("RFCOMM events", WSAGetLastError());
    for (int index : {FD_CONNECT_BIT, FD_READ_BIT, FD_WRITE_BIT, FD_CLOSE_BIT})
        if (events.iErrorCode[index]) fail("RFCOMM 网络错误", events.iErrorCode[index]);
    if (events.lNetworkEvents & FD_CLOSE) throw std::runtime_error("蓝牙链路断开");
    return events;
}
void StreamProgress::report(Tick detect) {
    auto flush = [detect](const char* stage, std::atomic<Tick>& slot) {
        if (Tick t = slot.exchange(0)) log(timing(stage, detect, t));
    };
    flush("rfcomm", connected);
    flush("first_packet", packet);
    flush("render", rendering);
}
AudioStats stream(SOCKET s, const sockaddr* addr, int len, Sink& sink, HANDLE stop, DWORD duration,
                  std::atomic_bool* stable, StreamProgress* progress) {
    Handle ready = event();
    HANDLE wait[] = {stop, ready.get(), nullptr};
    // Nonblocking from connect onwards. Only this thread ever touches the socket and WASAPI.
    if (signaled(stop)) return {};
    if (WSAEventSelect(s, ready.get(), FD_CONNECT | FD_WRITE | FD_READ | FD_CLOSE))
        fail("RFCOMM WSAEventSelect", WSAGetLastError());
    struct Reset { SOCKET s; ~Reset() { WSAEventSelect(s, nullptr, 0); } } reset{s};
    bool connected = connect(s, addr, len) == 0;
    if (!connected) {
        int e = WSAGetLastError();
        if (e != WSAEWOULDBLOCK && e != WSAEINPROGRESS) fail("RFCOMM connect", e);
    }
    Tick deadline = now() + 10000;
    std::array<BYTE, 8> stamp{};
    int sent = 0;
    while (sent < 8) {
        if (signaled(stop)) return {};
        if (now() >= deadline) throw std::runtime_error("蓝牙连接超时");
        if (connected) {
            if (!sent) stamp = timestamp(std::time(nullptr));
            int n = send(s, reinterpret_cast<const char*>(stamp.data()) + sent, 8 - sent, 0);
            if (n > 0) { sent += n; continue; }
            if (!n || WSAGetLastError() != WSAEWOULDBLOCK) fail("RFCOMM 时间握手", WSAGetLastError());
        }
        DWORD r = WaitForMultipleObjects(2, wait, FALSE, remaining(deadline));
        if (r == WAIT_OBJECT_0) return {};
        if (r == WAIT_FAILED) fail("RFCOMM wait", GetLastError());
        if (r == WAIT_TIMEOUT || now() >= deadline) throw std::runtime_error("蓝牙连接超时");
        if (network(s, ready.get()).lNetworkEvents & FD_CONNECT) connected = true;
    }
    if (progress) progress->mark(progress->connected, now());
    if (WSAEventSelect(s, ready.get(), FD_READ | FD_CLOSE)) fail("RFCOMM read events", WSAGetLastError());
    Buffer b;
    Tick start = now(), lastRender = start;
    size_t rendered = 0;
    Tick end = duration ? start + duration : UINT64_MAX;
    for (;;) {
        Tick t = now();
        if (t >= end) return b.stats;
        Tick packetDeadline = (b.stats.packets ? b.stats.last : start) + 5000;
        if (t >= packetDeadline) throw std::runtime_error("蓝牙 5 秒未收到完整音频包");
        Tick renderDeadline = wait[2] ? lastRender + 3000 : UINT64_MAX;
        if (t >= renderDeadline) throw std::runtime_error("CABLE Input 输出超时");
        DWORD timeout = remaining(std::min({end, packetDeadline, renderDeadline}), t);
        DWORD result = WaitForMultipleObjects(wait[2] ? 3 : 2, wait, FALSE, timeout);
        if (result == WAIT_OBJECT_0) return b.stats;
        if (result == WAIT_FAILED) fail("音频事件等待", GetLastError());
        if (result == WAIT_TIMEOUT) continue;
        if (result == WAIT_OBJECT_0 + 1) {
            auto events = network(s, ready.get());
            if (!(events.lNetworkEvents & FD_READ)) continue;
            BYTE data[4096];
            int n = recv(s, reinterpret_cast<char*>(data), sizeof(data), 0);
            if (n < 0 && WSAGetLastError() == WSAEWOULDBLOCK) continue;
            if (n < 0) fail("蓝牙接收", WSAGetLastError());
            if (!n) throw std::runtime_error("蓝牙音频 EOF");
            bool first = !b.stats.packets;
            b.feed(data, n, now());
            if (first && b.stats.packets && progress) progress->mark(progress->packet, b.stats.first);
            if (!wait[2] && b.available() >= 3 * frames) {
                if (signaled(stop)) return b.stats;
                sink.start(b);
                wait[2] = sink.ready();
                if (!wait[2]) throw std::runtime_error("WASAPI 缺少输出事件");
                lastRender = now();
                if (progress) progress->mark(progress->rendering, lastRender);
            }
        }
        if (wait[2] && (result == WAIT_OBJECT_0 + 2 || signaled(wait[2]))) {
            auto available = b.available();
            auto underruns = b.stats.underruns;
            if (!sink.write(b)) continue;
            lastRender = now();
            if (stable && !stable->load()) {
                if (underruns != b.stats.underruns) rendered = 0;
                else rendered += available - b.available();
                if (rendered >= rate * 10) *stable = true;
            }
        }
    }
}

Session::Session(Devices selected, DWORD ms) : devices(std::move(selected)), duration(ms) {
    worker.reset(reinterpret_cast<HANDLE>(_beginthreadex(nullptr, 0, run, this, 0, nullptr)));
    if (!worker) throw std::runtime_error("无法启动音频线程");
}
void Session::stop() {
    SetEvent(cancel.get());
    if (worker) {
        WaitForSingleObject(worker.get(), INFINITE);
        worker.reset();
    }
}
unsigned __stdcall Session::run(void* arg) {
    auto& self = *static_cast<Session*>(arg);
    try {
        if (!self.devices.address) throw std::runtime_error("RFCOMM 缺少蓝牙地址");
        Com com;
        auto sink = renderer(self.devices.endpoint);
        Socket s(socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM));
        SOCKADDR_BTH remote{};
        remote.addressFamily = AF_BTH;
        remote.btAddr = self.devices.address;
        remote.port = 22;
        self.stats = stream(s.fd, reinterpret_cast<sockaddr*>(&remote), sizeof(remote),
                            *sink, self.cancel.get(), self.duration, &self.stable, &self.progress);
    } catch (const std::exception& e) {
        self.error = e.what();
    }
    return 0;
}
} // namespace lx
