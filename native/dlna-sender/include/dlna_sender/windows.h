#pragma once
#include "media_sender/session.h"
namespace dlna_sender {
std::shared_ptr<media_sender::IRendererDiscovery> makeWindowsDiscovery();
std::shared_ptr<media_sender::IRendererControl> makeWindowsControl();
// Explicit descriptor loading is also used by the diagnostic CLI and loopback tests.
media_sender::Renderer describe(const std::string &url, const std::string &localAddress,
                                media_sender::Cancellation = {});
}
