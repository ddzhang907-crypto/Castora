#include "net.h"
#include "media_sender/windows.h"
#include <windows.h>
#include <winioctl.h>
#include <catch2/catch_test_macros.hpp>

using namespace media_sender;
TEST_CASE("HTTP publisher reads sparse files past 4 GiB and revokes the last lease") {
    wchar_t directory[MAX_PATH]{}, filename[MAX_PATH]{};
    REQUIRE(GetTempPathW(MAX_PATH, directory));
    REQUIRE(GetTempFileNameW(directory, L"xcm", 0, filename));
    struct Temporary {
        const wchar_t *path;
        HANDLE handle{INVALID_HANDLE_VALUE};
        ~Temporary() { if (handle != INVALID_HANDLE_VALUE) CloseHandle(handle); DeleteFileW(path); }
    } file{filename};
    file.handle = CreateFileW(filename, GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    REQUIRE(file.handle != INVALID_HANDLE_VALUE);
    DWORD written{};
    REQUIRE(DeviceIoControl(file.handle, FSCTL_SET_SPARSE, nullptr, 0, nullptr, 0, &written, nullptr));
    constexpr uint64_t offset = 5ULL * 1024 * 1024 * 1024;
    LARGE_INTEGER position{}; position.QuadPart = offset;
    REQUIRE(SetFilePointerEx(file.handle, position, nullptr, FILE_BEGIN));
    REQUIRE(WriteFile(file.handle, "tail", 4, &written, nullptr));
    REQUIRE(written == 4);
    CloseHandle(file.handle); file.handle = INVALID_HANDLE_VALUE;
    MediaItem media; media.path = filename; media.kind = Kind::Video;
    media.mime = "video/mp4"; media.bytes = offset + 4;
    auto publisher = makeWindowsPublisher();
    auto lease = publisher->publish(media, {"127.0.0.1", "127.0.0.1"}, {});
    auto url = lease->url;
    auto response = net::request(url, "127.0.0.1", "GET", {{"Range", "bytes=" + std::to_string(offset) + "-"}}, "", {});
    REQUIRE(response.first == "HTTP/1.1 206 Partial Content");
    REQUIRE(response.body == "tail");
    REQUIRE(response.headers.at("content-range") == "bytes 5368709120-5368709123/5368709124");
    auto before = std::chrono::steady_clock::now();
    lease.reset();
    REQUIRE(std::chrono::steady_clock::now() - before < std::chrono::seconds(2));
    REQUIRE_THROWS(net::request(url, "127.0.0.1", "GET", {}, "", {}));
}
