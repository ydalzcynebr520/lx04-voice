// Linked only into the isolated CLI. File-backed state and an auto-reset event
// exercise the production message loop without opening real audio endpoints.
#include "bridge.hpp"

namespace lx {
struct Monitor::Impl {
    wstring name = L"Local\\LX04MicTestChange." + to_wstring(GetCurrentProcessId());
    Handle wake{CreateEventW(nullptr, FALSE, FALSE, name.c_str())};
    wstring root = env(L"LOCALAPPDATA");
    Impl() { if (!wake || root.empty()) throw std::runtime_error("invalid test monitor"); }
};
Monitor::Monitor(bool) : impl(std::make_unique<Impl>()) {}
Monitor::~Monitor() = default;
bool Monitor::busy() {
    if (GetFileAttributesW((impl->root + L"\\monitor-fault").c_str()) != INVALID_FILE_ATTRIBUTES)
        throw std::runtime_error("monitor fixture unavailable");
    return GetFileAttributesW((impl->root + L"\\capture-busy").c_str()) != INVALID_FILE_ATTRIBUTES;
}
HANDLE Monitor::changed() const { return impl->wake.get(); }
void Monitor::invalidate() {}
DWORD Monitor::watchdog(DWORD requested) const { return std::min<DWORD>(requested, 5000); }
} // namespace lx
