#include "bridge.hpp"
#include <audiopolicy.h>
#include <mmdeviceapi.h>
#include <functiondiscoverykeys_devpkey.h>
#include <wrl.h>
#include <atomic>

namespace lx {
using namespace Microsoft::WRL;

static bool isCableOutput(IMMDevice* device) {
    ComPtr<IPropertyStore> props;
    check(device->OpenPropertyStore(STGM_READ, &props), "读取 CABLE Output 录音端点属性");
    bool named = false;
    for (const auto& key : {PKEY_Device_FriendlyName, PKEY_Device_DeviceDesc}) {
        PROPVARIANT value{};
        bool text = SUCCEEDED(props->GetValue(key, &value)) && value.vt == VT_LPWSTR &&
                    value.pwszVal && *value.pwszVal;
        bool match = text && cableOutputLabel(value.pwszVal);
        named |= text;
        PropVariantClear(&value);
        if (match) return true;
    }
    if (!named) throw std::runtime_error("无法识别录音端点名称，无法确认 CABLE Output");
    return false;
}

// Callback threads never enumerate, unregister or wait. The event belongs to this COM
// object, not to a stack frame that might disappear before an in-flight callback returns.
class Notices final : public RuntimeClass<RuntimeClassFlags<ClassicCom>,
        IMMNotificationClient, IAudioSessionEvents> {
public:
    Handle wake = event(false);
    std::atomic_bool dirty{true};
    HRESULT changed(bool topology = false) {
        if (topology) dirty = true;
        SetEvent(wake.get());
        return S_OK;
    }
    IFACEMETHODIMP OnDefaultDeviceChanged(EDataFlow, ERole, LPCWSTR) override {
        // The selected endpoint is independent of the system default. Still
        // refresh on every default-role notification so a driver topology change
        // cannot leave a stale CABLE Output set behind.
        return changed(true);
    }
    IFACEMETHODIMP OnDeviceAdded(LPCWSTR) override { return changed(true); }
    IFACEMETHODIMP OnDeviceRemoved(LPCWSTR) override { return changed(true); }
    IFACEMETHODIMP OnDeviceStateChanged(LPCWSTR, DWORD) override { return changed(true); }
    IFACEMETHODIMP OnPropertyValueChanged(LPCWSTR, const PROPERTYKEY key) override {
        return key == PKEY_Device_FriendlyName || key == PKEY_Device_DeviceDesc ? changed(true) : S_OK;
    }
    IFACEMETHODIMP OnStateChanged(AudioSessionState) override { return changed(); }
    IFACEMETHODIMP OnSessionDisconnected(AudioSessionDisconnectReason) override { return changed(true); }
    IFACEMETHODIMP OnDisplayNameChanged(LPCWSTR, LPCGUID) override { return S_OK; }
    IFACEMETHODIMP OnIconPathChanged(LPCWSTR, LPCGUID) override { return S_OK; }
    IFACEMETHODIMP OnSimpleVolumeChanged(float, BOOL, LPCGUID) override { return S_OK; }
    IFACEMETHODIMP OnChannelVolumeChanged(DWORD, float*, DWORD, LPCGUID) override { return S_OK; }
    IFACEMETHODIMP OnGroupingParamChanged(LPCGUID, LPCGUID) override { return S_OK; }
};

// A session-created callback may precede (or be absent from) GetSessionEnumerator.
// Each endpoint owns its own inbox. Only the MTA monitor thread calls GetState or
// subscribes. Callback threads take a reference and signal, never wait on audio RPCs.
class Incoming final : public RuntimeClass<RuntimeClassFlags<ClassicCom>, IAudioSessionNotification> {
    struct Node { ComPtr<IAudioSessionControl> control; Node* next; };
    std::atomic<Node*> head{nullptr};
    std::atomic_bool missed{false};
public:
    ComPtr<Notices> notices;
    IFACEMETHODIMP OnSessionCreated(IAudioSessionControl* control) override {
        auto node = control ? new (std::nothrow) Node{control, head.load()} : nullptr;
        if (!node) missed = true;
        else while (!head.compare_exchange_weak(node->next, node)) {}
        return notices->changed();
    }
    void collect(vector<ComPtr<IAudioSessionControl>>* into) {
        Node* list = head.exchange(nullptr);
        while (list) {
            std::unique_ptr<Node> node(list);
            list = node->next;
            if (into) {
                try { into->push_back(std::move(node->control)); }
                catch (...) { missed = true; into = nullptr; }
            }
        }
    }
    bool incomplete() { return missed.exchange(false); }
    ~Incoming() { collect(nullptr); }
};

struct Subscription {
    ComPtr<IAudioSessionControl> control;
    ComPtr<Notices> notices;
    bool registered = false;
    ~Subscription() {
        if (registered) control->UnregisterAudioSessionNotification(notices.Get());
    }
};
struct Endpoint {
    wstring id;
    ComPtr<IAudioSessionManager2> manager;
    ComPtr<Notices> notices;
    ComPtr<Incoming> incoming;
    vector<ComPtr<IAudioSessionControl>> created;
    bool registered = false, retrying = false;
    vector<std::unique_ptr<Subscription>> subscriptions;
    ~Endpoint() {
        if (registered) manager->UnregisterSessionNotification(incoming.Get());
    }

    // Keep live subscriptions at the front, reusing registrations on stable scans.
    void track(IAudioSessionControl* control, size_t live, bool& events) {
        auto found = std::find_if(subscriptions.begin() + live, subscriptions.end(), [&](auto& sub) {
            return sub->control.Get() == control;
        });
        if (found == subscriptions.end()) {
            auto sub = std::make_unique<Subscription>();
            sub->control = control;
            sub->notices = notices;
            subscriptions.push_back(std::move(sub));
            found = subscriptions.end() - 1;
        }
        if (!(*found)->registered) {
            (*found)->registered = SUCCEEDED(control->RegisterAudioSessionNotification(notices.Get()));
            if (!(*found)->registered) events = false;
        }
        subscriptions[live].swap(*found);
    }

    bool scan(bool& events) {
        ComPtr<IAudioSessionEnumerator> sessions;
        check(manager->GetSessionEnumerator(&sessions), "GetSessionEnumerator");
        return scanSessions(sessions.Get(), events);
    }
    bool scanSessions(IAudioSessionEnumerator* sessions, bool& events) {
        int count = 0;
        check(sessions->GetCount(&count), "GetSessionCount");
        bool busy = false;
        HRESULT error = S_OK;
        size_t live = 0;
        if (incoming) {
            incoming->collect(&created);
            if (incoming->incomplete()) error = E_OUTOFMEMORY;
        }
        // Keep callback-only controls until expiration, even if initially inactive.
        // Merge identical pointers so an expired subscription is unregistered just once.
        vector<ComPtr<IAudioSessionControl>> all;
        for (int i = 0; i < count; ++i) {
            ComPtr<IAudioSessionControl> control;
            HRESULT hr = sessions->GetSession(i, &control);
            if (FAILED(hr)) { error = hr; continue; }
            all.push_back(std::move(control));
        }
        size_t enumerated = all.size();
        vector<ComPtr<IAudioSessionControl>> notified;
        notified.swap(created);
        for (auto& control : notified) {
            if (std::none_of(all.begin(), all.end(), [&](auto& c) { return c.Get() == control.Get(); }))
                all.push_back(std::move(control));
        }
        for (size_t i = 0; i < all.size(); ++i) {
            auto& control = all[i];
            if (notices) track(control.Get(), live, events);
            AudioSessionState state{};
            HRESULT hr = control->GetState(&state);
            if (SUCCEEDED(hr) && state == AudioSessionStateExpired) continue;
            // A first enumeration can race the creation notification. Don't retire
            // that notification until the enumerated control yields a valid state.
            bool pending = i >= enumerated || (FAILED(hr) && std::any_of(notified.begin(), notified.end(),
                [&](auto& c) { return c.Get() == control.Get(); }));
            if (pending) created.push_back(control);
            if (notices && (SUCCEEDED(hr) || pending)) ++live;
            if (FAILED(hr)) { error = hr; continue; }
            // Continue tracking every session, but one confirmed client is sufficient.
            if (busy || state != AudioSessionStateActive) continue;
            ComPtr<IAudioSessionControl2> ctl;
            hr = control.As(&ctl);
            if (FAILED(hr)) { error = hr; continue; }
            HRESULT system = ctl->IsSystemSoundsSession();
            if (FAILED(system)) { error = system; continue; }
            if (system != S_FALSE) continue;
            DWORD pid = 0;
            hr = ctl->GetProcessId(&pid);
            if (FAILED(hr)) { error = hr; continue; }
            if (application(true, system, pid)) {
                if (!notices) return true;
                busy = true;
            }
        }
        subscriptions.resize(live);
        if (!busy) check(error, "Capture session");
        return busy;
    }
};

struct Monitor::Impl {
    ComPtr<Notices> cb;
    ComPtr<IMMDeviceEnumerator> devices;
    vector<std::unique_ptr<Endpoint>> outputs;
    bool registered = false, events = true;
    Tick refreshed = 0;
    explicit Impl(bool observe) {
        if (observe && !(cb = Make<Notices>())) throw std::bad_alloc();
    }
    ~Impl() { clear(); }
    void clear() {
        outputs.clear();
        if (registered) devices->UnregisterEndpointNotificationCallback(cb.Get());
        registered = false;
        devices.Reset();
        if (cb) cb->dirty = true;
    }
    std::exception_ptr partial;
    void refresh() {
        if (!devices) {
            check(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                   IID_PPV_ARGS(&devices)), "Core Audio");
        }
        if (cb && !registered) registered = SUCCEEDED(devices->RegisterEndpointNotificationCallback(cb.Get()));
        ComPtr<IMMDeviceCollection> list;
        check(devices->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, &list), "枚举 CABLE Output 录音端点");
        UINT count = 0;
        check(list->GetCount(&count), "获取 CABLE Output 录音端点列表");
        vector<std::unique_ptr<Endpoint>> next;
        partial = {};
        for (UINT i = 0; i < count; ++i) try {
            ComPtr<IMMDevice> device;
            check(list->Item(i, &device), "获取 CABLE Output 录音端点");
            if (!isCableOutput(device.Get())) continue;
            LPWSTR id = nullptr;
            check(device->GetId(&id), "CABLE Output ID");
            std::unique_ptr<wchar_t, decltype(&CoTaskMemFree)> freeId(id, CoTaskMemFree);
            if (!id || !*id) throw std::runtime_error("CABLE Output 录音端点 ID 为空");
            if (std::any_of(next.begin(), next.end(), [id](auto& ep) { return ep->id == id; })) continue;
            auto same = std::find_if(outputs.begin(), outputs.end(), [id](auto& ep) {
                return ep && ep->registered && ep->id == id;
            });
            if (same != outputs.end()) {
                next.push_back(std::move(*same));
                continue;
            }
            auto ep = std::make_unique<Endpoint>();
            ep->id = id;
            ep->notices = cb;
            check(device->Activate(__uuidof(IAudioSessionManager2), CLSCTX_ALL, nullptr,
                                   &ep->manager), "CABLE Output IAudioSessionManager2");
            if (cb) {
                ep->incoming = Make<Incoming>();
                if (!ep->incoming) throw std::bad_alloc();
                ep->incoming->notices = cb;
                ep->registered = SUCCEEDED(ep->manager->RegisterSessionNotification(ep->incoming.Get()));
            }
            next.push_back(std::move(ep));
        } catch (...) { partial = std::current_exception(); }
        outputs.swap(next);
        refreshed = now();
    }
    bool sample() {
        bool rebuild = !cb || cb->dirty.exchange(false);
        if (rebuild || outputs.empty() || partial || !registered || now() - refreshed >= 30000) {
            try { refresh(); }
            catch (...) { clear(); throw; }
        }
        if (outputs.empty()) throw std::runtime_error("没有可用的 CABLE Output 录音端点");
        events = registered && !partial;
        bool busy = false;
        std::exception_ptr failure = partial;
        for (auto& ep : outputs) {
            if (!ep->registered) events = false;
            try {
                busy |= ep->scan(events);
                ep->retrying = false;
            }
            catch (...) {
                failure = std::current_exception();
                events = false;
                // Give a newly announced session one retry in its original inbox.
                // Persistent failures still reopen just the affected manager.
                if (ep->created.empty() || ep->retrying) ep->id.clear();
                ep->retrying = true;
            }
            if (busy && !cb) return true;
        }
        if (failure && cb) cb->dirty = true;
        if (failure && !busy) std::rethrow_exception(failure);
        if (cb && !busy && cb->dirty.load()) throw std::runtime_error("CABLE Output 录音端点正在切换");
        return busy;
    }
};
Monitor::Monitor(bool observe) : impl(std::make_unique<Impl>(observe)) {}
Monitor::~Monitor() = default;
bool Monitor::busy() { return impl->sample(); }
HANDLE Monitor::changed() const { return impl->cb ? impl->cb->wake.get() : nullptr; }
void Monitor::invalidate() { impl->clear(); }
DWORD Monitor::watchdog(DWORD requested) const {
    return std::min<DWORD>(requested, impl->events ? 5000 : 500);
}
} // namespace lx
