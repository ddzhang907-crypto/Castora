#pragma once
#include <cstddef>
#include <string>
namespace castora::airplay {
// RAOP's 16-bit mono/stereo ALAC configuration (history 10, multiplier 40, Rice limit 14).
bool alac_pcm16(const char *data, size_t size, unsigned frames, unsigned channels, std::string &littleEndian);
} // namespace castora::airplay
