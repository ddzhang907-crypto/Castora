#pragma once
#include <windows.h>

namespace xcast::windows {
// RtlGetVersion is independent of the caller's compatibility manifest.
inline bool windowsAtLeast(DWORD major, DWORD minor, DWORD build = 0) {
    using Version = LONG(WINAPI *)(OSVERSIONINFOW *);
    auto query = reinterpret_cast<Version>(GetProcAddress(GetModuleHandleW(L"ntdll.dll"), "RtlGetVersion"));
    OSVERSIONINFOW info{sizeof(info)};
    return query && query(&info) == 0 &&
           (info.dwMajorVersion > major ||
            (info.dwMajorVersion == major &&
             (info.dwMinorVersion > minor || (info.dwMinorVersion == minor && info.dwBuildNumber >= build))));
}
inline UINT windowDpi(HWND window = nullptr) {
    using GetDpi = UINT(WINAPI *)(HWND);
    auto get = reinterpret_cast<GetDpi>(GetProcAddress(GetModuleHandleW(L"user32.dll"), "GetDpiForWindow"));
    if (get && window)
        return get(window);
    auto dc = GetDC(nullptr);
    auto dpi = dc ? GetDeviceCaps(dc, LOGPIXELSX) : 96;
    if (dc)
        ReleaseDC(nullptr, dc);
    return dpi > 0 ? UINT(dpi) : 96;
}
inline void enableDpiAwareness() {
    using SetContext = BOOL(WINAPI *)(HANDLE);
    auto set = reinterpret_cast<SetContext>(
        GetProcAddress(GetModuleHandleW(L"user32.dll"), "SetProcessDpiAwarenessContext"));
    if (!set || !set(reinterpret_cast<HANDLE>(-4)))
        SetProcessDPIAware();
}
} // namespace xcast::windows
