#include <algorithm>
#include "app.h"
#include "localization.h"
#include "window_style.h"
#include <QApplication>
#include <QCheckBox>
#include <QCloseEvent>
#include <QComboBox>
#include <QFrame>
#include <QHBoxLayout>
#include <QLabel>
#include <QListWidget>
#include <QMenu>
#include <QPlainTextEdit>
#include <QProcess>
#include <QPushButton>
#include <QResizeEvent>
#include <QScrollArea>
#include <QScrollBar>
#include <QSignalBlocker>
#include <QStackedWidget>
#include <QStyle>
#include <QSystemTrayIcon>
#include <QTimer>
#include <QToolButton>
#include <QVBoxLayout>

namespace xcast::linux_sender {
namespace {
QLabel *label(const QString &text, const char *name) {
    auto *result = new QLabel(text);
    result->setTextFormat(Qt::PlainText); result->setObjectName(name);
    return result;
}
class Window final : public QWidget {
    std::unique_ptr<Discovery> discovery_;
    std::vector<Device> devices_;
    std::vector<Display> displays_;
    QComboBox *screens_{};
    QListWidget *receivers_{};
    QCheckBox *audio_{};
    QPushButton *action_{};
    QLabel *status_{}, *statusTitle_{}, *indicator_{}, *empty_{}, *count_{}, *sourceHint_{};
    QPlainTextEdit *details_{};
    QToolButton *refreshButton_{}, *more_{};
    QFrame *source_{};
    QBoxLayout *cards_{}, *sourceControls_{};
    QStackedWidget *devicePages_{};
    ui::ScreenIllustration *illustration_{};
    QSystemTrayIcon *tray_{};
    QProcess *process_{};
    QTimer refresh_, watchdog_;
    QProcess *candidate_{};
    Micros candidateUpdate_{};
    bool stopping_{}, quitting_{}, preview_{};
    Micros stopAt_{}, lastUpdate_{}, searchAt_{now()};
    SessionState state_{SessionState::Idle};
    Json last_ = Json::object();
    QString screenError_, activeDeviceId_;

    QString key(const Device &device) const { return QString::fromStdString(device.id); }
    static void writeCommand(QProcess *child, const Json &j) {
        if (child && child->state() == QProcess::Running) {
            auto text = j.dump() + "\n";
            child->write(text.data(), qint64(text.size()));
        }
    }
    void command(const Json &j) { writeCommand(process_, j); }
    static void retire(QProcess *child) {
        writeCommand(child, {{"type", "stop"}});
        QTimer::singleShot(10000, child, [child] {
            if (child->state() != QProcess::NotRunning) child->kill();
        });
    }
    void cancelCandidate() {
        if (!candidate_) return;
        auto *child = candidate_;
        candidate_ = nullptr;
        retire(child);
        present();
    }
    void present() {
        const bool active = process_ || (preview_ && state_ != SessionState::Idle && state_ != SessionState::Failed);
        const bool ready = receivers_->currentRow() >= 0 && screens_->count() > 0;
        QString title, description, button = QCoreApplication::translate("XCast", "Start casting");
        QColor color = ui::secondary;
        if (stopping_ || state_ == SessionState::Stopping) {
            title = QCoreApplication::translate("XCast", "Ending casting"); description = QCoreApplication::translate("XCast", "Releasing screen and audio. Please wait…"); button = QCoreApplication::translate("XCast", "Stopping…");
        } else switch (state_) {
        case SessionState::Connecting:
            title = QCoreApplication::translate("XCast", "Connecting"); description = QCoreApplication::translate("XCast", "Connecting to the receiver…"); button = QCoreApplication::translate("XCast", "Cancel connection"); color = ui::accent; break;
        case SessionState::Preparing:
            title = QCoreApplication::translate("XCast", "Preparing video"); description = QCoreApplication::translate("XCast", "If prompted, choose a screen and allow sharing.");
            button = QCoreApplication::translate("XCast", "Cancel connection"); color = ui::accent; break;
        case SessionState::Streaming:
            title = QCoreApplication::translate("XCast", "Casting");
            description = last_.value("firstOutput", false) ? QCoreApplication::translate("XCast", "The receiver is displaying your screen. You can stop sharing at any time.") : QCoreApplication::translate("XCast", "Video sent. Waiting for the receiver to display it…");
            button = QCoreApplication::translate("XCast", "Stop casting"); color = ui::success; break;
        case SessionState::Failed:
            title = QCoreApplication::translate("XCast", "Connection failed"); description = QCoreApplication::translate("XCast", "Check the receiver and screen sharing permission. Open details for more information.");
            button = active ? QCoreApplication::translate("XCast", "Cancel connection") : QCoreApplication::translate("XCast", "Reconnect"); color = ui::error; break;
        default:
            if (!screenError_.isEmpty()) {
                title = QCoreApplication::translate("XCast", "Screen unavailable"); description = QCoreApplication::translate("XCast", "Click Refresh beside the receiver list to try again."); color = ui::error;
            } else if (ready) {
                title = QCoreApplication::translate("XCast", "Ready"); description = QCoreApplication::translate("XCast", "Share your screen with the selected receiver."); color = ui::accent;
            } else if (devices_.empty()) {
                title = QCoreApplication::translate("XCast", "Waiting for a receiver"); description = QCoreApplication::translate("XCast", "Open Castora Receiver on a device connected to the same network.");
            } else {
                title = QCoreApplication::translate("XCast", "Choose receiver"); description = QCoreApplication::translate("XCast", "Choose a receiver from the list to share your screen.");
            }
            break;
        }
        for (int i = 0; i < receivers_->count(); ++i) {
            auto *item = receivers_->item(i);
            item->setData(Qt::UserRole + 1, active && item->data(Qt::UserRole).toString() == activeDeviceId_
                ? QCoreApplication::translate("XCast", "Casting · click to disconnect")
                : QCoreApplication::translate("XCast", "Available"));
        }
        statusTitle_->setText(title);
        indicator_->setStyleSheet(QString("background: %1; border-radius: 4px;").arg(color.name()));
        const bool switchTarget = active && ready && receivers_->currentItem()->data(Qt::UserRole).toString() != activeDeviceId_;
        if (candidate_) description = QCoreApplication::translate("XCast", "If prompted, choose a screen and allow sharing.");
        status_->setText(description);
        action_->setText(candidate_ ? QCoreApplication::translate("XCast", "Cancel connection") : switchTarget && !stopping_ ? QCoreApplication::translate("XCast", "Start casting") : button);
        action_->setEnabled(!stopping_ && state_ != SessionState::Stopping && (active || ready));
        if (action_->property("active").toBool() != active) {
            action_->setProperty("active", active); action_->style()->unpolish(action_); action_->style()->polish(action_);
        }
        action_->setIcon(active ? QIcon() : ui::icon(ui::Glyph::Cast, ui::background));
        screens_->setEnabled(!active && screens_->count() > 1); receivers_->setEnabled(!stopping_ && !candidate_); refreshButton_->setEnabled(!stopping_);
        audio_->setEnabled(!active || (state_ == SessionState::Streaming && !stopping_));
    }
    void stop() {
        cancelCandidate();
        if (!process_ || stopping_) return;
        stopping_ = true; stopAt_ = now(); present();
        command({{"type", "stop"}});
    }
    void setDevices(std::vector<Device> devices) {
        if (devices != devices_) {
            const QSignalBlocker block(receivers_);
            auto *current = receivers_->currentItem();
            auto selected = current ? current->data(Qt::UserRole).toString() : QString();
            devices_ = std::move(devices); receivers_->clear();
            for (const auto &d : devices_) {
                auto name = QString::fromStdString(d.name);
                auto address = QString::fromStdString(d.address) + ":" + QString::number(d.port);
                auto *item = new QListWidgetItem(name, receivers_);
                item->setData(Qt::UserRole, key(d)); item->setData(Qt::UserRole + 1, QCoreApplication::translate("XCast", "Available"));
                item->setData(Qt::AccessibleTextRole, name);
                item->setToolTip(name);
                if (key(d) == selected) receivers_->setCurrentItem(item);
            }

        }
        count_->setText(devices_.empty() ? QCoreApplication::translate("XCast", "Auto discovery") : QString(QCoreApplication::translate("XCast", "Available: %1")).arg(devices_.size()));
        devicePages_->setCurrentIndex(devices_.empty() ? 0 : 1);
    }
    void discover() {
        if (!discovery_) return;
        auto discovered = discovery_->devices();
        if (process_) {
            auto active = [&](const Device &device) { return key(device) == activeDeviceId_; };
            auto current = std::find_if(devices_.begin(), devices_.end(), active);
            if (current != devices_.end() && std::none_of(discovered.begin(), discovered.end(), active))
                discovered.push_back(*current);
        }
        setDevices(std::move(discovered));
        auto error = discovery_->error();
        empty_->setText(!error.empty() ? QCoreApplication::translate("XCast", "Unable to search for receivers.\nCheck the network and try again.") :
            now() - searchAt_ < 8000000 ? QCoreApplication::translate("XCast", "Searching for receivers…\nOpen Castora on a device on the same network.") :
            QCoreApplication::translate("XCast", "No receivers found.\nEnable receiving and connect to the same network.") );
        if (!error.empty() && state_ == SessionState::Idle) details_->setPlainText(displayMessage(error));
        present();
    }
    void sourceChanged() {
        int index = screens_->currentIndex();
        const bool portal = index >= 0 && size_t(index) < displays_.size() && displays_[size_t(index)].portal;
        sourceHint_->setText(portal ? QCoreApplication::translate("XCast", "The system will ask you to confirm screen sharing when you start.") : QCoreApplication::translate("XCast", "Aspect ratio is preserved; quality adjusts to device capabilities."));
        screens_->setToolTip(screens_->currentText()); present();
    }
    void refreshScreens() {
        if (process_) return;
        const QSignalBlocker block(screens_);
        auto selected = screens_->currentData().toString();
        try {
            auto source = displays();
            screens_->clear(); displays_ = std::move(source); screenError_.clear();
            for (const auto &d : displays_) {
                auto name = d.portal ? QString(QCoreApplication::translate("XCast", "Choose a screen to share")) : (d.name == "\u9ed8\u8ba4\u5c4f\u5e55" ? QCoreApplication::translate("XCast", "Default screen") : QString::fromStdString(d.name));
                if (!d.portal) name += QString(" · %1 × %2").arg(d.width).arg(d.height);
                screens_->addItem(name, QString::fromStdString(d.id));
            }
            int index = screens_->findData(selected);
            if (index >= 0) screens_->setCurrentIndex(index);
            if (displays_.empty()) screenError_ = QCoreApplication::translate("XCast", "No screen available. Check your desktop session.");
        } catch (const std::exception &e) {
            displays_.clear(); screens_->clear(); screenError_ = displayMessage(e.what());
        }
        if (!screenError_.isEmpty()) details_->setPlainText(screenError_);
        sourceChanged();
    }
    void update(const Json &j) {
        last_ = j; state_ = SessionState(j.at("state").get<int>()); lastUpdate_ = now();
        QString info;
        auto append = [&](const QString &caption, const char *field, bool reason = true) {
            auto value = j.value(field, "");
            if (!value.empty()) info += caption + (reason ? displayMessage(value) : QString::fromStdString(value)) + "\n";
        };
        append(QCoreApplication::translate("XCast", "Reason: "), "error"); append(QCoreApplication::translate("XCast", "Status: "), "status"); append(QCoreApplication::translate("XCast", "Capture: "), "captureBackend", false);
        append(QCoreApplication::translate("XCast", "Encoder: "), "encoder", false); append(QCoreApplication::translate("XCast", "Selection: "), "encoderReason");
        if (j.value("width", 0) > 0) info +=
            QCoreApplication::translate("XCast", "Video: ") + QString::number(j.value("width", 0)) + " × " + QString::number(j.value("height", 0)) +
            " · " + QString::number(j.value("fps", 0)) + QCoreApplication::translate("XCast", " fps\nBitrate: ") +
            QString::number(j.value("bitrate", 0) / 1000) + QCoreApplication::translate("XCast", " kbps\nReceiver confirmed output: ") +
            (j.value("firstOutput", false) ? QCoreApplication::translate("XCast", "Yes") : QCoreApplication::translate("XCast", "No")) + "\n";
        append("", "captureReason");
        auto text = info.trimmed();
        if (details_->toPlainText() != text) {
            int position = details_->verticalScrollBar()->value();
            details_->setPlainText(text);
            details_->verticalScrollBar()->setValue(state_ == SessionState::Failed ? 0 : position);
        }
        if (state_ == SessionState::Streaming) {
            const QSignalBlocker block(audio_);
            audio_->setChecked(!j.value("muted", false) && j.value("audio", false));
        }
        present();
    }
    void start() {
        if (preview_ || stopping_) return;
        if (candidate_) { cancelCandidate(); return; }
        int screen = screens_->currentIndex(), receiver = receivers_->currentRow();
        if (process_ && (!receivers_->currentItem() || receivers_->currentItem()->data(Qt::UserRole).toString() == activeDeviceId_)) {
            stop();
            return;
        }
        if (screen < 0 || receiver < 0 || size_t(screen) >= displays_.size() || size_t(receiver) >= devices_.size()) return;
        Options options;
        options.receiver = devices_[size_t(receiver)]; options.display = displays_[size_t(screen)]; options.audio = audio_->isChecked();
        launch(options);
    }
    void launch(const Options &options) {
        auto *child = new QProcess(this);
        if (process_) {
            // Keep the original capture alive while the portal asks for the new grant.
            candidate_ = child;
            candidateUpdate_ = now();
        } else {
            activeDeviceId_ = key(options.receiver);
            process_ = child;
            last_ = Json::object(); details_->clear();
            lastUpdate_ = now(); state_ = SessionState::Connecting;
        }
        present();
        child->setProgram(QCoreApplication::applicationFilePath()); child->setArguments({"--worker"});
        QObject::connect(child, &QProcess::started, this, [this, child, options] {
            if (child != process_ && child != candidate_) { retire(child); return; }
            writeCommand(child, {{"type", "start"}, {"options", optionsJson(options)}});
        });
        QObject::connect(child, &QProcess::readyReadStandardOutput, this, [this, child, options, pending = QByteArray()]() mutable {
            pending += child->readAllStandardOutput();
            if (pending.size() > 65536) { child->kill(); return; }
            for (;;) {
                auto newline = pending.indexOf('\n'); if (newline < 0) break;
                auto line = pending.left(newline); pending.remove(0, newline + 1);
                try {
                    auto snapshot = Json::parse(line.constData(), line.constData() + line.size());
                    if (candidate_ == child) {
                        candidateUpdate_ = now();
                        auto phase = SessionState(snapshot.at("state").get<int>());
                        if (phase == SessionState::Failed)
                            details_->appendPlainText(displayMessage(snapshot.value("error", "")));
                        if (phase != SessionState::Streaming) continue;
                        auto *previous = process_;
                        candidate_ = nullptr;
                        process_ = child;
                        activeDeviceId_ = key(options.receiver);
                        if (previous) retire(previous);
                    }
                    if (child == process_) update(snapshot);
                }
                catch (...) { child->kill(); return; }
            }
        });
        QObject::connect(child, &QProcess::readyReadStandardError, this, [child] {
            auto bytes = child->readAllStandardError(); if (!bytes.isEmpty()) log(bytes.left(8192).toStdString());
        });
        auto finished = [this, child](int code) {
            child->deleteLater();
            if (candidate_ == child) { candidate_ = nullptr; present(); return; }
            if (process_ != child) return;
            process_ = nullptr;
            const bool failed = !stopping_ && (code || state_ == SessionState::Failed || !last_.value("error", "").empty());
            if (failed && last_.value("error", "").empty()) details_->appendPlainText(QCoreApplication::translate("XCast", "The casting process exited. Please start again."));
            { const QSignalBlocker block(audio_); audio_->setChecked(true); }
            stopping_ = false; state_ = failed ? SessionState::Failed : SessionState::Idle;
            refreshScreens(); discover(); present();
            if (quitting_) QApplication::quit();
        };
        QObject::connect(child, qOverload<int, QProcess::ExitStatus>(&QProcess::finished), this,
                         [finished](int code, QProcess::ExitStatus) { finished(code); });
        QObject::connect(child, &QProcess::errorOccurred, this, [finished](QProcess::ProcessError error) {
            if (error == QProcess::FailedToStart) finished(1);
        });
        child->start();
    }
    void adaptLayout() {
        const bool compact = width() < 780;
        cards_->setDirection(QBoxLayout::TopToBottom);
        source_->setMinimumWidth(0); source_->setMaximumWidth(QWIDGETSIZE_MAX);
        sourceControls_->setDirection(compact ? QBoxLayout::TopToBottom : QBoxLayout::LeftToRight);
        illustration_->hide(); sourceHint_->hide();
        devicePages_->setMinimumHeight(more_->isChecked() ? 120 : compact ? 128 : 168);
        cards_->setStretch(0, 0); cards_->setStretch(1, 1);
    }
    void resizeEvent(QResizeEvent *event) override {
        QWidget::resizeEvent(event); adaptLayout();
    }
    void closeEvent(QCloseEvent *event) override {
        if (process_ && tray_->isSystemTrayAvailable() && !quitting_) {
            hide(); event->ignore(); tray_->showMessage("XCast", QCoreApplication::translate("XCast", "Casting continues. Use the tray menu to stop or exit."));
        } else if (process_) { quitting_ = true; stop(); event->ignore(); }
        else QWidget::closeEvent(event);
    }
  public:
    explicit Window(bool preview = false) : preview_(preview) {
        setObjectName("window"); setWindowTitle("Castora"); resize(1040, 700); setMinimumSize(480, 560);
        const QIcon icon(":/brand/com.echo.XCastSender.png"); setWindowIcon(icon); setStyleSheet(ui::styleSheet);
        auto *layout = new QVBoxLayout(this); layout->setContentsMargins(24, 24, 24, 20); layout->setSpacing(18);
        auto *header = new QHBoxLayout; header->setSpacing(14);
        auto *heading = new QVBoxLayout; heading->setSpacing(2);
        heading->addWidget(label("XCast", "brand"));
        header->addLayout(heading); header->addStretch(); header->addWidget(label(QCoreApplication::translate("XCast", "Screen mirroring"), "mode"), 0, Qt::AlignVCenter); layout->addLayout(header);

        auto *scroll = new QScrollArea; scroll->setWidgetResizable(true); scroll->setFrameShape(QFrame::NoFrame);
        scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);
        auto *content = new QWidget; cards_ = new QBoxLayout(QBoxLayout::LeftToRight, content);
        cards_->setContentsMargins(0, 0, 0, 0); cards_->setSpacing(16);
        source_ = new QFrame; source_->setObjectName("card"); source_->setMinimumWidth(280); source_->setMaximumWidth(300);
        auto *sourceLayout = new QVBoxLayout(source_); sourceLayout->setContentsMargins(20, 20, 20, 20); sourceLayout->setSpacing(16);
        sourceLayout->addWidget(label(QCoreApplication::translate("XCast", "Your screen"), "sectionTitle"));
        illustration_ = new ui::ScreenIllustration; sourceLayout->addWidget(illustration_, 1);
        sourceControls_ = new QBoxLayout(QBoxLayout::TopToBottom); sourceControls_->setSpacing(12);
        screens_ = new ui::ScreenPicker; screens_->setAccessibleName(QCoreApplication::translate("XCast", "Shared screen"));
        screens_->setSizeAdjustPolicy(QComboBox::AdjustToMinimumContentsLengthWithIcon); screens_->setMinimumContentsLength(10);
        sourceControls_->addWidget(screens_, 1);
        audio_ = new QCheckBox(QCoreApplication::translate("XCast", "Share system audio")); audio_->setChecked(true); sourceControls_->addWidget(audio_); sourceLayout->addLayout(sourceControls_);
        sourceHint_ = label({}, "hint"); sourceHint_->setWordWrap(true); sourceLayout->addWidget(sourceHint_); cards_->addWidget(source_, 1);

        auto *target = new QFrame; target->setObjectName("card");
        auto *targetLayout = new QVBoxLayout(target); targetLayout->setContentsMargins(18, 16, 18, 18); targetLayout->setSpacing(12);
        auto *targetHeader = new QHBoxLayout; targetHeader->setSpacing(10);
        targetHeader->addWidget(label(QCoreApplication::translate("XCast", "Receivers"), "sectionTitle")); targetHeader->addStretch();
        count_ = label(QCoreApplication::translate("XCast", "Auto discovery"), "count"); targetHeader->addWidget(count_);
        refreshButton_ = new QToolButton; refreshButton_->setIcon(ui::icon(ui::Glyph::Refresh, ui::secondary));
        refreshButton_->setToolTip(QCoreApplication::translate("XCast", "Refresh receivers and screens")); refreshButton_->setAccessibleName(QCoreApplication::translate("XCast", "Refresh receivers and screens"));
        targetHeader->addWidget(refreshButton_); targetLayout->addLayout(targetHeader);
        devicePages_ = new QStackedWidget; devicePages_->setMinimumHeight(168);
        auto *emptyPage = new QWidget; auto *emptyLayout = new QVBoxLayout(emptyPage);
        emptyLayout->setContentsMargins(8, 12, 8, 12); emptyLayout->setSpacing(16); emptyLayout->addStretch();
        emptyLayout->addWidget(new ui::Symbol(ui::Glyph::Display, ui::secondary, 40), 0, Qt::AlignHCenter);
        empty_ = label(QCoreApplication::translate("XCast", "Searching for receivers…\nOpen Castora on a device on the same network."), "hint");
        empty_->setWordWrap(true); empty_->setAlignment(Qt::AlignCenter); emptyLayout->addWidget(empty_); emptyLayout->addStretch();
        devicePages_->addWidget(emptyPage);
        receivers_ = new QListWidget; receivers_->setAccessibleName(QCoreApplication::translate("XCast", "Receiver list")); receivers_->setItemDelegate(new ui::DeviceDelegate(receivers_));
        receivers_->setMouseTracking(true); receivers_->setVerticalScrollMode(QAbstractItemView::ScrollPerPixel);
        receivers_->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff); devicePages_->addWidget(receivers_);
        targetLayout->addWidget(devicePages_, 1); cards_->addWidget(target, 2);
        scroll->setWidget(content); layout->addWidget(scroll, 1);

        auto *statusBar = new QFrame; statusBar->setObjectName("statusBar");
        auto *bottom = new QHBoxLayout(statusBar); bottom->setContentsMargins(16, 15, 16, 15); bottom->setSpacing(12);
        indicator_ = label({}, "indicator"); indicator_->setFixedSize(8, 8); bottom->addWidget(indicator_);
        auto *statusLayout = new QVBoxLayout; statusLayout->setSpacing(5);
        statusTitle_ = label({}, "statusTitle"); status_ = label({}, "statusText"); status_->setWordWrap(true);
        statusLayout->addWidget(statusTitle_); statusLayout->addWidget(status_); bottom->addLayout(statusLayout, 1);
        action_ = new QPushButton; action_->setDefault(true); action_->setMinimumSize(160, 48); action_->setIconSize(QSize(20, 20));
        bottom->addWidget(action_); layout->addWidget(statusBar);
        auto *detailHeader = new QHBoxLayout; detailHeader->setContentsMargins(0, 0, 0, 0);
        more_ = new QToolButton; more_->setText(QCoreApplication::translate("XCast", "Connection details")); more_->setCheckable(true); more_->setArrowType(Qt::RightArrow);
        more_->setToolButtonStyle(Qt::ToolButtonTextBesideIcon); detailHeader->addWidget(more_); detailHeader->addStretch(); layout->addLayout(detailHeader);
        details_ = new QPlainTextEdit; details_->setReadOnly(true); details_->setAccessibleName(QCoreApplication::translate("XCast", "Connection details"));
        details_->setPlaceholderText(QCoreApplication::translate("XCast", "Video format, encoder and error details appear here after connecting."));
        details_->setFixedHeight(128); details_->hide(); layout->addWidget(details_);
        QObject::connect(more_, &QToolButton::toggled, this, [this](bool open) {
            details_->setVisible(open); more_->setArrowType(open ? Qt::DownArrow : Qt::RightArrow); adaptLayout();
        });
        QObject::connect(action_, &QPushButton::clicked, this, [this] { start(); });
        QObject::connect(audio_, &QCheckBox::toggled, this, [this](bool enabled) {
            if (process_ && state_ == SessionState::Streaming) command({{"type", "mute"}, {"value", !enabled}});
        });
        QObject::connect(receivers_, &QListWidget::currentRowChanged, this, [this] { present(); });
        auto activateDevice = [this](QListWidgetItem *item) {
            if (!process_ || stopping_) return;
            const bool same = item->data(Qt::UserRole).toString() == activeDeviceId_;
            if (same) { stop(); receivers_->clearSelection(); receivers_->setCurrentRow(-1); }
        };
        QObject::connect(receivers_, &QListWidget::itemClicked, this, activateDevice);
        QObject::connect(receivers_, &QListWidget::itemActivated, this, activateDevice);
        QObject::connect(screens_, &QComboBox::currentIndexChanged, this, [this] { sourceChanged(); });
        QObject::connect(refreshButton_, &QToolButton::clicked, this, [this] {
            if (!discovery_) return;
            searchAt_ = now(); discovery_->refresh(); refreshScreens(); discover();
        });
        QWidget::setTabOrder(screens_, audio_); QWidget::setTabOrder(audio_, refreshButton_);
        QWidget::setTabOrder(refreshButton_, receivers_); QWidget::setTabOrder(receivers_, action_); QWidget::setTabOrder(action_, more_);

        tray_ = new QSystemTrayIcon(icon, this);
        auto *menu = new QMenu(this);
        menu->addAction(QCoreApplication::translate("XCast", "Open Castora"), this, [this] { showNormal(); raise(); activateWindow(); });
        menu->addAction(QCoreApplication::translate("XCast", "Stop casting"), this, [this] { stop(); }); menu->addSeparator();
        menu->addAction(QCoreApplication::translate("XCast", "Exit"), this, [this] { quitting_ = true; if (process_) stop(); else QApplication::quit(); });
        tray_->setContextMenu(menu); tray_->setToolTip("Castora");
        QObject::connect(tray_, &QSystemTrayIcon::activated, this, [this](auto reason) {
            if (reason == QSystemTrayIcon::Trigger) { showNormal(); raise(); activateWindow(); }
        });
        if (!preview_) {
            if (tray_->isSystemTrayAvailable()) tray_->show();
            discovery_ = std::make_unique<Discovery>();
            QObject::connect(&refresh_, &QTimer::timeout, this, [this] { discover(); }); refresh_.start(1000);
            QObject::connect(&watchdog_, &QTimer::timeout, this, [this] {
                if (candidate_ && now() - candidateUpdate_ > 15000000) candidate_->kill();
                if (process_ && ((stopping_ && now() - stopAt_ > 10000000) || now() - lastUpdate_ > 15000000)) process_->kill();
            }); watchdog_.start(500);
            refreshScreens(); discover();
        }
    }
    // Deterministic render fixtures are isolated to the explicit --ui-preview path.
    void preview(const QString &state) {
        displays_ = {{"portal", "桌面", 0, 0, 1920, 1080, true}};
        screens_->addItem(QCoreApplication::translate("XCast", "Choose a screen to share"), "portal");
        if (state != "empty") {
            setDevices({{"preview-living", "客厅电视", "192.168.1.108", "", 45889},
                        {"preview-office", "书房 · Castora 接收端", "192.168.1.112", "", 45890},
                        {"preview-long", "会议室的大屏幕 · 一个很长的设备名称用于检查排版", "192.168.1.128", "", 45891}});
            if (state != "unselected") receivers_->setCurrentRow(0);
        }
        if (state == "streaming" || state == "details")
            update({{"state", int(SessionState::Streaming)}, {"status", "正在投屏"}, {"firstOutput", true},
                    {"audio", true}, {"captureBackend", "Wayland / PipeWire"}, {"encoder", "x264enc"},
                    {"encoderReason", "自动选择软件编码"}, {"width", 1920}, {"height", 1080}, {"fps", 60}, {"bitrate", 12000000}});
        else if (state == "error") update({{"state", int(SessionState::Failed)}, {"error", "屏幕共享未获授权，请重试并在系统窗口中允许。"}});
        else if (state == "connecting") state_ = SessionState::Connecting;
        else if (state == "preparing") state_ = SessionState::Preparing;
        else if (state == "stopping") state_ = SessionState::Stopping;
        if (state == "details" || state == "error") more_->setChecked(true);
        sourceChanged(); present();
    }
    ~Window() override {
        for (auto *child : findChildren<QProcess *>()) {
            QObject::disconnect(child, nullptr, this, nullptr);
            if (child->state() != QProcess::NotRunning) { child->kill(); child->waitForFinished(1000); }
        }
    }
};
}
int runWindow(int argc, char **argv, const std::string &preview) {
    QApplication app(argc, argv); app.setApplicationName("Castora Sender"); app.setDesktopFileName("com.echo.XCastSender");
    QApplication::setWindowIcon(QIcon(":/brand/com.echo.XCastSender.png"));
    QTranslator translator;
    installDisplayTranslation(app, translator, !preview.empty());
    QApplication::setStyle(new ui::Style);
    QPalette palette; palette.setColor(QPalette::Window, ui::background); palette.setColor(QPalette::WindowText, ui::text);
    palette.setColor(QPalette::Base, ui::surface); palette.setColor(QPalette::Text, ui::text);
    palette.setColor(QPalette::Button, ui::surface); palette.setColor(QPalette::ButtonText, ui::text);
    palette.setColor(QPalette::Highlight, ui::accent); palette.setColor(QPalette::HighlightedText, ui::background);
    app.setPalette(palette);
    Window window(!preview.empty());
    if (!preview.empty()) {
        window.preview(qEnvironmentVariable("XCAST_UI_PREVIEW_STATE", "selected"));
        const auto size = qEnvironmentVariable("XCAST_UI_PREVIEW_SIZE").split('x');
        if (size.size() == 2) window.resize(qMax(480, size[0].toInt()), qMax(560, size[1].toInt()));
    }
    window.show();
    if (!preview.empty()) QTimer::singleShot(800, [&] { app.exit(window.grab().save(QString::fromStdString(preview)) ? 0 : 2); });
    return app.exec();
}
} // namespace xcast::linux_sender
