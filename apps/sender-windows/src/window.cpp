#include <optional>
#include "localization_windows.h"
#include "window.h"
#include "xcast/windows.h"
#include "presentation.h"
#include "theme.h"
#include "media_page.h"
#include "media_composition.h"
#include "../../../native/xcast-sender/src/windows/compat.h"
#include <commctrl.h>
#include <shellapi.h>
#include <uxtheme.h>
#include <wtsapi32.h>

using namespace xcast;
using namespace xcast::windows;
using namespace xcast::ui;
namespace {
constexpr int devicesId = 100, displayId = 101, startId = 102, stopId = 103, muteId = 104, restoreId = 105,
              exitId = 106, trayMuteId = 107, refreshId = 108, detailsId = 109;
constexpr UINT trayMessage = WM_APP + 1;
constexpr int screenTabId = 120, videoTabId = 121, imageTabId = 122;
LRESULT CALLBACK styledControl(HWND, UINT, WPARAM, LPARAM, UINT_PTR, DWORD_PTR);
void setText(HWND window, const std::wstring &text) {
    int length = GetWindowTextLengthW(window);
    std::wstring current(size_t(length) + 1, L'\0');
    current.resize(GetWindowTextW(window, current.data(), length + 1));
    if (current != text)
        SetWindowTextW(window, text.c_str());
}
void setEnabled(HWND window, bool enabled) {
    if ((IsWindowEnabled(window) != FALSE) != enabled)
        EnableWindow(window, enabled);
}
void setVisible(HWND window, bool visible) {
    // Check the child's own style, including while its parent is in the tray.
    if (((GetWindowLongPtrW(window, GWL_STYLE) & WS_VISIBLE) != 0) != visible)
        ShowWindow(window, visible ? SW_SHOW : SW_HIDE);
}
void setChecked(HWND window, bool checked) {
    auto value = checked ? BST_CHECKED : BST_UNCHECKED;
    if (SendMessageW(window, BM_GETCHECK, 0, 0) != value)
        SendMessageW(window, BM_SETCHECK, value, 0);
}
template <class Draw> void bufferedPaint(HDC target, const RECT &area, Draw draw) {
    HDC memory{};
    auto buffer = BeginBufferedPaint(target, &area, BPBF_COMPATIBLEBITMAP, nullptr, &memory);
    try {
        draw(buffer ? memory : target);
    } catch (...) {
        if (buffer)
            EndBufferedPaint(buffer, FALSE);
        throw;
    }
    if (buffer)
        EndBufferedPaint(buffer, TRUE);
}
struct Application {
    HWND window{}, list{}, display{}, start{}, mute{}, status{}, metrics{}, refresh{}, details{};
    HFONT font{}, titleFont{}, smallFont{};
    HBRUSH backgroundBrush{}, surfaceBrush{};
    HIMAGELIST rowHeight{};
    Theme theme;
    RECT screenCard{}, deviceCard{};
    Discovery browser;
    WindowsSender sender;
    HWND screenTab{}, videoTab{}, imageTab{};
    int mode{screenTabId};
    std::unique_ptr<MediaComponents> media;
    std::unique_ptr<MediaPage> mediaPage;
    std::vector<Device> devices;
    std::vector<Display> screens;
    bool tray{}, closing{}, wasActive{}, expanded{};
    bool statusError{};
    int emptyState{-1};
    UINT dpi{96};
    UINT previewDpi{};
    Micros searched{now()};
    std::string localError, activeDeviceId;
    std::optional<Options> nextCast;
    ~Application() {
        sender.stop();
        if (media) media->session->stop();
        mediaPage.reset();
        media.reset();
        if (tray) {
            NOTIFYICONDATAW data{sizeof(data)};
            data.hWnd = window;
            data.uID = 1;
            Shell_NotifyIconW(NIM_DELETE, &data);
        }
        for (auto f : {font, titleFont, smallFont})
            if (f)
                DeleteObject(f);
        if (backgroundBrush)
            DeleteObject(backgroundBrush);
        if (surfaceBrush)
            DeleteObject(surfaceBrush);
        if (rowHeight)
            ImageList_Destroy(rowHeight);
    }
    bool mirrorActive() const {
        auto state = sender.snapshot().state;
        return state != SessionState::Idle && state != SessionState::Failed;
    }
    bool active() const { return mirrorActive() || (media && media->session->snapshot().active()); }
    void stopAll() { nextCast.reset(); sender.stop(); if (media) media->session->stop(); }
    void changeMode(int next) {
        if (active() || next == mode) return;
        mode = next;
        for (auto h : {list, display, start, mute, status, metrics, refresh, details})
            setVisible(h, next == screenTabId);
        if (next == screenTabId) { if (mediaPage) mediaPage->hide(); }
        else {
            if (!media) media = std::make_unique<MediaComponents>();
            if (!mediaPage) mediaPage = std::make_unique<MediaPage>(window, media->session, media->discovery);
            mediaPage->show(next == imageTabId ? media_sender::Kind::Image : media_sender::Kind::Video, dpi);
        }
        for (auto h : {screenTab, videoTab, imageTab}) InvalidateRect(h, nullptr, FALSE);
        layout(); update();
    }
    int scale(int v) const {
        return MulDiv(v, dpi, 96);
    }
    RECT rect(int x, int y, int width, int height) const {
        return {x, y, x + width, y + height};
    }
    HWND control(const wchar_t *type, const wchar_t *text, DWORD style, int id) {
        auto h = CreateWindowExW(0, type, text, WS_CHILD | WS_VISIBLE | style, 0, 0, 0, 0, window,
                                 reinterpret_cast<HMENU>(INT_PTR(id)), GetModuleHandleW(nullptr), nullptr);
        SendMessageW(h, WM_SETFONT, reinterpret_cast<WPARAM>(font), TRUE);
        SetWindowTheme(h, L"", L"");
        return h;
    }
    void colors() {
        theme.refresh();
        if (backgroundBrush)
            DeleteObject(backgroundBrush);
        if (surfaceBrush)
            DeleteObject(surfaceBrush);
        backgroundBrush = CreateSolidBrush(theme.background);
        surfaceBrush = CreateSolidBrush(theme.surface);
        if (list) {
            ListView_SetBkColor(list, theme.surface);
            ListView_SetTextBkColor(list, theme.surface);
            ListView_SetTextColor(list, theme.text);
        }
        if (mediaPage) mediaPage->themeChanged();
        RedrawWindow(window, nullptr, nullptr, RDW_INVALIDATE | RDW_ALLCHILDREN);
    }
    void updateFont() {
        for (auto f : {font, titleFont, smallFont})
            if (f)
                DeleteObject(f);
        auto make = [&](int size, int weight) {
            return CreateFontW(-scale(size), 0, 0, 0, weight, FALSE, FALSE, FALSE, DEFAULT_CHARSET,
                               OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH,
                               L"Microsoft YaHei");
        };
        font = make(15, FW_NORMAL);
        titleFont = make(28, FW_SEMIBOLD);
        smallFont = make(13, FW_NORMAL);
        for (auto h : {list, display, start, mute, status, metrics, refresh, details, screenTab, videoTab, imageTab})
            if (h)
                SendMessageW(h, WM_SETFONT, reinterpret_cast<WPARAM>(font), TRUE);
        if (list) {
            auto next = ImageList_Create(1, scale(68), ILC_COLOR32, 1, 1);
            ListView_SetImageList(list, next, LVSIL_SMALL);
            if (rowHeight)
                ImageList_Destroy(rowHeight);
            rowHeight = next;
        }
        if (display) {
            SendMessageW(display, CB_SETITEMHEIGHT, WPARAM(-1), scale(36));
            SendMessageW(display, CB_SETITEMHEIGHT, 0, scale(36));
        }
    }
    void layout() {
        RECT client{};
        GetClientRect(window, &client);
        int pad = scale(24), gap = scale(16), width = client.right - 2 * pad;
        int tabX = client.right - pad - scale(258);
        for (auto pair : {std::pair{screenTab, 0}, std::pair{videoTab, 1}, std::pair{imageTab, 2}})
            MoveWindow(pair.first, tabX + scale(pair.second * 88), scale(24), scale(82), scale(36), TRUE);
        if (mode != screenTabId && mediaPage) {
            mediaPage->resize({pad, scale(98), client.right - pad, client.bottom - scale(12)}, dpi);
            InvalidateRect(window, nullptr, FALSE);
            return;
        }
        int bodyBottom = client.bottom - scale(expanded ? 226 : 138), top = scale(98);
        screenCard = rect(pad, top, width, scale(104));
        deviceCard = rect(pad, screenCard.bottom + gap, width,
                          std::max(scale(80), int(bodyBottom - screenCard.bottom - gap)));
        int screenY = screenCard.top + scale(12);
        int screenX = screenCard.left + scale(144);
        int controlWidth = screenCard.right - screenX - scale(20);
        MoveWindow(display, screenX, screenY, controlWidth, scale(220), TRUE);
        MoveWindow(mute, screenX, screenY + scale(46), controlWidth, scale(30), TRUE);
        MoveWindow(refresh, deviceCard.right - scale(124), deviceCard.top + scale(14), scale(108), scale(36),
                   TRUE);
        MoveWindow(list, deviceCard.left + scale(12), deviceCard.top + scale(62),
                   deviceCard.right - deviceCard.left - scale(24),
                   std::max(scale(16), int(deviceCard.bottom - deviceCard.top - scale(74))), TRUE);
        ListView_SetColumnWidth(list, 0,
                                std::max(1, int(deviceCard.right - deviceCard.left - scale(32) -
                                                GetSystemMetrics(SM_CXVSCROLL))));
        MoveWindow(status, pad, client.bottom - scale(124), width, scale(40), TRUE);
        MoveWindow(details, pad, client.bottom - scale(70), scale(132), scale(44), TRUE);
        MoveWindow(start, client.right - pad - scale(180), client.bottom - scale(74), scale(180), scale(48),
                   TRUE);
        MoveWindow(metrics, pad + scale(12), client.bottom - scale(214), width - scale(24), scale(76), TRUE);
        ShowWindow(metrics, expanded ? SW_SHOW : SW_HIDE);
        InvalidateRect(window, nullptr, FALSE);
    }
    void loadDisplays() {
        std::string previous;
        int selected = int(SendMessageW(display, CB_GETCURSEL, 0, 0));
        if (selected >= 0 && size_t(selected) < screens.size())
            previous = screens[selected].name;
        screens = displays();
        SendMessageW(display, CB_RESETCONTENT, 0, 0);
        int restore = 0;
        for (size_t i = 0; i < screens.size(); ++i) {
            auto &s = screens[i];
            auto name = std::wstring(ui::uiText(ui::TextId::Display)) + std::to_wstring(i + 1) +
                (s.primary ? ui::uiText(ui::TextId::Primary) : L"");
            SendMessageW(display, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(name.c_str()));
            if (s.name == previous)
                restore = int(i);
        }
        if (!screens.empty())
            SendMessageW(display, CB_SETCURSEL, restore, 0);
    }
    void init(HWND hwnd) {
        window = hwnd;
        dpi = previewDpi ? previewDpi : windowDpi(hwnd);
        updateFont();
        colors();
        screenTab = control(WC_BUTTONW, uiText(TextId::Screen), BS_OWNERDRAW | WS_TABSTOP, screenTabId);
        videoTab = control(WC_BUTTONW, uiText(TextId::Video), BS_OWNERDRAW | WS_TABSTOP, videoTabId);
        imageTab = control(WC_BUTTONW, uiText(TextId::Photos), BS_OWNERDRAW | WS_TABSTOP, imageTabId);
        display = control(WC_COMBOBOXW, L"",
                          CBS_DROPDOWNLIST | CBS_OWNERDRAWFIXED | CBS_HASSTRINGS | WS_TABSTOP, displayId);
        list = control(WC_LISTVIEWW, uiText(TextId::Receivers),
                       LVS_REPORT | LVS_SINGLESEL | LVS_SHOWSELALWAYS | LVS_NOCOLUMNHEADER | WS_TABSTOP,
                       devicesId);
        ListView_SetExtendedListViewStyle(list, LVS_EX_FULLROWSELECT | LVS_EX_DOUBLEBUFFER);
        LVCOLUMNW column{};
        column.mask = LVCF_TEXT | LVCF_WIDTH;
        column.cx = 400;
        column.pszText = const_cast<wchar_t *>(uiText(TextId::Receivers));
        ListView_InsertColumn(list, 0, &column);
        start = control(WC_BUTTONW, uiText(TextId::StartCasting), BS_OWNERDRAW | WS_TABSTOP, startId);
        refresh = control(WC_BUTTONW, uiText(TextId::Refresh), BS_OWNERDRAW | WS_TABSTOP, refreshId);
        details = control(WC_BUTTONW, uiText(TextId::Details), BS_OWNERDRAW | WS_TABSTOP, detailsId);
        mute = control(WC_BUTTONW, uiText(TextId::ShareSystemAudio), BS_AUTOCHECKBOX | WS_TABSTOP, muteId);
        SetWindowSubclass(display, styledControl, 1, reinterpret_cast<DWORD_PTR>(this));
        SetWindowSubclass(mute, styledControl, 1, reinterpret_cast<DWORD_PTR>(this));
        SendMessageW(mute, BM_SETCHECK, BST_CHECKED, 0);
        status = control(WC_STATICW, L"", SS_LEFT, 0);
        metrics = control(WC_STATICW, L"", SS_LEFT, 0);
        updateFont();
        colors();
        loadDisplays();
        layout();
        update();
        SetTimer(window, 1, 500, nullptr);
        WTSRegisterSessionNotification(window, NOTIFY_FOR_THIS_SESSION);
    }
    void update() {
        for (auto h : {screenTab, videoTab, imageTab}) setEnabled(h, !active());
        if (mode != screenTabId) { if (mediaPage) mediaPage->update(); return; }
        auto snapshot = sender.snapshot();
        bool running = active();
        if (!running && nextCast && !closing) {
            auto target = std::move(*nextCast);
            nextCast.reset();
            activeDeviceId = target.receiver.id;
            sender.start(std::move(target));
            return;
        }
        {
            auto next = browser.devices();
            if (running) {
                auto isActiveReceiver = [&](const Device &device) { return device.id == activeDeviceId; };
                auto current = std::find_if(devices.begin(), devices.end(), isActiveReceiver);
                if (current != devices.end() && std::none_of(next.begin(), next.end(), isActiveReceiver))
                    next.push_back(*current);
            }
            // Keep existing row order while discovery refreshes capabilities/addresses.
            auto rank = [&](const Device &value) {
                return std::find_if(devices.begin(), devices.end(),
                                    [&](const Device &d) { return d.id == value.id; }) -
                       devices.begin();
            };
            std::stable_sort(next.begin(), next.end(),
                             [&](const Device &a, const Device &b) { return rank(a) < rank(b); });
            if (next != devices) {
                int selected = ListView_GetNextItem(list, -1, LVNI_SELECTED);
                std::string id =
                    selected >= 0 && size_t(selected) < devices.size() ? devices[selected].id : "";
                devices = std::move(next);
                SendMessageW(list, WM_SETREDRAW, FALSE, 0);
                ListView_DeleteAllItems(list);
                for (size_t i = 0; i < devices.size(); ++i) {
                    auto name = wide(devices[i].name);
                    LVITEMW item{};
                    item.mask = LVIF_TEXT;
                    item.iItem = int(i);
                    item.pszText = name.data();
                    ListView_InsertItem(list, &item);
                    if (devices[i].id == id)
                        ListView_SetItemState(list, int(i), LVIS_SELECTED | LVIS_FOCUSED,
                                              LVIS_SELECTED | LVIS_FOCUSED);
                }
                SendMessageW(list, WM_SETREDRAW, TRUE, 0);
                InvalidateRect(list, nullptr, FALSE);
            }
        }
        if (wasActive && !running)
            setChecked(mute, true);
        wasActive = running;
        if (!localError.empty()) {
            snapshot.state = SessionState::Failed;
            snapshot.error = localError;
        }
        auto view = present(snapshot, ListView_GetNextItem(list, -1, LVNI_SELECTED) >= 0, !screens.empty(),
                            !devices.empty(), now() - searched < 8000000, !browser.error().empty());
        int candidate = ListView_GetNextItem(list, -1, LVNI_SELECTED);
        bool switching = running && candidate >= 0 && size_t(candidate) < devices.size()
                         && devices[candidate].id != activeDeviceId;
        setText(start, switching && !nextCast ? uiText(TextId::StartCasting) : view.action);
        setText(status, view.status);
        if (statusError != view.error) {
            statusError = view.error;
            InvalidateRect(status, nullptr, FALSE);
        }
        setEnabled(start, view.canAct && !nextCast);
        setEnabled(display, view.canSelect && screens.size() > 1);
        setEnabled(list, snapshot.state != SessionState::Stopping && !nextCast);
        setEnabled(refresh, snapshot.state != SessionState::Stopping && !nextCast);
        setEnabled(mute, view.canMute);
        setVisible(list, !devices.empty());
        if (snapshot.state == SessionState::Streaming)
            setChecked(mute, !snapshot.muted);
        int nextEmptyState = devices.empty() ? (now() - searched < 8000000 ? 1 : 2) : 0;
        if (emptyState != nextEmptyState) {
            emptyState = nextEmptyState;
            InvalidateRect(window, &deviceCard, FALSE);
        }
        std::wstring technical;
        if (!snapshot.error.empty())
            technical = diagnosticText(snapshot.error);
        else if (running)
            technical = wide(std::to_string(snapshot.width) + " × " + std::to_string(snapshot.height) +
                             "   /   " + std::to_string(snapshot.fps) + " fps   /   " +
                             std::to_string(snapshot.bitrate / 1000) + " kbps\r\n") + view.status;
        else
            technical = uiText(TextId::AspectRatioIsPreservedQualityAdjustsToTheConnection);
        if (!browser.error().empty() && !running)
            technical = diagnosticText(browser.error());
        auto diagnostic = sender.diagnostics();
        if (!diagnostic.captureBackend.empty()) {
            technical +=
                L"\r\n" + std::wstring(diagnostic.captureBackend == "gdi" ? uiText(TextId::GdiCompatibilityCapture) : uiText(TextId::WgcModernCapture));
            if (!diagnostic.encoder.empty())
                technical += L"   /   " + wide(diagnostic.encoder);
        }
        setText(metrics, technical);
    }
    void command(int id) {
        if (id == screenTabId || id == videoTabId || id == imageTabId) { changeMode(id); return; }
        switch (id) {
        case startId:
            if (active()) {
                int target = ListView_GetNextItem(list, -1, LVNI_SELECTED);
                int screen = int(SendMessageW(display, CB_GETCURSEL, 0, 0));
                if (target >= 0 && size_t(target) < devices.size() && devices[target].id != activeDeviceId &&
                    screen >= 0 && size_t(screen) < screens.size())
                    nextCast = Options{devices[target], screens[screen], SendMessageW(mute, BM_GETCHECK, 0, 0) == BST_CHECKED};
                sender.stop();
                update();
                break;
            } else {
                int device = ListView_GetNextItem(list, -1, LVNI_SELECTED),
                    screen = int(SendMessageW(display, CB_GETCURSEL, 0, 0));
                if (device >= 0 && size_t(device) < devices.size() && screen >= 0 &&
                    size_t(screen) < screens.size()) {
                    localError.clear();
                    activeDeviceId = devices[device].id;
                    sender.start({devices[device], screens[screen],
                                  SendMessageW(mute, BM_GETCHECK, 0, 0) == BST_CHECKED});
                    update();
                }
            }
            break;
        case stopId:
            stopAll();
            update();
            break;
        case muteId:
            if (active())
                sender.mute(SendMessageW(mute, BM_GETCHECK, 0, 0) != BST_CHECKED);
            break;
        case refreshId:
            browser.refresh();
            searched = now();
            localError.clear();
            update();
            break;
        case detailsId: {
            expanded = !expanded;
            SetWindowTextW(details, expanded ? uiText(TextId::HideDetails) : uiText(TextId::Details));
            RECT r{}, work{};
            GetWindowRect(window, &r);
            SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
            if (expanded && r.right - r.left < scale(760) && r.bottom - r.top < scale(700)) {
                int height = std::min(scale(700), int(work.bottom - work.top));
                SetWindowPos(window, nullptr, r.left,
                             std::max(int(work.top), std::min(int(r.top), int(work.bottom) - height)),
                             r.right - r.left, height, SWP_NOZORDER | SWP_NOACTIVATE);
            }
            layout();
            break;
        }
        case displayId:
            InvalidateRect(window, &screenCard, FALSE);
            break;
        case trayMuteId:
            if (sender.snapshot().state == SessionState::Streaming)
                sender.mute(!sender.snapshot().muted);
            break;
        case restoreId:
            ShowWindow(window, SW_RESTORE);
            SetForegroundWindow(window);
            break;
        case exitId:
            closing = true;
            stopAll();
            DestroyWindow(window);
            break;
        }
    }
    void button(const DRAWITEMSTRUCT &item) {
        FillRect(item.hDC, &item.rcItem, item.CtlID == refreshId ? surfaceBrush : backgroundBrush);
        if (item.CtlID == displayId) {
            auto r = item.rcItem;
            bool selected = (item.itemState & ODS_SELECTED) != 0;
            auto brush = CreateSolidBrush(selected ? theme.accent : theme.surface);
            FillRect(item.hDC, &r, brush);
            DeleteObject(brush);
            r.left += scale(10);
            r.right -= scale(10);
            if (item.itemID != UINT(-1)) {
                auto count = SendMessageW(display, CB_GETLBTEXTLEN, item.itemID, 0);
                if (count >= 0 && count < 1024) {
                    std::wstring text(size_t(count) + 1, L'\0');
                    SendMessageW(display, CB_GETLBTEXT, item.itemID, reinterpret_cast<LPARAM>(text.data()));
                    text.resize(size_t(count));
                    label(item.hDC, text, r, font, selected ? theme.onAccent : theme.text);
                }
            }
            return;
        }
        bool primary = item.CtlID == startId, disabled = (item.itemState & ODS_DISABLED) != 0;
        COLORREF fill = primary ? theme.accent : theme.surface, ink = primary ? theme.onAccent : theme.text;
        if (disabled) {
            fill = theme.surface;
            ink = theme.secondary;
        }
        if (item.itemState & ODS_SELECTED)
            fill = theme.border;
        rounded(item.hDC, item.rcItem, scale(12), fill, primary && !disabled ? theme.accent : theme.border);
        wchar_t text[128]{};
        GetWindowTextW(item.hwndItem, text, 128);
        label(item.hDC, text, item.rcItem, font, ink, DT_CENTER | DT_SINGLELINE | DT_VCENTER);
        if (item.itemState & ODS_FOCUS) {
            auto r = item.rcItem;
            InflateRect(&r, -scale(4), -scale(4));
            DrawFocusRect(item.hDC, &r);
        }
    }
    void paintControl(HWND child, HDC dc) {
        RECT r{};
        GetClientRect(child, &r);
        FillRect(dc, &r, surfaceBrush);
        bool enabled = IsWindowEnabled(child) != FALSE;
        COLORREF ink = enabled ? theme.text : theme.secondary;
        if (child == display) {
            rounded(dc, r, scale(22), theme.background, GetFocus() == child ? theme.accent : theme.border);
            auto textRect = r;
            textRect.left += scale(10);
            textRect.right -= scale(28);
            int index = int(SendMessageW(child, CB_GETCURSEL, 0, 0));
            std::wstring text = uiText(TextId::ChooseDisplay);
            if (index >= 0 && size_t(index) < screens.size())
                text = uiText(TextId::Display) + std::to_wstring(index + 1) + (screens[index].primary ? uiText(TextId::Primary) : L"");
            label(dc, text, textRect, font, ink);
            label(dc, L"⌄", rect(r.right - scale(26), 0, scale(22), r.bottom), font, ink,
                  DT_CENTER | DT_SINGLELINE | DT_VCENTER);
        } else {
            bool checked = SendMessageW(child, BM_GETCHECK, 0, 0) == BST_CHECKED;
            int height = scale(20), width = scale(36), y = (r.bottom - height) / 2;
            rounded(dc, rect(0, y, width, height), height / 2, checked ? theme.accent : theme.border,
                    checked ? theme.accent : theme.border);
            Gdiplus::Graphics graphics(dc);
            graphics.SetSmoothingMode(Gdiplus::SmoothingModeAntiAlias);
            Gdiplus::SolidBrush brush(color(checked ? theme.onAccent : theme.secondary));
            graphics.FillEllipse(&brush, checked ? width - height + scale(3) : scale(3), y + scale(3),
                                 height - scale(6), height - scale(6));
            auto textRect = r;
            textRect.left += scale(46);
            label(dc, uiText(TextId::ShareSystemAudio), textRect, font, ink);
            if (GetFocus() == child) {
                InflateRect(&textRect, -scale(1), -scale(3));
                DrawFocusRect(dc, &textRect);
            }
        }
    }
    LRESULT listDraw(NMLVCUSTOMDRAW *draw) {
        if (draw->nmcd.dwDrawStage == CDDS_PREPAINT)
            return CDRF_NOTIFYITEMDRAW;
        if (draw->nmcd.dwDrawStage == CDDS_ITEMPREPAINT) {
            size_t i = draw->nmcd.dwItemSpec;
            if (i >= devices.size())
                return CDRF_DODEFAULT;
            RECT r{};
            ListView_GetItemRect(list, int(i), &r, LVIR_BOUNDS);
            InflateRect(&r, -scale(4), -scale(4));
            bool selected = (ListView_GetItemState(list, int(i), LVIS_SELECTED) & LVIS_SELECTED) != 0;
            rounded(draw->nmcd.hdc, r, scale(10), theme.surface, selected ? theme.accent : theme.border);
            auto text = r;
            text.left += scale(16);
            text.right -= scale(32);
            text.bottom = text.top + scale(32);
            label(draw->nmcd.hdc, wide(devices[i].name), text, font, theme.text);
            text.top += scale(30);
            text.bottom = r.bottom - scale(4);
            const bool connected = active() && devices[i].id == activeDeviceId;
            label(draw->nmcd.hdc, connected ? uiText(TextId::StopCasting) : selected ? uiText(TextId::Selected) : uiText(TextId::Available),
                  text, smallFont, connected ? theme.success : theme.secondary);
            if (selected)
                label(draw->nmcd.hdc, L"✓", rect(r.right - scale(32), r.top, scale(24), r.bottom - r.top),
                      font, theme.accent);
            if (GetFocus() == list && (draw->nmcd.uItemState & CDIS_FOCUS)) {
                InflateRect(&r, -scale(3), -scale(3));
                DrawFocusRect(draw->nmcd.hdc, &r);
            }
            return CDRF_SKIPDEFAULT;
        }
        return CDRF_DODEFAULT;
    }
    void paint(HDC dc) {
        RECT r{};
        GetClientRect(window, &r);
        FillRect(dc, &r, backgroundBrush);
        int pad = scale(24);
        label(dc, L"Castora", rect(pad, pad, scale(140), scale(34)), titleFont, theme.text);
        if (mode != screenTabId) return;
        rounded(dc, screenCard, scale(16), theme.surface, theme.surface);
        rounded(dc, deviceCard, scale(16), theme.surface, theme.surface);
        label(dc, uiText(TextId::YourScreen),
              rect(screenCard.left + scale(20), screenCard.top + scale(16), scale(160), scale(30)), font,
              theme.text);
        label(dc, uiText(TextId::Receivers),
              rect(deviceCard.left + scale(20), deviceCard.top + scale(16),
                   deviceCard.right - deviceCard.left - scale(160), scale(30)),
              font, theme.text);
        if (devices.empty()) {
            bool searching = emptyState == 1;
            auto area = deviceCard;
            area.left += scale(24);
            area.right -= scale(24);
            area.top += scale(66);
            area.bottom -= scale(12);
            label(dc, searching ? uiText(TextId::SearchingForReceivers) : uiText(TextId::OpenXcastOnYourTvNandConnectBothDevices), area,
                  font, theme.secondary, DT_CENTER | DT_WORDBREAK);
        }
        if (expanded)
            rounded(dc, rect(pad, r.bottom - scale(222), r.right - 2 * pad, scale(92)), scale(12),
                    theme.surface, theme.surface);
    }
    // Tray implementation is shared with the previous window behavior.
    void minimize();
    void trayMenu();
};
LRESULT CALLBACK styledControl(HWND window, UINT message, WPARAM w, LPARAM l, UINT_PTR id,
                               DWORD_PTR context) {
    auto *app = reinterpret_cast<Application *>(context);
    if (message == WM_PAINT) {
        PAINTSTRUCT ps{};
        auto dc = BeginPaint(window, &ps);
        bufferedPaint(dc, ps.rcPaint, [&](HDC memory) { app->paintControl(window, memory); });
        EndPaint(window, &ps);
        return 0;
    }
    if (message == WM_PRINTCLIENT) {
        app->paintControl(window, reinterpret_cast<HDC>(w));
        return 0;
    }
    if (message == WM_ERASEBKGND)
        return 1;
    if (message == WM_NCDESTROY)
        RemoveWindowSubclass(window, styledControl, id);
    auto result = DefSubclassProc(window, message, w, l);
    if (message == BM_SETCHECK || message == WM_SETFOCUS || message == WM_KILLFOCUS || message == WM_ENABLE ||
        message == WM_LBUTTONUP || message == CB_SETCURSEL)
        InvalidateRect(window, nullptr, FALSE);
    return result;
}
LRESULT CALLBACK windowProc(HWND window, UINT message, WPARAM w, LPARAM l) {
    auto *app = reinterpret_cast<Application *>(GetWindowLongPtrW(window, GWLP_USERDATA));
    try {
        if (message == WM_NCCREATE) {
            app = static_cast<Application *>(reinterpret_cast<CREATESTRUCTW *>(l)->lpCreateParams);
            SetWindowLongPtrW(window, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(app));
        }
        if (!app)
            return DefWindowProcW(window, message, w, l);
        switch (message) {
        case WM_CREATE:
            app->init(window);
            return 0;
        case WM_ERASEBKGND:
            return 1;
        case WM_PAINT: {
            PAINTSTRUCT ps;
            auto dc = BeginPaint(window, &ps);
            bufferedPaint(dc, ps.rcPaint, [&](HDC memory) { app->paint(memory); });
            EndPaint(window, &ps);
            return 0;
        }
        case WM_DRAWITEM:
            app->button(*reinterpret_cast<DRAWITEMSTRUCT *>(l));
            return TRUE;
        case WM_MEASUREITEM:
            reinterpret_cast<MEASUREITEMSTRUCT *>(l)->itemHeight = app->scale(36);
            return TRUE;
        case WM_CTLCOLORSTATIC:
        case WM_CTLCOLORBTN:
        case WM_CTLCOLORLISTBOX: {
            auto dc = reinterpret_cast<HDC>(w);
            auto child = reinterpret_cast<HWND>(l);
            bool surface = child != app->status;
            SetTextColor(dc, child == app->status && app->statusError ? app->theme.error : app->theme.text);
            SetBkColor(dc, surface ? app->theme.surface : app->theme.background);
            SetBkMode(dc, TRANSPARENT);
            return reinterpret_cast<LRESULT>(surface ? app->surfaceBrush : app->backgroundBrush);
        }
        case WM_NOTIFY: {
            auto h = reinterpret_cast<NMHDR *>(l);
            if (h->idFrom == devicesId && h->code == NM_CUSTOMDRAW)
                return app->listDraw(reinterpret_cast<NMLVCUSTOMDRAW *>(l));
            if (h->idFrom == devicesId && (h->code == NM_CLICK || h->code == NM_RETURN) && app->active()) {
                int index = h->code == NM_CLICK ? reinterpret_cast<NMITEMACTIVATE *>(l)->iItem :
                    ListView_GetNextItem(app->list, -1, LVNI_SELECTED);
                if (index >= 0 && size_t(index) < app->devices.size()) {
                    bool same = app->devices[index].id == app->activeDeviceId;
                    if (same) {
                        app->stopAll();
                        ListView_SetItemState(app->list, -1, 0, LVIS_SELECTED);
                    }
                    app->update();
                }
                return 0;
            }
            if (h->idFrom == devicesId && h->code == LVN_ITEMCHANGED) {
                // Defer to avoid re-entering discovery reconciliation while rows are rebuilt.
                PostMessageW(window, WM_APP + 2, 0, 0);
            }
            break;
        }
        case WM_APP + 2:
            app->update();
            return 0;
        case WM_SIZE:
            app->layout();
            return 0;
        case WM_GETMINMAXINFO: {
            RECT work{};
            SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
            RECT current{};
            GetWindowRect(window, &current);
            int minimumHeight = app->expanded && current.right - current.left < app->scale(760) ? 700 : 580;
            reinterpret_cast<MINMAXINFO *>(l)->ptMinTrackSize = {
                std::min(app->scale(680), int(work.right - work.left)),
                std::min(app->scale(minimumHeight), int(work.bottom - work.top))};
            return 0;
        }
        case WM_DPICHANGED: {
            app->dpi = app->previewDpi ? app->previewDpi : HIWORD(w);
            auto r = reinterpret_cast<RECT *>(l);
            SetWindowPos(window, nullptr, r->left, r->top, r->right - r->left, r->bottom - r->top,
                         SWP_NOZORDER);
            app->updateFont();
            app->layout();
            return 0;
        }
        case WM_SETTINGCHANGE:
            app->colors();
            app->updateFont();
            app->layout();
            return 0;
        case WM_TIMER:
            app->update();
            return 0;
        case WM_COMMAND:
            app->command(LOWORD(w));
            return 0;
        case trayMessage:
            if (l == WM_LBUTTONUP)
                app->command(restoreId);
            if (l == WM_RBUTTONUP)
                app->trayMenu();
            return 0;
        case WM_CLOSE:
            if (app->active() && !app->closing)
                app->minimize();
            else
                DestroyWindow(window);
            return 0;
        case WM_WTSSESSION_CHANGE:
            if (w == WTS_SESSION_LOCK)
                app->sender.stop();
            return 0;
        case WM_POWERBROADCAST:
            if (w == PBT_APMSUSPEND)
                app->stopAll();
            return TRUE;
        case WM_DISPLAYCHANGE:
            app->sender.stop();
            app->loadDisplays();
            app->layout();
            return 0;
        case WM_QUERYENDSESSION:
            app->stopAll();
            return TRUE;
        case WM_DESTROY:
            WTSUnRegisterSessionNotification(window);
            PostQuitMessage(0);
            return 0;
        }
    } catch (const std::exception &e) {
        log(e.what());
        if (app) {
            app->localError = e.what();
            if (app->status)
                SetWindowTextW(app->status, uiText(TextId::ActionIncompleteOpenConnectionDetailsForMoreInformation));
        }
    }
    return DefWindowProcW(window, message, w, l);
}
} // namespace

// GUI lifetime and tray routines follow below.

namespace {
void Application::minimize() {
    if (!tray) {
        NOTIFYICONDATAW data{sizeof(data)};
        data.hWnd = window;
        data.uID = 1;
        data.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
        data.uCallbackMessage = trayMessage;
        data.hIcon = LoadIconW(GetModuleHandleW(nullptr), MAKEINTRESOURCEW(101));
        wcscpy_s(data.szTip, uiText(TextId::XcastCasting));
        tray = Shell_NotifyIconW(NIM_ADD, &data) != FALSE;
    }
    if (tray)
        ShowWindow(window, SW_HIDE);
    else
        ShowWindow(window, SW_MINIMIZE);
}
void Application::trayMenu() {
    HMENU menu = CreatePopupMenu();
    AppendMenuW(menu, MF_STRING, restoreId, uiText(TextId::ShowXcast));
    auto state = sender.snapshot();
    AppendMenuW(menu, MF_STRING | (state.state == SessionState::Streaming ? 0 : MF_GRAYED), trayMuteId,
                state.muted ? uiText(TextId::EnableSystemAudio) : uiText(TextId::MuteCasting));
    AppendMenuW(menu, MF_STRING, stopId, uiText(TextId::StopCasting));
    AppendMenuW(menu, MF_STRING, exitId, uiText(TextId::Exit));
    POINT p;
    GetCursorPos(&p);
    SetForegroundWindow(window);
    auto commandId = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON, p.x, p.y, 0, window, nullptr);
    DestroyMenu(menu);
    command(commandId);
}

} // namespace
int runWindow(HINSTANCE instance, int show, UINT previewDpi) {
    initializeDisplayLanguage(previewDpi != 0);
    struct GdiLifetime {
        ULONG_PTR token{};
        GdiLifetime() {
            Gdiplus::GdiplusStartupInput input;
            if (Gdiplus::GdiplusStartup(&token, &input, nullptr) != Gdiplus::Ok)
                throw std::runtime_error("Cannot initialize desktop graphics");
            BufferedPaintInit();
        }
        ~GdiLifetime() {
            BufferedPaintUnInit();
            Gdiplus::GdiplusShutdown(token);
        }
    } graphics;
    HANDLE mutex = CreateMutexW(nullptr, FALSE, L"Local\\XCastSender.Desktop");
    struct MutexOwner {
        HANDLE value;
        ~MutexOwner() {
            if (value)
                CloseHandle(value);
        }
    } owner{mutex};
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        if (auto existing = FindWindowW(L"XCastSenderWindow", nullptr)) {
            ShowWindow(existing, SW_RESTORE);
            SetForegroundWindow(existing);
        }
        return 0;
    }
    INITCOMMONCONTROLSEX controls{sizeof(controls), ICC_LISTVIEW_CLASSES | ICC_STANDARD_CLASSES | ICC_BAR_CLASSES};
    InitCommonControlsEx(&controls);
    WNDCLASSEXW cls{sizeof(cls)};
    cls.hInstance = instance;
    cls.lpfnWndProc = windowProc;
    cls.lpszClassName = L"XCastSenderWindow";
    cls.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    cls.hIcon = LoadIconW(instance, MAKEINTRESOURCEW(101));
    RegisterClassExW(&cls);
    Application app;
    app.previewDpi = previewDpi;
    RECT work{};
    SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
    auto dpi = previewDpi ? previewDpi : windowDpi();
    int width = std::min(MulDiv(1040, dpi, 96), int(work.right - work.left));
    int height = std::min(MulDiv(700, dpi, 96), int(work.bottom - work.top));
    HWND window = CreateWindowExW(
        0, cls.lpszClassName, uiText(TextId::XcastDesktopCasting), WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN,
        work.left + (work.right - work.left - width) / 2, work.top + (work.bottom - work.top - height) / 2,
        width, height, nullptr, nullptr, instance, &app);
    if (!window)
        throw std::runtime_error("Cannot create application window");
    ShowWindow(window, show);
    MSG message{};
    while (GetMessageW(&message, nullptr, 0, 0) > 0) {
        if (!IsDialogMessageW(window, &message)) {
            TranslateMessage(&message);
            DispatchMessageW(&message);
        }
    }
    return int(message.wParam);
}
