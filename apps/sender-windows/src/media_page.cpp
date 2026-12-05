#include "localization_windows.h"
#include "media_page.h"
#include "media_presentation.h"
#include "theme.h"
#include <commctrl.h>
#include <shellapi.h>
#include <shobjidl.h>
#include <wrl/client.h>
#include <uxtheme.h>
#include <algorithm>
#include <array>

namespace xcast::ui {
using namespace media_sender;
namespace {
constexpr int filesId = 210, targetsId = 211, addId = 212, removeId = 213, refreshId = 214,
    actionId = 215, previousId = 216, pauseId = 217, nextId = 218, seekId = 219, volumeId = 220,
    muteId = 221, slideId = 222, intervalId = 223, loopId = 224, infoId = 225;
std::wstring wide(const std::string &text) {
    int n = MultiByteToWideChar(CP_UTF8, 0, text.data(), int(text.size()), nullptr, 0);
    std::wstring out(size_t(n), L'\0'); MultiByteToWideChar(CP_UTF8, 0, text.data(), int(text.size()), out.data(), n); return out;
}
void text(HWND h, const std::wstring &value) {
    std::wstring old(size_t(GetWindowTextLengthW(h)) + 1, L'\0'); old.resize(GetWindowTextW(h, old.data(), int(old.size())));
    if (old != value) SetWindowTextW(h, value.c_str());
}
void enabled(HWND h, bool value) { if ((IsWindowEnabled(h) != FALSE) != value) EnableWindow(h, value); }
void visible(HWND h, bool value) { if (((GetWindowLongPtrW(h, GWL_STYLE) & WS_VISIBLE) != 0) != value) ShowWindow(h, value ? SW_SHOW : SW_HIDE); }
void thumbnail(HDC dc, const Thumbnail &image, RECT area) {
    auto factor = std::min(double(area.right - area.left) / image.width, double(area.bottom - area.top) / image.height);
    int width = int(image.width * factor), height = int(image.height * factor);
    if (width <= 0 || height <= 0) return;
    BITMAPINFO info{}; info.bmiHeader = {sizeof(BITMAPINFOHEADER), image.width, -image.height, 1, 32, BI_RGB};
    SetStretchBltMode(dc, HALFTONE); SetBrushOrgEx(dc, 0, 0, nullptr);
    StretchDIBits(dc, area.left + (area.right - area.left - width) / 2, area.top + (area.bottom - area.top - height) / 2,
                 width, height, 0, 0, image.width, image.height, image.bgra.data(), &info, DIB_RGB_COLORS, SRCCOPY);
}
}
struct MediaPage::Impl {
    HWND hwnd{}, files{}, targets{}, add{}, remove{}, refresh{}, action{}, previous{}, pause{}, next{},
        seek{}, volume{}, mute{}, slide{}, interval{}, loop{}, info{}, status{}, timing{};
    std::shared_ptr<MediaCastSession> session;
    std::shared_ptr<IRendererDiscovery> discovery;
    Kind kind{Kind::Video}; UINT dpi{96}; Theme theme;
    HFONT font{}, smallFont{}, title{}; HBRUSH background{}, surface{}; HIMAGELIST thumbnails{}, targetRows{};
    RECT contentRect{}, deviceRect{}, previewRect{};
    std::vector<MediaItem> items;
    std::vector<Renderer> devices;
    std::array<uint64_t, 2> selections{};
    std::string selectedDevice;
    MediaCastSnapshot snapshot;
    DiscoverySnapshot found;
    bool rebuilding{}, draggingSeek{}, draggingVolume{};
    std::wstring drawKey;
    explicit Impl(std::shared_ptr<MediaCastSession> s, std::shared_ptr<IRendererDiscovery> d) : session(std::move(s)), discovery(std::move(d)) {}
    ~Impl() {
        if (hwnd && IsWindow(hwnd)) DestroyWindow(hwnd);
        for (auto f : {font, smallFont, title}) if (f) DeleteObject(f);
        if (background) DeleteObject(background); if (surface) DeleteObject(surface);
        if (thumbnails) ImageList_Destroy(thumbnails); if (targetRows) ImageList_Destroy(targetRows);
    }
    int px(int n) const { return MulDiv(n, dpi, 96); }
    uint64_t selected() const { return selections[kind == Kind::Image ? 1 : 0]; }
    const MediaItem *selectedItem() const { for (auto &m : items) if (m.id == selected()) return &m; return nullptr; }
    HWND control(const wchar_t *type, const wchar_t *label, DWORD style, int id) {
        auto h = CreateWindowExW(0, type, label, WS_CHILD | WS_VISIBLE | WS_TABSTOP | style, 0, 0, 0, 0,
                                hwnd, reinterpret_cast<HMENU>(INT_PTR(id)), GetModuleHandleW(nullptr), nullptr);
        SetWindowTheme(h, L"", L""); return h;
    }
    void colors() {
        theme.refresh(); if (background) DeleteObject(background); if (surface) DeleteObject(surface);
        background = CreateSolidBrush(theme.background); surface = CreateSolidBrush(theme.surface);
        for (auto h : {files, targets}) { ListView_SetBkColor(h, theme.surface); ListView_SetTextBkColor(h, theme.surface); ListView_SetTextColor(h, theme.text); }
    }
    void fonts() {
        for (auto f : {font, smallFont, title}) if (f) DeleteObject(f);
        auto make = [&](int size, int weight) { return CreateFontW(-px(size), 0, 0, 0, weight, FALSE, FALSE, FALSE, DEFAULT_CHARSET,
            OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Microsoft YaHei"); };
        font = make(15, FW_NORMAL); smallFont = make(13, FW_NORMAL); title = make(22, FW_SEMIBOLD);
        for (auto h : {files, targets, add, remove, refresh, action, previous, pause, next, seek, volume, mute, slide, interval, loop, info, status, timing})
            SendMessageW(h, WM_SETFONT, reinterpret_cast<WPARAM>(font), TRUE);
        auto rows = ImageList_Create(1, px(68), ILC_COLOR32, 1, 1); ListView_SetImageList(targets, rows, LVSIL_SMALL);
        if (targetRows) ImageList_Destroy(targetRows); targetRows = rows;
    }
    void init(HWND window) {
        hwnd = window;
        files = control(WC_LISTVIEWW, uiText(TextId::MediaLibrary), LVS_REPORT | LVS_SINGLESEL | LVS_SHOWSELALWAYS | LVS_NOCOLUMNHEADER, filesId);
        targets = control(WC_LISTVIEWW, uiText(TextId::Receivers), LVS_REPORT | LVS_SINGLESEL | LVS_SHOWSELALWAYS | LVS_NOCOLUMNHEADER, targetsId);
        for (auto h : {files, targets}) {
            ListView_SetExtendedListViewStyle(h, LVS_EX_FULLROWSELECT | LVS_EX_DOUBLEBUFFER);
            LVCOLUMNW column{}; column.mask = LVCF_TEXT | LVCF_WIDTH; column.cx = 300; column.pszText = const_cast<wchar_t *>(uiText(TextId::Name));
            ListView_InsertColumn(h, 0, &column);
        }
        auto button = [&](const wchar_t *label, int id) { return control(WC_BUTTONW, label, BS_OWNERDRAW, id); };
        add = button(uiText(TextId::Add), addId); remove = button(uiText(TextId::Remove), removeId); refresh = button(uiText(TextId::RefreshVariant31), refreshId);
        action = button(uiText(TextId::StartCasting), actionId); previous = button(uiText(TextId::Previous), previousId); pause = button(uiText(TextId::Pause), pauseId);
        next = button(uiText(TextId::Next), nextId); mute = button(uiText(TextId::Mute), muteId); slide = button(uiText(TextId::StartSlideshow), slideId);
        loop = button(uiText(TextId::LoopOff), loopId); info = button(uiText(TextId::ConnectionDetails), infoId);
        seek = control(TRACKBAR_CLASSW, uiText(TextId::PlaybackPosition), TBS_HORZ | TBS_NOTICKS, seekId);
        volume = control(TRACKBAR_CLASSW, uiText(TextId::ReceiverVolume), TBS_HORZ | TBS_NOTICKS, volumeId);
        SendMessageW(seek, TBM_SETRANGE, FALSE, MAKELPARAM(0, 10000)); SendMessageW(volume, TBM_SETRANGE, FALSE, MAKELPARAM(0, 100));
        interval = control(WC_COMBOBOXW, uiText(TextId::SlideInterval), CBS_DROPDOWNLIST, intervalId);
        SetWindowSubclass(interval, intervalProcedure, 1, reinterpret_cast<DWORD_PTR>(this));
        for (auto value : {uiText(TextId::Text3S), uiText(TextId::Text5S), uiText(TextId::Text10S)}) SendMessageW(interval, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(value));
        SendMessageW(interval, CB_SETCURSEL, 1, 0);
        status = control(WC_STATICW, L"", SS_LEFT, 0); timing = control(WC_STATICW, L"", SS_LEFT, 0);
        SetWindowLongPtrW(status, GWL_STYLE, GetWindowLongPtrW(status, GWL_STYLE) & ~WS_TABSTOP);
        SetWindowLongPtrW(timing, GWL_STYLE, GetWindowLongPtrW(timing, GWL_STYLE) & ~WS_TABSTOP);
        fonts(); colors(); DragAcceptFiles(hwnd, TRUE);
    }
    void layout() {
        RECT r{}; GetClientRect(hwnd, &r);
        int gap = px(16), pad = px(20), bottom = r.bottom - px(180), width = r.right;
        bool narrow = width < px(792);
        if (narrow) {
            deviceRect = {0, 0, width, px(86)};
            contentRect = {0, px(102), width, std::max(px(202), bottom)};
            MoveWindow(refresh, width - px(92), px(12), px(76), px(36), TRUE);
            MoveWindow(targets, px(126), px(8), std::max(px(80), width - px(230)), px(70), TRUE);
        } else {
            contentRect = {0, 0, width - px(288) - gap, bottom};
            deviceRect = {contentRect.right + gap, 0, width, bottom};
            MoveWindow(refresh, width - px(92), px(12), px(76), px(36), TRUE);
            MoveWindow(targets, deviceRect.left + px(8), px(58), deviceRect.right - deviceRect.left - px(16), std::max(px(30), bottom - px(70)), TRUE);
        }
        int cw = contentRect.right - contentRect.left;
        MoveWindow(add, contentRect.right - px(110), contentRect.top + px(12), px(94), px(36), TRUE);
        MoveWindow(remove, contentRect.right - px(184), contentRect.top + px(12), px(64), px(36), TRUE);
        int available = contentRect.bottom - contentRect.top - px(66);
        bool preview = available >= px(200);
        int previewHeight = preview ? std::min(px(200), available / 2) : 0;
        previewRect = {pad, contentRect.top + px(60), cw - pad, contentRect.top + px(60) + previewHeight};
        int listY = previewRect.bottom + (preview ? px(12) : 0);
        MoveWindow(files, px(12), listY, cw - px(24), std::max(px(20), int(contentRect.bottom) - listY - px(12)), TRUE);
        ListView_SetColumnWidth(files, 0, cw - px(40));
        ListView_SetColumnWidth(targets, 0, (narrow ? width - px(230) : deviceRect.right - deviceRect.left - px(16)) - px(20));
        int y = r.bottom - px(160);
        MoveWindow(status, 0, y, width, px(28), TRUE);
        MoveWindow(timing, 0, y + px(32), px(125), px(26), TRUE);
        MoveWindow(seek, px(124), y + px(30), std::max(px(100), width - px(124)), px(28), TRUE);
        int cy = r.bottom - px(90), bh = px(38);
        MoveWindow(previous, 0, cy, px(76), bh, TRUE); MoveWindow(pause, px(84), cy, px(76), bh, TRUE);
        MoveWindow(next, px(168), cy, px(76), bh, TRUE);
        MoveWindow(mute, px(260), cy, px(64), bh, TRUE);
        MoveWindow(volume, px(330), cy + px(4), std::max(px(60), width - px(500)), px(28), TRUE);
        MoveWindow(slide, px(84), cy, px(120), bh, TRUE);
        if (kind == Kind::Image) MoveWindow(next, px(212), cy, px(76), bh, TRUE);
        MoveWindow(interval, px(302), cy + px(3), px(76), px(120), TRUE);
        MoveWindow(loop, width < px(700) ? px(124) : px(392), width < px(700) ? r.bottom - px(40) : cy, px(96), width < px(700) ? px(32) : bh, TRUE);
        MoveWindow(action, width - px(148), cy, px(148), bh, TRUE);
        MoveWindow(info, 0, r.bottom - px(40), px(104), px(32), TRUE);
        InvalidateRect(hwnd, nullptr, FALSE);
    }
    void rebuildFiles() {
        rebuilding = true;
        SendMessageW(files, WM_SETREDRAW, FALSE, 0); ListView_DeleteAllItems(files);
        auto style = GetWindowLongPtrW(files, GWL_STYLE);
        SetWindowLongPtrW(files, GWL_STYLE, (style & ~LVS_TYPEMASK) | (kind == Kind::Image ? LVS_ICON : LVS_REPORT));
        auto images = ImageList_Create(px(kind == Kind::Image ? 112 : 64), px(kind == Kind::Image ? 78 : 44), ILC_COLOR32, int(items.size()) + 1, 1);
        auto dc = GetDC(hwnd); auto memory = CreateCompatibleDC(dc);
        int width = px(kind == Kind::Image ? 112 : 64), height = px(kind == Kind::Image ? 78 : 44);
        for (size_t i = 0; i < items.size(); ++i) {
            auto bitmap = CreateCompatibleBitmap(dc, width, height); auto old = SelectObject(memory, bitmap);
            RECT area{0, 0, width, height}; FillRect(memory, &area, surface);
            if (items[i].thumbnail) thumbnail(memory, *items[i].thumbnail, area);
            else label(memory, L"▶", area, font, theme.accent, DT_CENTER | DT_SINGLELINE | DT_VCENTER);
            SelectObject(memory, old); ImageList_Add(images, bitmap, nullptr); DeleteObject(bitmap);
        }
        DeleteDC(memory); ReleaseDC(hwnd, dc);
        ListView_SetImageList(files, nullptr, LVSIL_NORMAL); ListView_SetImageList(files, nullptr, LVSIL_SMALL);
        if (thumbnails) ImageList_Destroy(thumbnails); thumbnails = images;
        ListView_SetImageList(files, images, kind == Kind::Image ? LVSIL_NORMAL : LVSIL_SMALL);
        if (kind == Kind::Image) ListView_SetIconSpacing(files, px(144), px(116));
        if (!selectedItem() && !items.empty()) selections[kind == Kind::Image ? 1 : 0] = items.front().id;
        for (size_t i = 0; i < items.size(); ++i) {
            auto name = wide(items[i].title);
            if (kind == Kind::Video && items[i].durationMs > 0) name += L"   ·   " + mediaTime(items[i].durationMs);
            LVITEMW row{}; row.mask = LVIF_TEXT | LVIF_IMAGE; row.iItem = int(i); row.iImage = int(i); row.pszText = name.data(); ListView_InsertItem(files, &row);
            if (items[i].id == selected()) ListView_SetItemState(files, int(i), LVIS_SELECTED | LVIS_FOCUSED, LVIS_SELECTED | LVIS_FOCUSED);
        }
        SendMessageW(files, WM_SETREDRAW, TRUE, 0); InvalidateRect(files, nullptr, FALSE); rebuilding = false;
    }
    void update() {
        auto previousMedia = snapshot.currentId;
        snapshot = session->snapshot(); found = discovery->snapshot();
        auto &list = kind == Kind::Video ? snapshot.videos : snapshot.images;
        bool listChanged = list.size() != items.size();
        if (!listChanged) for (size_t i = 0; i < list.size(); ++i) if (list[i].id != items[i].id) listChanged = true;
        if (listChanged) { items = list; rebuildFiles(); }
        if (snapshot.active() && snapshot.kind == kind && snapshot.currentId != previousMedia) {
            for (size_t i = 0; i < items.size(); ++i) if (items[i].id == snapshot.currentId) {
                selections[kind == Kind::Image ? 1 : 0] = snapshot.currentId;
                ListView_SetItemState(files, int(i), LVIS_SELECTED | LVIS_FOCUSED, LVIS_SELECTED | LVIS_FOCUSED);
                ListView_EnsureVisible(files, int(i), FALSE);
                break;
            }
        }
        if (!snapshot.active()) {
            bool changed = devices.size() != found.devices.size();
            if (!changed) for (size_t i = 0; i < devices.size(); ++i)
                if (devices[i].id != found.devices[i].id || devices[i].name != found.devices[i].name || devices[i].address != found.devices[i].address) changed = true;
            devices = found.devices;
            if (changed) {
                rebuilding = true; SendMessageW(targets, WM_SETREDRAW, FALSE, 0); ListView_DeleteAllItems(targets);
                if (selectedDevice.empty() && devices.size() == 1) selectedDevice = devices.front().id;
                for (size_t i = 0; i < devices.size(); ++i) {
                    auto name = wide(devices[i].name); LVITEMW row{}; row.mask = LVIF_TEXT; row.iItem = int(i); row.pszText = name.data(); ListView_InsertItem(targets, &row);
                    if (devices[i].id == selectedDevice) ListView_SetItemState(targets, int(i), LVIS_SELECTED | LVIS_FOCUSED, LVIS_SELECTED | LVIS_FOCUSED);
                }
                SendMessageW(targets, WM_SETREDRAW, TRUE, 0); InvalidateRect(targets, nullptr, FALSE); rebuilding = false;
            }
        }
        bool hasDevice = std::any_of(devices.begin(), devices.end(), [&](auto &d) { return d.id == selectedDevice; });
        bool active = snapshot.active(), image = kind == Kind::Image;
        auto statusText = mediaStatus(snapshot, hasDevice, selectedItem() != nullptr, found.searching, !found.error.empty());
        if (active && !snapshot.renderer.name.empty()) statusText += L"  ·  " + wide(snapshot.renderer.name);
        text(status, statusText);
        text(action, snapshot.state == State::Stopping ? uiText(TextId::Stopping) : active ? uiText(TextId::StopCasting) : uiText(TextId::StartCasting));
        enabled(action, snapshot.state != State::Stopping && (active || hasDevice && selectedItem()));
        enabled(targets, !active); enabled(refresh, !active); enabled(add, !snapshot.importing);
        enabled(remove, selectedItem() && (!active || selected() != snapshot.currentId));
        enabled(previous, active && items.size() > 1 && snapshot.state != State::Preparing && snapshot.state != State::Stopping);
        enabled(next, IsWindowEnabled(previous));
        enabled(pause, active && (snapshot.state == State::Paused || snapshot.state == State::Stopped || snapshot.state == State::Playing && snapshot.remote.canPause));
        text(pause, snapshot.state == State::Paused ? uiText(TextId::Resume) : snapshot.state == State::Stopped ? uiText(TextId::Replay) : uiText(TextId::Pause));
        for (auto h : {pause, seek, volume, mute}) visible(h, !image);
        for (auto h : {slide, interval, loop}) visible(h, image);
        text(previous, image ? uiText(TextId::PreviousVariant48) : uiText(TextId::Previous)); text(next, image ? uiText(TextId::NextVariant49) : uiText(TextId::Next));
        enabled(slide, active && snapshot.state == State::Playing); text(slide, snapshot.slideshow ? uiText(TextId::PauseSlideshow) : uiText(TextId::StartSlideshow));
        text(loop, snapshot.loop ? uiText(TextId::LoopOn) : uiText(TextId::LoopOff));
        enabled(seek, active && snapshot.remote.canSeek && snapshot.remote.durationMs > 0);
        enabled(volume, active && snapshot.remote.canVolume); enabled(mute, active && snapshot.remote.canMute);
        text(mute, snapshot.remote.muted ? uiText(TextId::Unmute) : uiText(TextId::Mute));
        if (!draggingVolume && SendMessageW(volume, TBM_GETPOS, 0, 0) != snapshot.remote.volume) SendMessageW(volume, TBM_SETPOS, TRUE, snapshot.remote.volume);
        if (!draggingSeek) {
            auto position = snapshot.remote.durationMs > 0 ? int(std::clamp<int64_t>(snapshot.remote.positionMs * 10000 / snapshot.remote.durationMs, 0, 10000)) : 0;
            if (SendMessageW(seek, TBM_GETPOS, 0, 0) != position) SendMessageW(seek, TBM_SETPOS, TRUE, position);
            auto current = std::find_if(items.begin(), items.end(), [&](auto &m) { return m.id == (active ? snapshot.currentId : selected()); });
            auto count = current == items.end() ? 0 : current - items.begin() + 1;
            text(timing, image ? (items.empty() ? uiText(TextId::NoPhotosAdded) : std::to_wstring(count) + L" / " + std::to_wstring(items.size()) + uiText(TextId::Photos2)) : mediaTime(snapshot.remote.positionMs) + L" / " + mediaTime(snapshot.remote.durationMs));
        }
        std::wstring key = std::to_wstring(selected()) + L":" + std::to_wstring(snapshot.currentId) + L":" + std::to_wstring(int(snapshot.state)) + L":" + std::to_wstring(items.size()) + L":" + std::to_wstring(devices.size()) + L":" + std::to_wstring(found.searching);
        if (key != drawKey) { drawKey = key; InvalidateRect(hwnd, nullptr, FALSE); }
    }
    void pickFiles() {
        using Microsoft::WRL::ComPtr;
        ComPtr<IFileOpenDialog> dialog;
        if (FAILED(CoCreateInstance(CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&dialog))))
            throw std::runtime_error("Cannot open the Windows file picker");
        FILEOPENDIALOGOPTIONS options{}; dialog->GetOptions(&options);
        dialog->SetOptions(options | FOS_FORCEFILESYSTEM | FOS_ALLOWMULTISELECT | FOS_FILEMUSTEXIST | FOS_PATHMUSTEXIST | FOS_NOCHANGEDIR);
        COMDLG_FILTERSPEC filter = kind == Kind::Image ? COMDLG_FILTERSPEC{uiText(TextId::ImagesJpegPng), L"*.jpg;*.jpeg;*.png"} : COMDLG_FILTERSPEC{uiText(TextId::Mp4Videos), L"*.mp4"};
        dialog->SetFileTypes(1, &filter);
        auto result = dialog->Show(GetAncestor(hwnd, GA_ROOT));
        if (result == HRESULT_FROM_WIN32(ERROR_CANCELLED)) return;
        if (FAILED(result)) throw std::runtime_error("Windows file selection failed");
        ComPtr<IShellItemArray> selection;
        if (FAILED(dialog->GetResults(&selection))) return;
        DWORD count{}; selection->GetCount(&count);
        std::vector<std::filesystem::path> paths;
        for (DWORD i = 0; i < std::min<DWORD>(256, count); ++i) {
            ComPtr<IShellItem> item; PWSTR path{};
            if (SUCCEEDED(selection->GetItemAt(i, &item)) && SUCCEEDED(item->GetDisplayName(SIGDN_FILESYSPATH, &path))) {
                paths.emplace_back(path); CoTaskMemFree(path);
            }
        }
        session->addFiles(std::move(paths), kind);
    }
    void playSelected() {
        if (!selectedItem() || snapshot.state == State::Stopping) return;
        auto target = std::find_if(devices.begin(), devices.end(), [&](auto &d) { return d.id == selectedDevice; });
        if (snapshot.active()) session->start(snapshot.renderer, selected());
        else if (target != devices.end()) session->start(*target, selected());
    }
    void command(int id) {
        switch (id) {
        case addId: pickFiles(); break;
        case removeId: session->remove(selected()); break;
        case refreshId: discovery->refresh(); break;
        case actionId: if (snapshot.active()) session->stop(); else playSelected(); break;
        case pauseId: session->playPause(); break;
        case previousId: session->next(-1); break;
        case nextId: session->next(1); break;
        case muteId: session->mute(!snapshot.remote.muted); break;
        case slideId: case intervalId: case loopId: {
            int index = int(SendMessageW(interval, CB_GETCURSEL, 0, 0));
            session->slideshow(id == slideId ? !snapshot.slideshow : snapshot.slideshow,
                index == 0 ? 3 : index == 2 ? 10 : 5, id == loopId ? !snapshot.loop : snapshot.loop); break;
        }
        case infoId: {
            auto detail = uiText(TextId::DlnaOriginalFileStreamingNvideoMp4H264Aac) + wide(snapshot.renderer.name + " " + snapshot.renderer.address);
            detail += L"\n" + diagnosticText(snapshot.error) + L"\n" + diagnosticText(snapshot.importError) + L"\n" + diagnosticText(found.error);
            detail += uiText(TextId::NifAReceiverIsFoundButCannotReadFiles);
            MessageBoxW(hwnd, detail.c_str(), uiText(TextId::ConnectionDetails), MB_OK | MB_ICONINFORMATION); break;
        }
        }
        update();
    }
    void drawButton(const DRAWITEMSTRUCT &item) {
        bool inCard = item.CtlID == addId || item.CtlID == removeId || item.CtlID == refreshId;
        FillRect(item.hDC, &item.rcItem, inCard ? surface : background);
        bool primary = item.CtlID == actionId && !snapshot.active(), disabled = item.itemState & ODS_DISABLED;
        auto fill = primary && !disabled ? theme.accent : theme.surface;
        auto ink = disabled ? theme.secondary : primary ? theme.onAccent : theme.text;
        if (item.itemState & ODS_SELECTED) fill = theme.border;
        rounded(item.hDC, item.rcItem, px(10), fill, primary && !disabled ? theme.accent : theme.border);
        wchar_t labelText[128]{}; GetWindowTextW(item.hwndItem, labelText, 128);
        label(item.hDC, labelText, item.rcItem, font, ink, DT_CENTER | DT_SINGLELINE | DT_VCENTER);
        if (item.itemState & ODS_FOCUS) { auto r = item.rcItem; InflateRect(&r, -px(3), -px(3)); DrawFocusRect(item.hDC, &r); }
    }
    LRESULT trackbarDraw(NMCUSTOMDRAW *draw) {
        if (draw->dwDrawStage != CDDS_PREPAINT) return CDRF_DODEFAULT;
        auto control = draw->hdr.hwndFrom;
        RECT area{}, channel{}, thumb{};
        GetClientRect(control, &area);
        SendMessageW(control, TBM_GETCHANNELRECT, 0, reinterpret_cast<LPARAM>(&channel));
        SendMessageW(control, TBM_GETTHUMBRECT, 0, reinterpret_cast<LPARAM>(&thumb));
        FillRect(draw->hdc, &area, background);
        int center = (area.top + area.bottom) / 2;
        channel.top = center - px(2); channel.bottom = center + px(2);
        rounded(draw->hdc, channel, px(2), theme.border, theme.border);
        bool available = IsWindowEnabled(control) != FALSE;
        int x = (thumb.left + thumb.right) / 2;
        auto progress = channel; progress.right = x;
        if (available) rounded(draw->hdc, progress, px(2), theme.accent, theme.accent);
        RECT knob{x - px(6), center - px(6), x + px(6), center + px(6)};
        rounded(draw->hdc, knob, px(6), available ? theme.accent : theme.secondary, theme.background);
        if (GetFocus() == control) { InflateRect(&area, -px(1), -px(1)); DrawFocusRect(draw->hdc, &area); }
        return CDRF_SKIPDEFAULT;
    }
    void paintInterval(HDC dc) {
        RECT area{}; GetClientRect(interval, &area); FillRect(dc, &area, background);
        rounded(dc, area, px(8), theme.surface, theme.border);
        int index = int(SendMessageW(interval, CB_GETCURSEL, 0, 0));
        auto textArea = area; textArea.left += px(10); textArea.right -= px(20);
        label(dc, index == 0 ? uiText(TextId::Text3S) : index == 2 ? uiText(TextId::Text10S) : uiText(TextId::Text5S), textArea, smallFont, theme.text);
        textArea = area; textArea.left = area.right - px(20);
        label(dc, L"⌄", textArea, font, theme.secondary, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
        if (GetFocus() == interval) { InflateRect(&area, -px(3), -px(3)); DrawFocusRect(dc, &area); }
    }
    static LRESULT CALLBACK intervalProcedure(HWND control, UINT message, WPARAM w, LPARAM l, UINT_PTR, DWORD_PTR data) {
        auto p = reinterpret_cast<Impl *>(data);
        if (message == WM_PAINT) {
            PAINTSTRUCT ps{}; auto dc = BeginPaint(control, &ps); p->paintInterval(dc); EndPaint(control, &ps); return 0;
        }
        if (message == WM_PRINTCLIENT) { p->paintInterval(reinterpret_cast<HDC>(w)); return 0; }
        if (message == WM_NCDESTROY) RemoveWindowSubclass(control, intervalProcedure, 1);
        return DefSubclassProc(control, message, w, l);
    }
    LRESULT deviceDraw(NMLVCUSTOMDRAW *draw) {
        if (draw->nmcd.dwDrawStage == CDDS_PREPAINT) {
            RECT area{}; GetClientRect(targets, &area); FillRect(draw->nmcd.hdc, &area, surface);
            return CDRF_NOTIFYITEMDRAW;
        }
        if (draw->nmcd.dwDrawStage != CDDS_ITEMPREPAINT || draw->nmcd.dwItemSpec >= devices.size()) return CDRF_DODEFAULT;
        auto i = size_t(draw->nmcd.dwItemSpec); RECT r{}; ListView_GetItemRect(targets, int(i), &r, LVIR_BOUNDS); InflateRect(&r, -px(4), -px(4));
        bool chosen = devices[i].id == selectedDevice;
        rounded(draw->nmcd.hdc, r, px(10), theme.surface, chosen ? theme.accent : theme.border);
        r.left += px(12); r.right -= px(12); auto top = r; top.bottom = top.top + px(32);
        label(draw->nmcd.hdc, wide(devices[i].name), top, font, theme.text);
        r.top += px(32); label(draw->nmcd.hdc, chosen ? uiText(TextId::Selected) : uiText(TextId::Available), r, smallFont, chosen ? theme.accent : theme.secondary);
        return CDRF_SKIPDEFAULT;
    }
    LRESULT fileDraw(NMLVCUSTOMDRAW *draw) {
        if (draw->nmcd.dwDrawStage == CDDS_PREPAINT) {
            RECT area{}; GetClientRect(files, &area); FillRect(draw->nmcd.hdc, &area, surface);
            return CDRF_NOTIFYITEMDRAW;
        }
        auto index = size_t(draw->nmcd.dwItemSpec);
        if (draw->nmcd.dwDrawStage != CDDS_ITEMPREPAINT || index >= items.size()) return CDRF_DODEFAULT;
        RECT area{}; ListView_GetItemRect(files, int(index), &area, LVIR_BOUNDS);
        InflateRect(&area, -px(3), -px(3));
        auto &item = items[index]; bool chosen = item.id == selected();
        rounded(draw->nmcd.hdc, area, px(8), chosen ? theme.border : theme.surface, chosen ? theme.accent : theme.surface);
        auto picture = area, caption = area;
        if (kind == Kind::Image) {
            InflateRect(&picture, -px(6), -px(6)); picture.bottom = picture.top + px(72);
            caption.top = picture.bottom + px(3); caption.bottom += px(2);
        } else {
            picture.left += px(5); picture.right = picture.left + px(58); picture.top += px(3); picture.bottom -= px(3);
            caption.left += px(76); caption.right -= px(10);
        }
        if (item.thumbnail) thumbnail(draw->nmcd.hdc, *item.thumbnail, picture);
        else label(draw->nmcd.hdc, L"▶", picture, font, theme.secondary, DT_CENTER | DT_SINGLELINE | DT_VCENTER);
        auto name = wide(item.title);
        if (kind == Kind::Video && item.durationMs > 0) name += L"   ·   " + mediaTime(item.durationMs);
        label(draw->nmcd.hdc, name, caption, kind == Kind::Image ? smallFont : font, theme.text,
            (kind == Kind::Image ? DT_CENTER : DT_LEFT) | DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS);
        if (chosen && GetFocus() == files) { InflateRect(&area, -px(2), -px(2)); DrawFocusRect(draw->nmcd.hdc, &area); }
        return CDRF_SKIPDEFAULT;
    }
    void paint(HDC dc) {
        RECT r{}; GetClientRect(hwnd, &r); FillRect(dc, &r, background);
        rounded(dc, contentRect, px(16), theme.surface, theme.surface); rounded(dc, deviceRect, px(16), theme.surface, theme.surface);
        auto heading = contentRect; heading.left += px(20); heading.top += px(12); heading.bottom = heading.top + px(36); heading.right -= px(190);
        label(dc, kind == Kind::Image ? uiText(TextId::PhotosVariant61) : uiText(TextId::Videos), heading, font, theme.text);
        heading = deviceRect; heading.left += px(20); heading.top += px(12); heading.bottom = heading.top + px(36); heading.right -= px(96);
        label(dc, uiText(TextId::Receivers), heading, font, theme.text);
        auto selectedMedia = selectedItem();
        if (previewRect.bottom > previewRect.top) {
            rounded(dc, previewRect, px(12), theme.background, theme.border);
            auto area = previewRect; InflateRect(&area, -px(8), -px(8));
            if (selectedMedia && selectedMedia->thumbnail) thumbnail(dc, *selectedMedia->thumbnail, area);
            else label(dc, selectedMedia ? uiText(TextId::VideoReady) : kind == Kind::Image ? uiText(TextId::DropPhotosToShareYourMoments) : uiText(TextId::DropAVideoOrClickAdd), area,
                       selectedMedia ? title : font, theme.secondary, DT_CENTER | DT_SINGLELINE | DT_VCENTER);
        }
        if (items.empty() && previewRect.bottom == previewRect.top) {
            auto area = contentRect; area.top += px(60); label(dc, uiText(TextId::DropFilesOrClickAdd), area, font, theme.secondary, DT_CENTER | DT_SINGLELINE | DT_VCENTER);
        }
        if (devices.empty() && deviceRect.bottom > px(86)) {
            auto area = deviceRect; InflateRect(&area, -px(20), -px(20)); area.top += px(70);
            label(dc, found.searching ? uiText(TextId::SearchingForReceivers) : uiText(TextId::OpenXcastOnYourTvNandConnectToThe), area, font, theme.secondary, DT_CENTER | DT_WORDBREAK);
        }
        std::wstring caption;
        for (auto &m : items) if (m.id == snapshot.currentId && snapshot.active()) caption = uiText(TextId::Casting) + wide(m.title);
        RECT footer{px(kind == Kind::Image && r.right < px(700) ? 236 : 124), r.bottom - px(38), r.right, r.bottom - px(6)};
        label(dc, caption.empty() ? uiText(TextId::OriginalFileStreamingPlayedByTheReceiver) : caption, footer, smallFont, theme.secondary);
    }
    static LRESULT CALLBACK procedure(HWND window, UINT message, WPARAM w, LPARAM l) {
        auto p = reinterpret_cast<Impl *>(GetWindowLongPtrW(window, GWLP_USERDATA));
        if (message == WM_NCCREATE) { p = static_cast<Impl *>(reinterpret_cast<CREATESTRUCTW *>(l)->lpCreateParams); SetWindowLongPtrW(window, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(p)); }
        if (!p) return DefWindowProcW(window, message, w, l);
        try {
            switch (message) {
            case WM_CREATE: p->init(window); return 0;
            case WM_SIZE: p->layout(); return 0;
            case WM_ERASEBKGND: return 1;
            case WM_PAINT: {
                PAINTSTRUCT ps{}; auto dc = BeginPaint(window, &ps); HDC memory{};
                auto buffer = BeginBufferedPaint(dc, &ps.rcPaint, BPBF_COMPATIBLEBITMAP, nullptr, &memory);
                p->paint(buffer ? memory : dc); if (buffer) EndBufferedPaint(buffer, TRUE); EndPaint(window, &ps); return 0;
            }
            case WM_DRAWITEM: p->drawButton(*reinterpret_cast<DRAWITEMSTRUCT *>(l)); return TRUE;
            case WM_CTLCOLORSTATIC: case WM_CTLCOLORBTN: case WM_CTLCOLORLISTBOX: {
                auto dc = reinterpret_cast<HDC>(w); SetTextColor(dc, p->theme.text); SetBkColor(dc, p->theme.background); SetBkMode(dc, TRANSPARENT);
                return reinterpret_cast<LRESULT>(p->background);
            }
            case WM_COMMAND: p->command(LOWORD(w)); return 0;
            case WM_NOTIFY: {
                auto h = reinterpret_cast<NMHDR *>(l);
                if ((h->idFrom == seekId || h->idFrom == volumeId) && h->code == NM_CUSTOMDRAW)
                    return p->trackbarDraw(reinterpret_cast<NMCUSTOMDRAW *>(l));
                if (h->idFrom == targetsId && h->code == NM_CUSTOMDRAW) return p->deviceDraw(reinterpret_cast<NMLVCUSTOMDRAW *>(l));
                if (h->idFrom == filesId && h->code == NM_CUSTOMDRAW) return p->fileDraw(reinterpret_cast<NMLVCUSTOMDRAW *>(l));
                if (h->code == LVN_ITEMCHANGED && !p->rebuilding) {
                    if (h->idFrom == filesId) { int i = ListView_GetNextItem(p->files, -1, LVNI_SELECTED);
                        if (i >= 0 && size_t(i) < p->items.size()) p->selections[p->kind == Kind::Image ? 1 : 0] = p->items[size_t(i)].id; }
                    if (h->idFrom == targetsId) { int i = ListView_GetNextItem(p->targets, -1, LVNI_SELECTED);
                        if (i >= 0 && size_t(i) < p->devices.size()) p->selectedDevice = p->devices[size_t(i)].id; }
                    PostMessageW(window, WM_APP + 10, 0, 0);
                }
                if (h->idFrom == filesId && h->code == NM_DBLCLK) p->playSelected();
                break;
            }
            case WM_APP + 10: p->update(); return 0;
            case WM_HSCROLL: {
                auto control = reinterpret_cast<HWND>(l); int code = LOWORD(w);
                if (control == p->seek) {
                    p->draggingSeek = code == TB_THUMBTRACK;
                    auto ms = p->snapshot.remote.durationMs * SendMessageW(control, TBM_GETPOS, 0, 0) / 10000;
                    text(p->timing, mediaTime(ms));
                    if (code != TB_THUMBTRACK && code != TB_ENDTRACK) p->session->seek(ms);
                } else if (control == p->volume) {
                    p->draggingVolume = code == TB_THUMBTRACK;
                    if (code != TB_THUMBTRACK && code != TB_ENDTRACK) p->session->volume(int(SendMessageW(control, TBM_GETPOS, 0, 0)));
                }
                return 0;
            }
            case WM_DROPFILES: {
                auto drop = reinterpret_cast<HDROP>(w); std::vector<std::filesystem::path> paths;
                auto count = std::min<UINT>(256, DragQueryFileW(drop, 0xffffffff, nullptr, 0));
                for (UINT i = 0; i < count; ++i) { std::wstring path(size_t(DragQueryFileW(drop, i, nullptr, 0)) + 1, L'\0');
                    path.resize(DragQueryFileW(drop, i, path.data(), UINT(path.size()))); paths.emplace_back(path); }
                DragFinish(drop); p->session->addFiles(std::move(paths), p->kind); return 0;
            }
            }
        } catch (const std::exception &e) { MessageBoxW(window, diagnosticText(e.what()).c_str(), uiText(TextId::ActionIncomplete), MB_ICONERROR); }
        return DefWindowProcW(window, message, w, l);
    }
};
MediaPage::MediaPage(HWND parent, std::shared_ptr<MediaCastSession> s, std::shared_ptr<IRendererDiscovery> d)
    : impl_(std::make_unique<Impl>(std::move(s), std::move(d))) {
    WNDCLASSW cls{}; cls.hInstance = GetModuleHandleW(nullptr); cls.lpfnWndProc = Impl::procedure;
    cls.lpszClassName = L"XCastMediaPage"; cls.hCursor = LoadCursorW(nullptr, IDC_ARROW); RegisterClassW(&cls);
    if (!CreateWindowExW(WS_EX_CONTROLPARENT, cls.lpszClassName, uiText(TextId::MediaCasting), WS_CHILD | WS_CLIPCHILDREN, 0, 0, 0, 0, parent, nullptr, cls.hInstance, impl_.get()))
        throw std::runtime_error("Cannot create media page");
}
MediaPage::~MediaPage() = default;
void MediaPage::show(Kind kind, UINT dpi) {
    impl_->kind = kind; impl_->dpi = dpi; impl_->fonts(); impl_->items.clear(); impl_->update(); impl_->rebuildFiles(); impl_->layout(); ShowWindow(impl_->hwnd, SW_SHOW);
}
void MediaPage::hide() { ShowWindow(impl_->hwnd, SW_HIDE); }
void MediaPage::resize(RECT r, UINT dpi) {
    if (impl_->dpi != dpi) { impl_->dpi = dpi; impl_->fonts(); impl_->rebuildFiles(); }
    MoveWindow(impl_->hwnd, r.left, r.top, r.right - r.left, r.bottom - r.top, TRUE); impl_->layout();
}
void MediaPage::update() { impl_->update(); }
void MediaPage::themeChanged() { impl_->colors(); impl_->fonts(); impl_->rebuildFiles(); InvalidateRect(impl_->hwnd, nullptr, FALSE); }
HWND MediaPage::window() const { return impl_->hwnd; }
} // namespace xcast::ui
