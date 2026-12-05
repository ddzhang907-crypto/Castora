#include "portal.h"
#include <gio/gio.h>
#include <gio/gunixfdlist.h>
#include <algorithm>

namespace xcast::linux_sender {
namespace {
constexpr auto service = "org.freedesktop.portal.Desktop";
constexpr auto path = "/org/freedesktop/portal/desktop";
constexpr auto screenInterface = "org.freedesktop.portal.ScreenCast";
struct VariantDeleter { void operator()(GVariant *v) const { if (v) g_variant_unref(v); } };
using Variant = std::unique_ptr<GVariant, VariantDeleter>;
struct ContextScope {
    GMainContext *context;
    explicit ContextScope(GMainContext *c) : context(c) { g_main_context_push_thread_default(c); }
    ~ContextScope() { g_main_context_pop_thread_default(context); }
};
std::runtime_error failure(GError *error, const char *action) {
    std::string message = action;
    if (error) { message += ": "; message += error->message; g_error_free(error); }
    return std::runtime_error(message);
}
}
struct PortalCapture::Impl {
    GMainContext *context{g_main_context_new()};
    GDBusConnection *bus{};
    guint closedSubscription{};
    std::string session;
    Socket remote;
    uint32_t node{};
    uint64_t serial{};
    int width{}, height{};
    bool revoked{};
    std::atomic_bool &cancelled;
    explicit Impl(std::atomic_bool &cancel) : cancelled(cancel) {}
    ~Impl() {
        ContextScope scope(context);
        if (bus) {
            if (closedSubscription) g_dbus_connection_signal_unsubscribe(bus, closedSubscription);
            if (!session.empty()) {
                GError *error = nullptr;
                Variant ignored(g_dbus_connection_call_sync(bus, service, session.c_str(),
                    "org.freedesktop.portal.Session", "Close", nullptr, nullptr,
                    G_DBUS_CALL_FLAGS_NONE, 1000, nullptr, &error));
                if (error) g_error_free(error);
            }
            g_object_unref(bus);
        }
        // scope pops the thread default before the final reference is released below.
    }
    Variant request(const char *method, GVariant *args, const std::string &token) {
        struct Response { bool done{}; guint code{2}; Variant body; } response;
        std::string sender = g_dbus_connection_get_unique_name(bus) + 1;
        std::replace(sender.begin(), sender.end(), '.', '_');
        auto requestPath = std::string(path) + "/request/" + sender + "/" + token;
        guint subscription = g_dbus_connection_signal_subscribe(bus, service,
            "org.freedesktop.portal.Request", "Response", requestPath.c_str(), nullptr,
            G_DBUS_SIGNAL_FLAGS_NONE,
            [](GDBusConnection *, const gchar *, const gchar *, const gchar *, const gchar *,
               GVariant *parameters, gpointer data) {
                auto &r = *static_cast<Response *>(data);
                GVariant *body = nullptr;
                g_variant_get(parameters, "(u@a{sv})", &r.code, &body);
                r.body.reset(body);
                r.done = true;
            }, &response, nullptr);
        GError *error = nullptr;
        Variant reply(g_dbus_connection_call_sync(bus, service, path, screenInterface, method, args,
            G_VARIANT_TYPE("(o)"), G_DBUS_CALL_FLAGS_NONE, 5000, nullptr, &error));
        if (!reply) {
            g_dbus_connection_signal_unsubscribe(bus, subscription);
            throw failure(error, "无法请求桌面共享");
        }
        const gchar *returned = nullptr;
        g_variant_get(reply.get(), "(&o)", &returned);
        if (requestPath != returned) {
            g_dbus_connection_signal_unsubscribe(bus, subscription);
            throw std::runtime_error("桌面 Portal 返回了不匹配的请求标识");
        }
        auto deadline = now() + 120000000;
        while (!response.done && !cancelled && now() < deadline) {
            while (g_main_context_iteration(context, FALSE)) {}
            waitFor(10000);
        }
        g_dbus_connection_signal_unsubscribe(bus, subscription);
        if (!response.done) {
            Variant ignored(g_dbus_connection_call_sync(bus, service, requestPath.c_str(),
                "org.freedesktop.portal.Request", "Close", nullptr, nullptr,
                G_DBUS_CALL_FLAGS_NONE, 1000, nullptr, nullptr));
            throw std::runtime_error(cancelled ? "屏幕共享已取消" : "屏幕共享授权超时");
        }
        if (response.code) throw std::runtime_error("屏幕共享被取消或拒绝，请重新开始并选择屏幕。");
        return std::move(response.body);
    }
    void open() {
        ContextScope scope(context);
        GError *error = nullptr;
        bus = g_bus_get_sync(G_BUS_TYPE_SESSION, nullptr, &error);
        if (!bus) throw failure(error, "无法连接桌面会话，请在 Ubuntu 已登录桌面内运行");
        auto token = [] { return "xcast" + std::to_string(random32()); };
        auto options = [](const std::string &t) {
            GVariantBuilder b;
            g_variant_builder_init(&b, G_VARIANT_TYPE_VARDICT);
            g_variant_builder_add(&b, "{sv}", "handle_token", g_variant_new_string(t.c_str()));
            return b;
        };
        auto t = token();
        auto b = options(t);
        auto sessionToken = token();
        g_variant_builder_add(&b, "{sv}", "session_handle_token", g_variant_new_string(sessionToken.c_str()));
        auto created = request("CreateSession", g_variant_new("(a{sv})", &b), t);
        const gchar *handle = nullptr;
        if (!g_variant_lookup(created.get(), "session_handle", "&s", &handle) &&
            !g_variant_lookup(created.get(), "session_handle", "&o", &handle))
            throw std::runtime_error("Portal 未返回屏幕共享会话");
        if (!g_variant_is_object_path(handle)) throw std::runtime_error("Portal 会话路径无效");
        session = handle;
        closedSubscription = g_dbus_connection_signal_subscribe(bus, service,
            "org.freedesktop.portal.Session", "Closed", session.c_str(), nullptr,
            G_DBUS_SIGNAL_FLAGS_NONE,
            [](GDBusConnection *, const gchar *, const gchar *, const gchar *, const gchar *,
               GVariant *, gpointer data) { static_cast<Impl *>(data)->revoked = true; }, this, nullptr);
        t = token(); b = options(t);
        g_variant_builder_add(&b, "{sv}", "types", g_variant_new_uint32(1));
        g_variant_builder_add(&b, "{sv}", "multiple", g_variant_new_boolean(FALSE));
        // GNOME and KDE support an embedded cursor; omit it on older/backends that do not.
        Variant modes(g_dbus_connection_call_sync(bus, service, path, "org.freedesktop.DBus.Properties",
            "Get", g_variant_new("(ss)", screenInterface, "AvailableCursorModes"), nullptr,
            G_DBUS_CALL_FLAGS_NONE, 1000, nullptr, nullptr));
        if (modes) {
            Variant boxed(g_variant_get_child_value(modes.get(), 0));
            Variant value(g_variant_get_variant(boxed.get()));
            if (g_variant_is_of_type(value.get(), G_VARIANT_TYPE_UINT32) &&
                (g_variant_get_uint32(value.get()) & 2))
                g_variant_builder_add(&b, "{sv}", "cursor_mode", g_variant_new_uint32(2));
        }
        request("SelectSources", g_variant_new("(oa{sv})", session.c_str(), &b), t);
        t = token(); b = options(t);
        auto started = request("Start", g_variant_new("(osa{sv})", session.c_str(), "", &b), t);
        Variant streams(g_variant_lookup_value(started.get(), "streams", G_VARIANT_TYPE("a(ua{sv})")));
        if (!streams || g_variant_n_children(streams.get()) != 1)
            throw std::runtime_error("请选择一个共享屏幕");
        Variant stream(g_variant_get_child_value(streams.get(), 0));
        GVariant *properties = nullptr;
        g_variant_get(stream.get(), "(u@a{sv})", &node, &properties);
        Variant props(properties);
        g_variant_lookup(properties, "size", "(ii)", &width, &height);
        g_variant_lookup(properties, "pipewire-serial", "t", &serial);
        openRemote();
    }
    void openRemote() {
        GError *error = nullptr;
        GVariantBuilder empty;
        g_variant_builder_init(&empty, G_VARIANT_TYPE_VARDICT);
        GUnixFDList *fds = nullptr;
        Variant opened(g_dbus_connection_call_with_unix_fd_list_sync(bus, service, path, screenInterface,
            "OpenPipeWireRemote", g_variant_new("(oa{sv})", session.c_str(), &empty),
            G_VARIANT_TYPE("(h)"), G_DBUS_CALL_FLAGS_NONE, 5000, nullptr, &fds, nullptr, &error));
        if (!opened) throw failure(error, "无法取得 PipeWire 共享流");
        gint index = -1;
        g_variant_get(opened.get(), "(h)", &index);
        int fd = fds ? g_unix_fd_list_get(fds, index, &error) : -1;
        if (fds) g_object_unref(fds);
        if (fd < 0) throw failure(error, "PipeWire 描述符无效");
        remote = Socket(fd);
    }
};
PortalCapture::PortalCapture(std::atomic_bool &cancel) : impl_(std::make_unique<Impl>(cancel)) {
    try { impl_->open(); }
    catch (...) {
        auto *context = impl_->context;
        impl_.reset();
        g_main_context_unref(context);
        throw;
    }
}
PortalCapture::~PortalCapture() {
    auto *context = impl_->context;
    impl_.reset();
    g_main_context_unref(context);
}
int PortalCapture::fd() const { return impl_->remote.get(); }
uint32_t PortalCapture::node() const { return impl_->node; }
std::string PortalCapture::target() const { return impl_->serial ? std::to_string(impl_->serial) : ""; }
std::pair<int, int> PortalCapture::size() const { return {impl_->width, impl_->height}; }
bool PortalCapture::closed() {
    ContextScope scope(impl_->context);
    while (g_main_context_iteration(impl_->context, FALSE)) {}
    return impl_->revoked || g_dbus_connection_is_closed(impl_->bus);
}
} // namespace xcast::linux_sender
