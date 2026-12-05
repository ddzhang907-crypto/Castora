#include "airplay.hpp"
#include <atomic>
#include <iostream>
#include <thread>
using namespace castora;
int main(int argc, char **argv) {
    try {
        // Public test vector from RFC 8032 §7.1. This executable is never shipped on Android.
        const char *key = argc > 3 && std::string(argv[3]) == "video" ? "" :
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";
        airplay::Server server(argc > 1 ? argv[1] : "127.0.0.1", argc > 2 ? std::stoi(argv[2]) : 8,
                               "Castora Wire Test", "99a164ae-3ee1-4178-9bbb-3ba774260ca0", key);
        media::Playback p;
        media::Backend backend{[&](const media::Command &c) {
                                   using namespace media;
                                   switch (c.action) {
                                   case Action::Load:
                                       p = {State::Stopped, 60000, 0, 100, false, true};
                                       break;
                                   case Action::Play:
                                       p.state = State::Playing;
                                       break;
                                   case Action::Pause:
                                       p.state = State::Paused;
                                       break;
                                   case Action::Seek:
                                       p.position = c.value;
                                       break;
                                   case Action::Stop:
                                       p = {};
                                       break;
                                   default:
                                       return 501;
                                   }
                                   return 0;
                               },
                               [&] { return p; }};
        while (!server.ready())
            server.pump(backend, 20);
        std::atomic<bool> running{true};
        std::thread input([&] {
            std::cin.get();
            running = false;
        });
        std::cout << server.port() << std::endl;
        while (running)
            server.pump(backend, 25);
        input.join();
    } catch (const std::exception &e) {
        std::cerr << e.what() << std::endl;
        return 1;
    }
}
