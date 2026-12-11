// SPDX-License-Identifier: MIT
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace cv10off {

class UdpListener {
public:
    UdpListener() = default;
    ~UdpListener() { close(); }

    bool open(uint16_t port, std::string &error);
    // Returns bytes received, or -1 on timeout/error.
    int receive(uint8_t *buffer, size_t capacity, uint32_t &peer_ip, uint16_t &peer_port,
                int timeout_ms);
    // Actual bound port (useful when open(0) was used by tests).
    uint16_t local_port() const;
    void close();

private:
    intptr_t socket_ = -1;
};

class TcpFrameListener {
public:
    TcpFrameListener() = default;
    ~TcpFrameListener() { close(); }

    bool open(uint16_t port, std::string &error);
    // Waits for a client for up to timeout_ms. Returns false on timeout.
    bool accept_client(int timeout_ms, std::string &peer, std::string &error);
    // Reads one length-prefixed message. Returns false on disconnect/error.
    bool read_message(uint8_t &type, std::vector<uint8_t> &payload, std::string &error);
    bool connected() const { return client_ != -1; }
    uint16_t local_port() const;
    void disconnect();
    void close();

private:
    intptr_t listener_ = -1;
    intptr_t client_ = -1;
};

uint64_t monotonic_ns();

} // namespace cv10off
