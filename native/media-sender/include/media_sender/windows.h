#pragma once
#include "media_sender/session.h"

namespace media_sender {
std::shared_ptr<IMediaCatalog> makeWindowsCatalog();
std::shared_ptr<IMediaPublisher> makeWindowsPublisher();
} // namespace media_sender
