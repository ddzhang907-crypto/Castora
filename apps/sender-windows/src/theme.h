#pragma once
#include <windows.h>
#include <objidl.h>
#include <gdiplus.h>
#include <algorithm>
#include <string>

namespace xcast::ui {
struct Theme {
    COLORREF background{RGB(245, 246, 248)}, surface{RGB(255, 255, 255)}, text{RGB(29, 34, 45)},
        secondary{RGB(82, 100, 120)}, accent{RGB(52, 77, 129)}, onAccent{RGB(255, 255, 255)},
        success{RGB(35, 120, 69)}, error{RGB(180, 35, 45)}, border{RGB(207, 216, 228)};
    bool highContrast{};
    void refresh() {
        *this = Theme{};
        HIGHCONTRASTW hc{sizeof(hc)};
        if (SystemParametersInfoW(SPI_GETHIGHCONTRAST, sizeof(hc), &hc, 0) &&
            (hc.dwFlags & HCF_HIGHCONTRASTON)) {
            highContrast = true;
            background = surface = GetSysColor(COLOR_WINDOW);
            text = secondary = GetSysColor(COLOR_WINDOWTEXT);
            accent = GetSysColor(COLOR_HIGHLIGHT);
            onAccent = GetSysColor(COLOR_HIGHLIGHTTEXT);
            success = error = text;
            border = text;
        }
    }
};
inline Gdiplus::Color color(COLORREF c) {
    return {255, GetRValue(c), GetGValue(c), GetBValue(c)};
}
inline void rounded(HDC dc, RECT r, int radius, COLORREF fill, COLORREF edge) {
    using namespace Gdiplus;
    Graphics graphics(dc);
    graphics.SetSmoothingMode(SmoothingModeAntiAlias);
    float x = float(r.left) + 0.5f, y = float(r.top) + 0.5f;
    float w = float(r.right - r.left) - 1, h = float(r.bottom - r.top) - 1;
    float d = float(std::min({radius * 2, int(w), int(h)}));
    if (d <= 0)
        return;
    GraphicsPath path;
    path.AddArc(x, y, d, d, 180, 90);
    path.AddArc(x + w - d, y, d, d, 270, 90);
    path.AddArc(x + w - d, y + h - d, d, d, 0, 90);
    path.AddArc(x, y + h - d, d, d, 90, 90);
    path.CloseFigure();
    SolidBrush brush(color(fill));
    Pen pen(color(edge));
    graphics.FillPath(&brush, &path);
    graphics.DrawPath(&pen, &path);
}
inline void label(HDC dc, const std::wstring &text, RECT r, HFONT font, COLORREF color,
                  UINT flags = DT_LEFT | DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS) {
    auto old = SelectObject(dc, font);
    SetBkMode(dc, TRANSPARENT);
    SetTextColor(dc, color);
    DrawTextW(dc, text.c_str(), int(text.size()), &r, flags | DT_NOPREFIX);
    SelectObject(dc, old);
}
} // namespace xcast::ui
