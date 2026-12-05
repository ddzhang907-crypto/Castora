#pragma once
#include <string>
#include <string_view>

namespace castora::airplay {
// An empty output on success leaves the original HLS bytes untouched.
bool expand_hls_playlist(std::string_view text, std::string &output);
} // namespace castora::airplay
