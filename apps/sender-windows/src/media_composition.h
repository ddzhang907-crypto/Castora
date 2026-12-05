#pragma once
#include "media_sender/windows.h"
#include "dlna_sender/windows.h"

namespace xcast::ui {
// Application composition only. Views receive contracts, never concrete protocol adapters.
struct MediaComponents {
    std::shared_ptr<media_sender::IRendererDiscovery> discovery = dlna_sender::makeWindowsDiscovery();
    std::shared_ptr<media_sender::MediaCastSession> session = std::make_shared<media_sender::MediaCastSession>(
        dlna_sender::makeWindowsControl(), media_sender::makeWindowsPublisher(), media_sender::makeWindowsCatalog());
};
}
