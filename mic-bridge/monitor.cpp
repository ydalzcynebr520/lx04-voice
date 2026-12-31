#include "bridge.hpp"
#include <audiopolicy.h>
#include <mmdeviceapi.h>
#include <wrl.h>
#include <atomic>

namespace lx {
using namespace Microsoft::WRL;

// Callback threads never enumerate, unregister or wait. The event belongs to this COM
// object, not to a stack frame that might disappear before an in-flight callback returns.
class Notices final : public RuntimeClass<RuntimeClassFlags<ClassicCom>,
        IMMNotificationClient, IAudioSessionNotification, IAudioSessionEvents> {
public:
    Handle wake = event(false);
    std::atomic_bool dirty{true};
    HRESULT changed(bool topology = false) {
        if (topology) dirty = true;
        SetEvent(wake.get());
        return S_OK;
    }
    IFACEMETHODIMP OnDefaultDeviceChanged(EDataFlow f, ERole, LPCWSTR) override {
        return f == eRender ? S_OK : changed(true);
    }
    IFACEMETHODIMP OnDeviceAdded(LPCWSTR) override { return changed(true); }
    IFACEMETHODIMP OnDeviceRemoved(LPCWSTR) override { return changed(true); }
    IFACEMETHODIMP OnDeviceStateChanged(LPCWSTR, DWORD) override { return changed(true); }
    IFACEMETHODIMP OnPropertyValueChanged(LPCWSTR, const PROPERTYKEY) override { return S_OK; }
    IFACEMETHODIMP OnSessionCreated(IAudioSessionControl*) override { return changed(); }
    IFACEMETHODIMP OnStateChanged(AudioSessionState) override { return changed(); }
    IFACEMETHODIMP OnSessionDisconnected(AudioSessionDisconnectReason) override { return changed(true); }
    IFACEMETHODIMP OnDisplayNameChanged(LPCWSTR, LPCGUID) override { return S_OK; }
    IFACEMETHODIMP OnIconPathChanged(LPCWSTR, LPCGUID) override { return S_OK; }
    IFACEMETHODIMP OnSimpleVolumeChanged(float, BOOL, LPCGUID) override { return S_OK; }
    IFACEMETHODIMP OnChannelVolumeChanged(DWORD, float*, DWORD, LPCGUID) override { return S_OK; }
    IFACEMETHODIMP OnGroupingParamChanged(LPCGUID, LPCGUID) override { return S_OK; }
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
    bool registered = false;
    vector<std::unique_ptr<Subscription>> subscriptions;
    ~Endpoint() {
        if (registered) manager->UnregisterSessionNotification(notices.Get());
    }

    // Keep live subscriptions at the front. A stable enumeration needs one
    // pointer comparison per session and no new subscription allocations.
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
        int count = 0;
        check(sessions->GetCount(&count), "GetSessionCount");
        bool busy = false;
        HRESULT error = S_OK;
        size_t live = 0;
        for (int i = 0; i < count; ++i) {
            ComPtr<IAudioSessionControl> control;
            HRESULT hr = sessions->GetSession(i, &control);
            if (FAILED(hr)) { error = hr; continue; }
            if (notices) track(control.Get(), live, events);
            AudioSessionState state{};
            hr = control->GetState(&state);
            if (FAILED(hr)) { error = hr; continue; }
            if (state == AudioSessionStateExpired) continue;
            if (notices) ++live;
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
    vector<std::unique_ptr<Endpoint>> defaults;
    bool registered = false, events = true;
    Tick refreshed = 0;
    explicit Impl(bool observe) {
        if (observe && !(cb = Make<Notices>())) throw std::bad_alloc();
    }
    ~Impl() { clear(); }
    void clear() {
        defaults.clear();
        if (registered) devices->UnregisterEndpointNotificationCallback(cb.Get());
        registered = false;
        devices.Reset();
        if (cb) cb->dirty = true;
    }
    void refresh(bool rebuild) {
        if (!devices) {
            check(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                   IID_PPV_ARGS(&devices)), "Core Audio");
        }
        if (cb && !registered) registered = SUCCEEDED(devices->RegisterEndpointNotificationCallback(cb.Get()));
        vector<std::unique_ptr<Endpoint>> next;
        for (auto role : {eConsole, eMultimedia, eCommunications}) {
            ComPtr<IMMDevice> device;
            HRESULT hr = devices->GetDefaultAudioEndpoint(eCapture, role, &device);
            if (hr == HRESULT_FROM_WIN32(ERROR_NOT_FOUND)) continue;
            check(hr, "默认录音设备");
            LPWSTR id;
            check(device->GetId(&id), "Capture endpoint ID");
            std::unique_ptr<wchar_t, decltype(&CoTaskMemFree)> freeId(id, CoTaskMemFree);
            if (std::any_of(next.begin(), next.end(), [id](auto& ep) { return ep->id == id; })) continue;
            if (!rebuild) {
                auto same = std::find_if(defaults.begin(), defaults.end(), [id](auto& ep) {
                    return ep && ep->registered && ep->id == id;
                });
                if (same != defaults.end()) {
                    next.push_back(std::move(*same));
                    continue;
                }
            }
            auto ep = std::make_unique<Endpoint>();
            ep->id = id;
            ep->notices = cb;
            check(device->Activate(__uuidof(IAudioSessionManager2), CLSCTX_ALL, nullptr,
                                   &ep->manager), "IAudioSessionManager2");
            if (cb) ep->registered = SUCCEEDED(ep->manager->RegisterSessionNotification(cb.Get()));
            next.push_back(std::move(ep));
        }
        defaults.swap(next);
        refreshed = now();
    }
    bool sample() {
        bool rebuild = !cb || cb->dirty.exchange(false);
        if (rebuild || !registered || now() - refreshed >= 30000) refresh(rebuild);
        events = registered;
        bool busy = false;
        std::exception_ptr failure;
        for (auto& ep : defaults) {
            if (!ep->registered) events = false;
            try { busy |= ep->scan(events); }
            catch (...) { failure = std::current_exception(); }
            if (busy && !cb) return true;
        }
        if (failure && !busy) std::rethrow_exception(failure);
        if (failure) cb->dirty = true;
        return busy;
    }
};
Monitor::Monitor(bool observe) : impl(std::make_unique<Impl>(observe)) {}
Monitor::~Monitor() = default;
bool Monitor::busy() {
    try { return impl->sample(); }
    catch (...) { impl->clear(); throw; }
}
HANDLE Monitor::changed() const { return impl->cb ? impl->cb->wake.get() : nullptr; }
void Monitor::invalidate() { impl->clear(); }
DWORD Monitor::watchdog(DWORD requested) const {
    return std::min<DWORD>(requested, impl->events ? 5000 : 500);
}
} // namespace lx
