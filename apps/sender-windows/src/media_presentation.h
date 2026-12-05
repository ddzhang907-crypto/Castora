#pragma once
#include "localization.h"
#include "media_sender/session.h"
#include <string>

namespace xcast::ui {
inline std::wstring mediaStatus(const media_sender::MediaCastSnapshot &s, bool device, bool file,
                                bool searching, bool networkError) {
    using namespace media_sender;
    if (s.state == State::Failed) {
        switch (s.errorCode) {
        case ErrorCode::File: return uiText(TextId::CannotReadTheFileAddItAgainBeforeCasting);
        case ErrorCode::Unsupported: return uiText(TextId::UnsupportedMediaChooseACompatibleMp4JpegOrPng);
        case ErrorCode::Replaced: return uiText(TextId::AnotherControllerChangedTheReceiverContentThisCastHas);
        case ErrorCode::Network: return uiText(TextId::DisconnectedCheckTheReceiverAndNetworkThenCastAgain);
        default: return uiText(TextId::TheReceiverCouldNotPlayThisContentCheckThe);
        }
    }
    if (s.state == State::Stopping) return uiText(TextId::StoppingCasting);
    if (s.state == State::Preparing) return uiText(TextId::PreparingContentForTheReceiver);
    if (s.active() && s.errorCode == ErrorCode::Network) return uiText(TextId::UnableToGetPlaybackStatusRetrying);
    if (s.state == State::Playing) return s.kind == Kind::Image ? (s.slideshow ? uiText(TextId::PlayingSlideshow) : uiText(TextId::ShowingPhoto)) : uiText(TextId::Playing);
    if (s.state == State::Paused) return uiText(TextId::Paused);
    if (s.state == State::Stopped) return uiText(TextId::PlaybackStoppedReplayOrChooseOtherContent);
    if (!s.error.empty()) return uiText(TextId::LocalStreamingStoppedTheReceiverHasNotConfirmedStopping);
    if (s.importing) return uiText(TextId::LoadingFilesAndCreatingThumbnails);
    if (!s.importError.empty()) return uiText(TextId::SomeFilesCouldNotBeAddedSeeConnectionDetails);
    if (networkError) return uiText(TextId::ConnectToWiFiOrEthernetThenSearchAgain);
    if (!device) return searching ? uiText(TextId::SearchingForReceiversOnYourLocalNetwork) : uiText(TextId::ChooseAReceiverOpenXcastOnYourTvIf);
    return file ? uiText(TextId::ReadyClickStartCasting) : uiText(TextId::DropFilesOrClickAdd2);
}
inline std::wstring mediaTime(int64_t ms) {
    if (ms < 0) return L"--:--";
    auto seconds = ms / 1000;
    auto two = [](int64_t n) { return (n < 10 ? L"0" : L"") + std::to_wstring(n); };
    return (seconds >= 3600 ? std::to_wstring(seconds / 3600) + L":" : L"") + two(seconds / 60 % 60) + L":" + two(seconds % 60);
}
}
