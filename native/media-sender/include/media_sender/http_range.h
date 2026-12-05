#pragma once
#include <cstdint>
#include <string_view>
namespace media_sender {
struct ByteRange { int status{200}; uint64_t first{}, length{}; };
ByteRange byteRange(std::string_view header, uint64_t size);
}
