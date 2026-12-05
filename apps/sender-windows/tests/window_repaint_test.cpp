#include <catch2/catch_test_macros.hpp>
// Exercise the private window and real Win32 controls without exposing them as a public API.
#include "../src/window.cpp"

namespace {
struct WindowFixture {
    ULONG_PTR token{};
    Application app;
    WindowFixture() {
        Gdiplus::GdiplusStartupInput input;
        REQUIRE(Gdiplus::GdiplusStartup(&token, &input, nullptr) == Gdiplus::Ok);
        REQUIRE(SUCCEEDED(BufferedPaintInit()));
        WNDCLASSW type{};
        type.hInstance = GetModuleHandleW(nullptr);
        type.lpfnWndProc = windowProc;
        type.lpszClassName = L"XCastRepaintTest";
        RegisterClassW(&type);
        INITCOMMONCONTROLSEX controls{sizeof(controls), ICC_LISTVIEW_CLASSES | ICC_STANDARD_CLASSES};
        InitCommonControlsEx(&controls);
        REQUIRE(CreateWindowExW(0, type.lpszClassName, L"", WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN, 0, 0, 900,
                                620, nullptr, nullptr, type.hInstance, &app));
        ShowWindow(app.window, SW_SHOWNOACTIVATE);
        UpdateWindow(app.window);
    }
    ~WindowFixture() {
        DestroyWindow(app.window);
        BufferedPaintUnInit();
        Gdiplus::GdiplusShutdown(token);
    }
    void validate() {
        ValidateRect(app.window, nullptr);
        for (auto control :
             {app.list, app.display, app.start, app.mute, app.status, app.metrics, app.refresh, app.details})
            ValidateRect(control, nullptr);
    }
};
} // namespace

TEST_CASE("Repeated unchanged UI polling leaves cards and controls clean") {
    WindowFixture fixture;
    auto &app = fixture.app;
    // Let discovery settle before observing unchanged updates; announcements do not redraw identical rows.
    Sleep(1000);
    app.update();
    fixture.validate();
    for (int n = 0; n < 20; ++n) {
        auto devices = app.devices;
        SendMessageW(app.window, WM_TIMER, 1, 0);
        if (devices != app.devices) {
            fixture.validate();
            continue;
        }
        REQUIRE_FALSE(GetUpdateRect(app.window, nullptr, FALSE));
        for (auto control :
             {app.list, app.display, app.start, app.mute, app.status, app.metrics, app.refresh, app.details})
            REQUIRE_FALSE(GetUpdateRect(control, nullptr, FALSE));
    }
    // A screen-selection notification must repaint that card, but not the device card.
    app.command(displayId);
    RECT dirty{}, overlap{};
    REQUIRE(GetUpdateRect(app.window, &dirty, FALSE));
    REQUIRE(EqualRect(&dirty, &app.screenCard));
    REQUIRE_FALSE(IntersectRect(&overlap, &dirty, &app.deviceCard));
}

TEST_CASE("Buffered drawing presents only the completed frame") {
    REQUIRE(SUCCEEDED(BufferedPaintInit()));
    auto screen = GetDC(nullptr);
    auto target = CreateCompatibleDC(screen);
    auto bitmap = CreateCompatibleBitmap(screen, 16, 16);
    auto previous = SelectObject(target, bitmap);
    RECT area{0, 0, 16, 16};
    auto before = CreateSolidBrush(RGB(10, 20, 30));
    auto after = CreateSolidBrush(RGB(40, 50, 60));
    FillRect(target, &area, before);
    bufferedPaint(target, area, [&](HDC memory) {
        REQUIRE(memory != target);
        FillRect(memory, &area, after);
        REQUIRE(GetPixel(target, 8, 8) == RGB(10, 20, 30));
    });
    REQUIRE(GetPixel(target, 8, 8) == RGB(40, 50, 60));
    DeleteObject(before);
    DeleteObject(after);
    SelectObject(target, previous);
    DeleteObject(bitmap);
    DeleteDC(target);
    ReleaseDC(nullptr, screen);
    BufferedPaintUnInit();
}
