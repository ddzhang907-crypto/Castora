#pragma once
#ifndef NOMINMAX
#define NOMINMAX
#endif
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include "localization.h"
#include <algorithm>
#include <deque>
#include "xcast/windows.h"

namespace xcast::ui {
inline void initializeDisplayLanguage(bool preview = false) {
    displayLanguage = PRIMARYLANGID(GetUserDefaultUILanguage()) == LANG_CHINESE
        ? UiLanguage::Chinese : UiLanguage::English;
    // A render-fixture override is intentionally unavailable to normal casting sessions.
    if (preview) {
        wchar_t language[16]{};
        if (GetEnvironmentVariableW(L"XCAST_UI_PREVIEW_LANGUAGE", language, 16))
            displayLanguage = languageFor(xcast::windows::utf8(language));
    }
}
inline std::wstring diagnosticText(const std::string &raw) {
    if (raw.empty()) return {};
    static std::deque<std::string> recent;
    if (std::find(recent.begin(), recent.end(), raw) == recent.end()) {
        xcast::windows::log(raw);
        recent.push_back(raw);
        if (recent.size() > 64) recent.pop_front();
    }
    auto value = xcast::windows::wide(raw);
    for (const auto &entry : translations) {
        if (value == entry.chinese || value == entry.english)
            return displayLanguage == UiLanguage::Chinese ? entry.chinese : entry.english;
    }
    const bool chinese = value.find_first_of(L"，。：；") != std::wstring::npos ||
        std::any_of(value.begin(), value.end(), [](wchar_t c) { return c >= 0x4e00 && c <= 0x9fff; });
    return displayLanguage == UiLanguage::English && !chinese ? value : unknownError();
}
} // namespace xcast::ui
