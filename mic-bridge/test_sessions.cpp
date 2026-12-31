// Exercise the production subscription and callback paths with in-memory COM objects.
// This translation unit replaces monitor.obj only in the native offline test executable.
#include "monitor.cpp"
#include <thread>

namespace lx {
struct TestControl final : RuntimeClass<RuntimeClassFlags<ClassicCom>, IAudioSessionControl2> {
    AudioSessionState state = AudioSessionStateInactive;
    HRESULT result = S_OK;
    unsigned registrations = 0, removals = 0;
    bool reject = false;
    ComPtr<IAudioSessionEvents> callback;
    IFACEMETHODIMP GetState(AudioSessionState* out) override { *out = state; return result; }
    IFACEMETHODIMP GetDisplayName(LPWSTR*) override { return E_NOTIMPL; }
    IFACEMETHODIMP SetDisplayName(LPCWSTR, LPCGUID) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetIconPath(LPWSTR*) override { return E_NOTIMPL; }
    IFACEMETHODIMP SetIconPath(LPCWSTR, LPCGUID) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetGroupingParam(GUID*) override { return E_NOTIMPL; }
    IFACEMETHODIMP SetGroupingParam(LPCGUID, LPCGUID) override { return E_NOTIMPL; }
    IFACEMETHODIMP RegisterAudioSessionNotification(IAudioSessionEvents* sink) override {
        if (reject) return E_FAIL;
        ++registrations; callback = sink; return S_OK;
    }
    IFACEMETHODIMP UnregisterAudioSessionNotification(IAudioSessionEvents*) override {
        ++removals; callback.Reset(); return S_OK;
    }
    IFACEMETHODIMP GetSessionIdentifier(LPWSTR*) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetSessionInstanceIdentifier(LPWSTR*) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetProcessId(DWORD* pid) override { *pid = GetCurrentProcessId() + 1; return S_OK; }
    IFACEMETHODIMP IsSystemSoundsSession() override { return S_FALSE; }
    IFACEMETHODIMP SetDuckingPreference(BOOL) override { return E_NOTIMPL; }
};
struct TestEnumerator final : RuntimeClass<RuntimeClassFlags<ClassicCom>, IAudioSessionEnumerator> {
    vector<ComPtr<TestControl>> rows;
    IFACEMETHODIMP GetCount(int* count) override { *count = static_cast<int>(rows.size()); return S_OK; }
    IFACEMETHODIMP GetSession(int i, IAudioSessionControl** out) override {
        *out = rows.at(i).Get(); (*out)->AddRef(); return S_OK;
    }
};

static HRESULT copyText(const wchar_t* text, LPWSTR* out) {
    auto bytes = (wcslen(text) + 1) * sizeof(wchar_t);
    *out = static_cast<LPWSTR>(CoTaskMemAlloc(bytes));
    if (!*out) return E_OUTOFMEMORY;
    memcpy(*out, text, bytes);
    return S_OK;
}
struct TestDevice final : RuntimeClass<RuntimeClassFlags<ClassicCom>, IMMDevice,
                                      IPropertyStore, IAudioSessionManager2> {
    const wchar_t *id, *friendly, *desc;
    ComPtr<TestEnumerator> sessions = Make<TestEnumerator>();
    ComPtr<IAudioSessionNotification> inbox;
    unsigned activations = 0;
    bool failScan = false;
    TestDevice(const wchar_t* key, const wchar_t* name, const wchar_t* fallback = nullptr)
        : id(key), friendly(name), desc(fallback) {}
    IFACEMETHODIMP Activate(REFIID iid, DWORD, PROPVARIANT*, void** out) override {
        ++activations;
        return QueryInterface(iid, out);
    }
    IFACEMETHODIMP OpenPropertyStore(DWORD, IPropertyStore** out) override {
        return QueryInterface(IID_PPV_ARGS(out));
    }
    IFACEMETHODIMP GetId(LPWSTR* out) override { return copyText(id, out); }
    IFACEMETHODIMP GetState(DWORD*) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetCount(DWORD*) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetAt(DWORD, PROPERTYKEY*) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetValue(REFPROPERTYKEY key, PROPVARIANT* out) override {
        auto text = key == PKEY_Device_FriendlyName ? friendly : key == PKEY_Device_DeviceDesc ? desc : nullptr;
        if (!text) return E_FAIL;
        out->vt = VT_LPWSTR;
        return copyText(text, &out->pwszVal);
    }
    IFACEMETHODIMP SetValue(REFPROPERTYKEY, REFPROPVARIANT) override { return E_NOTIMPL; }
    IFACEMETHODIMP Commit() override { return E_NOTIMPL; }
    IFACEMETHODIMP GetAudioSessionControl(LPCGUID, DWORD, IAudioSessionControl**) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetSimpleAudioVolume(LPCGUID, DWORD, ISimpleAudioVolume**) override { return E_NOTIMPL; }
    IFACEMETHODIMP GetSessionEnumerator(IAudioSessionEnumerator** out) override {
        return failScan ? E_FAIL : sessions.CopyTo(out);
    }
    IFACEMETHODIMP RegisterSessionNotification(IAudioSessionNotification* sink) override {
        inbox = sink; return S_OK;
    }
    IFACEMETHODIMP UnregisterSessionNotification(IAudioSessionNotification* sink) override {
        if (inbox.Get() == sink) inbox.Reset();
        return S_OK;
    }
    IFACEMETHODIMP RegisterDuckNotification(LPCWSTR, IAudioVolumeDuckNotification*) override { return E_NOTIMPL; }
    IFACEMETHODIMP UnregisterDuckNotification(IAudioVolumeDuckNotification*) override { return E_NOTIMPL; }
};
struct TestDevices final : RuntimeClass<RuntimeClassFlags<ClassicCom>, IMMDeviceEnumerator, IMMDeviceCollection> {
    vector<ComPtr<TestDevice>> rows;
    ComPtr<IMMNotificationClient> callback;
    unsigned defaults = 0;
    IFACEMETHODIMP EnumAudioEndpoints(EDataFlow flow, DWORD state, IMMDeviceCollection** out) override {
        if (flow != eCapture || state != DEVICE_STATE_ACTIVE) return E_INVALIDARG;
        return QueryInterface(IID_PPV_ARGS(out));
    }
    IFACEMETHODIMP GetDefaultAudioEndpoint(EDataFlow, ERole, IMMDevice** out) override {
        ++defaults; return Item(0, out);
    }
    IFACEMETHODIMP GetDevice(LPCWSTR, IMMDevice**) override { return E_NOTIMPL; }
    IFACEMETHODIMP RegisterEndpointNotificationCallback(IMMNotificationClient* sink) override {
        callback = sink; return S_OK;
    }
    IFACEMETHODIMP UnregisterEndpointNotificationCallback(IMMNotificationClient*) override {
        callback.Reset(); return S_OK;
    }
    IFACEMETHODIMP GetCount(UINT* count) override { *count = static_cast<UINT>(rows.size()); return S_OK; }
    IFACEMETHODIMP Item(UINT i, IMMDevice** out) override {
        return i < rows.size() ? rows[i].CopyTo(out) : E_INVALIDARG;
    }
};
void sessionTests() {
    int checks = 0;
    auto require = [&](bool ok) {
        ++checks;
        if (!ok) throw std::runtime_error("session notification regression " + to_string(checks));
    };
    Com com;
    auto devices = Make<TestDevices>();
    auto other = Make<TestDevice>(L"default", L"Stereo Mix");
    auto extra = Make<TestDevice>(L"extra", L"CABLE OutputExtra");
    auto broken = Make<TestDevice>(L"broken", nullptr);
    auto first = Make<TestDevice>(L"one", L"CABLE Output (VB-Audio Virtual Cable)");
    auto alias = Make<TestDevice>(L"one", L"CABLE Output");
    auto second = Make<TestDevice>(L"two", nullptr, L"cable output(VB)");
    auto unrelated = Make<TestControl>(), client = Make<TestControl>();
    unrelated->state = AudioSessionStateActive;
    other->sessions->rows = extra->sessions->rows = {unrelated};
        devices->rows = {other, extra, broken};
    {
        Monitor monitor;
        monitor.impl->devices = devices;
        auto scan = [&] {
            if (monitor.impl->devices.Get() != devices.Get()) throw std::logic_error("lost test enumerator");
            return monitor.busy();
        };
        bool missing = false;
        try { scan(); } catch (const std::runtime_error& e) {
            missing = string(e.what()) == "没有可用的 CABLE Output 录音端点";
        }
        require(missing && !devices->defaults && !other->activations && !extra->activations && !broken->activations);
        broken->friendly = L"CABLE Output";
        devices->rows = {other, broken};
        devices->callback->OnPropertyValueChanged(broken->id, PKEY_Device_FriendlyName);
        require(signaled(monitor.changed()) && !scan() && broken->inbox && monitor.impl->outputs.size() == 1);
        devices->rows = {other, first, alias, second};
        devices->callback->OnDeviceAdded(first->id);
        require(signaled(monitor.changed()) && !scan() && first->inbox && second->inbox &&
                monitor.impl->outputs.size() == 2 && !alias->activations);
        // A newly notified client briefly appears in the list before GetState works.
        second->inbox->OnSessionCreated(client.Get());
        second->sessions->rows = {client};
        client->result = E_FAIL;
        bool unknown = false;
        try { scan(); } catch (const std::runtime_error&) { unknown = true; }
        require(unknown && client->callback && monitor.watchdog(5000) == 500);
        second->sessions->rows.clear();
        client->result = S_OK;
        client->state = AudioSessionStateActive;
        client->callback->OnStateChanged(client->state);
        require(signaled(monitor.changed()) && scan() && client->registrations == 1);
        devices->callback->OnDefaultDeviceChanged(eCapture, eCommunications, other->id);
        unrelated->state = AudioSessionStateInactive;
        require(signaled(monitor.changed()) && scan() && !devices->defaults && second->activations == 1);
        first->failScan = true;
        require(scan() && monitor.watchdog(5000) == 500);
        first->failScan = false;
        require(scan() && first->activations == 2 && second->activations == 1);
        devices->rows = {other, second};
        devices->callback->OnDeviceStateChanged(first->id, DEVICE_STATE_DISABLED);
        require(signaled(monitor.changed()) && scan() && !first->inbox);
        second->desc = L"CABLE Input";
        devices->callback->OnPropertyValueChanged(second->id, PKEY_Device_DeviceDesc);
        require(signaled(monitor.changed()));
        missing = false;
        try { scan(); } catch (const std::runtime_error&) { missing = true; }
        require(missing && !second->inbox && client->removals == 1);
        devices->rows = {other, first};
        devices->callback->OnDeviceRemoved(second->id);
        require(signaled(monitor.changed()) && !scan() && first->inbox && !other->activations);
    }
    require(!first->inbox && !devices->callback && !devices->defaults);
    auto original = Make<TestControl>(), replacement = Make<TestControl>();
    auto sessions = Make<TestEnumerator>();
    auto cb = Make<Notices>();
    cb->dirty = false;
    cb->OnDefaultDeviceChanged(eRender, eConsole, nullptr);
    require(cb->dirty.exchange(false) && signaled(cb->wake.get()));
    for (auto role : {eConsole, eMultimedia, eCommunications}) {
        cb->OnDefaultDeviceChanged(eCapture, role, nullptr);
        require(cb->dirty.exchange(false) && signaled(cb->wake.get()));
    }
    auto inbox = Make<Incoming>();
    inbox->notices = cb;
    {
        Endpoint ep;
        ep.notices = cb; ep.incoming = inbox;
        sessions->rows.push_back(original);
        bool events = true;
        auto scan = [&] { return ep.scanSessions(sessions.Get(), events); };
        original->state = AudioSessionStateActive;
        require(scan() && original->registrations == 1);
        std::jthread notice([&] {
            Com mta;
            inbox->OnSessionCreated(replacement.Get());
        });
        notice.join();
        require(signaled(cb->wake.get()) && scan() && replacement->registrations == 1);
        // An existing active session can mask a transient GetState failure on
        // the newly created session. Its only reference may be the notification.
        replacement->result = E_FAIL;
        require(scan());
        replacement->result = S_OK;
        require(replacement->callback && scan() && replacement->registrations == 1);
        original->state = AudioSessionStateInactive;
        replacement->state = AudioSessionStateActive;
        replacement->callback->OnStateChanged(replacement->state);
        require(signaled(cb->wake.get()) && scan() && replacement->registrations == 1);
        sessions->rows.push_back(replacement);
        require(scan() && ep.subscriptions.size() == 2 && replacement->registrations == 1);
        original->result = E_FAIL;
        require(scan());
        replacement->state = AudioSessionStateExpired;
        bool unknown = false;
        try { scan(); } catch (const std::exception&) { unknown = true; }
        require(unknown && replacement->removals == 1);
        sessions->rows.pop_back();
        original->result = S_OK;
        original->reject = true;
        require(!scan() && !events);
        original->reject = false;
        require(!scan() && original->callback);
    }
    require(!original->callback && original->registrations == original->removals);
    inbox->OnSessionCreated(replacement.Get());
    require(signaled(cb->wake.get()));
    output("CABLE Output selection and session notifications passed, assertions=" + to_string(checks));
}
} // namespace lx
