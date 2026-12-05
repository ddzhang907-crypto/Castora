#pragma once
#include <gst/gst.h>
#include <string>

namespace xcast::linux_sender {
// Returns an owned copy; the capture stream keeps its original variable-rate caps.
GstCaps *encoderInputCaps(const GstCaps *captureCaps, int fps);
std::string videoConversion(int width, int height, int fps, const std::string &encoder = "x264enc");
}
