#pragma once
#include "xcast/linux.h"
#include <QCoreApplication>
#include <QObject>
#include <functional>

namespace xcast::linux_sender {
Json optionsJson(const Options &);
Options parseOptions(const Json &);
int runWorker(QCoreApplication &app);
int runWindow(int argc, char **argv, const std::string &preview = {});
class Lifecycle final : public QObject {
    Q_OBJECT
    std::function<void()> stop_;
  public:
    explicit Lifecycle(std::function<void()> stop, QObject *parent = nullptr);
  public slots:
    void locked(bool active);
    void lock();
};
} // namespace xcast::linux_sender
