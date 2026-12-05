#pragma once
#include <windows.h>
#include "media_sender/session.h"

namespace xcast::ui {
class MediaPage {
  public:
    MediaPage(HWND parent, std::shared_ptr<media_sender::MediaCastSession>,
              std::shared_ptr<media_sender::IRendererDiscovery>);
    ~MediaPage();
    void show(media_sender::Kind, UINT dpi);
    void hide();
    void resize(RECT, UINT dpi);
    void update();
    void themeChanged();
    HWND window() const;
  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace xcast::ui
