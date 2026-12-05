#pragma once
#include "../net/socket.hpp"
#include "airplay.hpp"
#include "plist.hpp"

namespace castora::airplay {
class Transport {
  public:
    explicit Transport(std::string ip) : ip_(std::move(ip)) {}
    Reply request(const Request &r, net::Socket control, const std::string &peer);
    void watch(fd_set &reads, net::Socket &top) const;
    void poll();
    void disconnected(net::Socket control);
    bool owns(net::Socket control) const { return owner_ == control && control != net::invalid; }

  private:
    std::string ip_;
    net::Socket owner_ = net::invalid;
    net::Fd eventListener_, event_, timing_;
    sockaddr_in sender_{};
    std::string session_;
    uint16_t eventPort_ = 0, clockPort_ = 0;
    Time::time_point nextTiming_{};
    Reply setup(const plist::Value &body, net::Socket control, const std::string &peer);
    void reset();
};
} // namespace castora::airplay
