#pragma once
#include "localization.h"
#include "xcast/core.h"
#include <string>

namespace xcast::ui {
struct Presentation {
    std::wstring action, status;
    bool active{}, canAct{}, canSelect{}, canMute{}, error{};
};
inline Presentation present(const SessionSnapshot &snapshot, bool selected, bool screen, bool discovered,
                            bool searching, bool networkError) {
    Presentation p;
    p.canSelect = snapshot.state == SessionState::Idle || snapshot.state == SessionState::Failed;
    p.active = !p.canSelect;
    p.canMute = p.canSelect || snapshot.state == SessionState::Streaming;
    p.canAct = p.active || (selected && screen);
    switch (snapshot.state) {
    case SessionState::Idle:
        p.action = uiText(TextId::StartCasting);
        p.status = networkError ? uiText(TextId::ConnectToWiFiOrEthernetThenSearchAgain)
                   : !screen    ? uiText(TextId::NoDisplayAvailableConnectADisplayAndTryAgain)
                   : discovered ? (selected ? uiText(TextId::ReadyToShareYourScreen) : uiText(TextId::ChooseAReceiver))
                   : searching  ? uiText(TextId::SearchingForXcastReceiversOnYourLocalNetwork)
                                : uiText(TextId::NoReceiversFoundOpenXcastOnYourTvAnd);
        p.error = networkError || !screen;
        break;
    case SessionState::Connecting:
        p.action = uiText(TextId::Cancel);
        p.status = uiText(TextId::ConnectingToTheReceiver);
        break;
    case SessionState::Preparing:
        p.action = uiText(TextId::Cancel);
        p.status = uiText(TextId::PreparingVideoAndAudio);
        break;
    case SessionState::Streaming:
        p.action = uiText(TextId::StopCasting);
        p.status = snapshot.firstOutput ? uiText(TextId::CastingReceiverIsDisplayingYourScreen) : uiText(TextId::CastingWaitingForReceiverFeedback);
        break;
    case SessionState::Stopping:
        p.action = uiText(TextId::Stopping);
        p.status = uiText(TextId::EndingCastingPleaseWait);
        p.canAct = false;
        p.canMute = false;
        break;
    case SessionState::Failed:
        p.action = uiText(TextId::CastAgain);
        p.error = true;
        const auto &e = snapshot.error;
        if (e.find("HDR") != std::string::npos)
            p.status = uiText(TextId::TurnOffHdrInSystemDisplaySettingsThenCast);
        else if (e.find("encoder") != std::string::npos || e.find("H.264") != std::string::npos ||
                 e.find("MFT") != std::string::npos)
            p.status = uiText(TextId::HardwareEncodingUnavailableCheckYourGraphicsDriverAndConnection);
        else if (e.find("apture") != std::string::npos || e.find("display") != std::string::npos)
            p.status = uiText(TextId::ScreenCaptureUnavailableCheckYourDisplayAndCastAgain);
        else if (e.find("job") != std::string::npos)
            p.status = uiText(TextId::CannotStartCastingOpenXcastDirectlyFromFileExplorer);
        else
            p.status = uiText(TextId::ConnectionFailedCheckTheReceiverAndNetworkThenTry);
        break;
    }
    return p;
}
} // namespace xcast::ui
