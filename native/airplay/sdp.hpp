#pragma once
#include "airplay.hpp"
#include "plist.hpp"
namespace castora::airplay {
// Normalize the legacy text negotiation to the same audio track description as binary SETUP.
int audio_sdp(const std::string &, plist::Value &track);
bool audio_transport(const std::string &, uint16_t &control, uint16_t &timing);
} // namespace castora::airplay
