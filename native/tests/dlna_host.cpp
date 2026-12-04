#include "protocol.hpp"
#include <atomic>
#include <iostream>
#include <thread>
using namespace castora::dlna;
int main(int argc, char **argv) {
    try {
        Server server(argc > 1 ? argv[1] : "127.0.0.1", argc > 2 ? std::stoi(argv[2]) : 8,
                      "Castora host fixture", "8d5209b8-3e81-45d6-b0e1-94e4bcbfb121");
        Playback p;
        Backend b{[&](const Command &c) {
                      switch (c.action) {
                      case Action::Load:
                          p.state = State::Stopped;
                          p.seekable = true;
                          p.duration = 60000;
                          break;
                      case Action::Play:
                          p.state = State::Playing;
                          break;
                      case Action::Pause:
                          p.state = State::Paused;
                          break;
                      case Action::Stop:
                          p.state = State::Empty;
                          break;
                      case Action::Seek:
                          p.position = c.value;
                          break;
                      case Action::Volume:
                          p.volume = static_cast<int>(c.value);
                          break;
                      case Action::Mute:
                          p.muted = c.value != 0;
                          break;
                      }
                      return 0;
                  },
                  [&] { return p; }};
        std::cout << server.port() << std::endl;
        std::atomic<bool> running{true};
        std::thread input([&] {
            std::cin.get();
            running = false;
        });
        while (running)
            server.pump(b, 50);
        input.join();
    } catch (const std::exception &e) {
        std::cerr << e.what() << std::endl;
        return 1;
    }
}
