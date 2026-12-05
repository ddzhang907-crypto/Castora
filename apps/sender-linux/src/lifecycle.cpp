#include "app.h"
#include <QDBusConnection>
#include <QDBusInterface>
#include <QDBusObjectPath>
#include <QDBusReply>
#include <unistd.h>

namespace xcast::linux_sender {
Lifecycle::Lifecycle(std::function<void()> stop, QObject *parent) : QObject(parent), stop_(std::move(stop)) {
    auto session = QDBusConnection::sessionBus();
    session.connect("org.gnome.ScreenSaver", "/org/gnome/ScreenSaver", "org.gnome.ScreenSaver",
                    "ActiveChanged", this, SLOT(locked(bool)));
    session.connect("org.freedesktop.ScreenSaver", "/org/freedesktop/ScreenSaver", "org.freedesktop.ScreenSaver",
                    "ActiveChanged", this, SLOT(locked(bool)));
    auto system = QDBusConnection::systemBus();
    system.connect("org.freedesktop.login1", "/org/freedesktop/login1", "org.freedesktop.login1.Manager",
                   "PrepareForSleep", this, SLOT(locked(bool)));
    QDBusInterface manager("org.freedesktop.login1", "/org/freedesktop/login1",
                           "org.freedesktop.login1.Manager", system);
    manager.setTimeout(1000);
    QDBusReply<QDBusObjectPath> result = manager.call("GetSessionByPID", uint(getpid()));
    if (result.isValid())
        system.connect("org.freedesktop.login1", result.value().path(), "org.freedesktop.login1.Session",
                       "Lock", this, SLOT(lock()));
}
void Lifecycle::locked(bool active) { if (active) lock(); }
void Lifecycle::lock() { stop_(); }
} // namespace xcast::linux_sender
