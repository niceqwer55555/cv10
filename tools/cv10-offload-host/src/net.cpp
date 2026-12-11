// SPDX-License-Identifier: MIT
#include "net.h"
#include "protocol.h"

#include <cerrno>
#include <chrono>
#include <cstring>

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#pragma comment(lib, "ws2_32.lib")
using socklen_type = int;
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
using socklen_type = socklen_t;
#endif

namespace cv10off {
namespace {

#ifdef _WIN32
bool ensure_winsock()
{
    static bool ready = [] {
        WSADATA data;
        return WSAStartup(MAKEWORD(2, 2), &data) == 0;
    }();
    return ready;
}
void close_socket(intptr_t s)
{
    if (s != -1) closesocket(SOCKET(s));
}
int last_error() { return WSAGetLastError(); }
bool would_block(int error) { return error == WSAETIMEDOUT || error == WSAEWOULDBLOCK; }
#else
bool ensure_winsock() { return true; }
void close_socket(intptr_t s)
{
    if (s != -1) ::close(int(s));
}
int last_error() { return errno; }
bool would_block(int error) { return error == EAGAIN || error == EWOULDBLOCK || error == EINTR; }
#endif

bool set_reuse(intptr_t s)
{
    int one = 1;
    return setsockopt(int(s), SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char *>(&one),
                      sizeof(one)) == 0;
}

} // namespace

uint64_t monotonic_ns()
{
    using namespace std::chrono;
    return uint64_t(duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count());
}

namespace {
uint16_t bound_port(intptr_t s)
{
    sockaddr_in address{};
    socklen_type size = sizeof(address);
    if (getsockname(int(s), reinterpret_cast<sockaddr *>(&address), &size) != 0) return 0;
    return ntohs(address.sin_port);
}
} // namespace

uint16_t UdpListener::local_port() const
{
    return socket_ == -1 ? 0 : bound_port(socket_);
}

uint16_t TcpFrameListener::local_port() const
{
    return listener_ == -1 ? 0 : bound_port(listener_);
}

bool UdpListener::open(uint16_t port, std::string &error)
{
    if (!ensure_winsock()) {
        error = "WSAStartup failed";
        return false;
    }
    intptr_t s = intptr_t(socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP));
    if (s == -1) {
        error = "socket() failed: " + std::to_string(last_error());
        return false;
    }
    set_reuse(s);
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_ANY);
    address.sin_port = htons(port);
    if (bind(int(s), reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0) {
        error = "bind(" + std::to_string(port) + ") failed: " + std::to_string(last_error());
        close_socket(s);
        return false;
    }
#ifdef _WIN32
    DWORD timeout = 200;
    setsockopt(int(s), SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&timeout), sizeof(timeout));
#else
    timeval timeout{0, 200000};
    setsockopt(int(s), SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
#endif
    socket_ = s;
    return true;
}

int UdpListener::receive(uint8_t *buffer, size_t capacity, uint32_t &peer_ip, uint16_t &peer_port,
                         int timeout_ms)
{
    if (socket_ == -1) return -1;
#ifdef _WIN32
    DWORD timeout = DWORD(timeout_ms < 0 ? 200 : timeout_ms);
    setsockopt(int(socket_), SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&timeout), sizeof(timeout));
#else
    timeval timeout{timeout_ms / 1000, (timeout_ms % 1000) * 1000};
    setsockopt(int(socket_), SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
#endif
    sockaddr_in peer{};
    socklen_type peer_size = sizeof(peer);
    const int received = int(recvfrom(int(socket_), reinterpret_cast<char *>(buffer), int(capacity), 0,
                                      reinterpret_cast<sockaddr *>(&peer), &peer_size));
    if (received < 0) return would_block(last_error()) ? -1 : -2;
    peer_ip = ntohl(peer.sin_addr.s_addr);
    peer_port = ntohs(peer.sin_port);
    return received;
}

void UdpListener::close()
{
    close_socket(socket_);
    socket_ = -1;
}

bool TcpFrameListener::open(uint16_t port, std::string &error)
{
    if (!ensure_winsock()) {
        error = "WSAStartup failed";
        return false;
    }
    intptr_t s = intptr_t(socket(AF_INET, SOCK_STREAM, IPPROTO_TCP));
    if (s == -1) {
        error = "socket() failed: " + std::to_string(last_error());
        return false;
    }
    set_reuse(s);
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_ANY);
    address.sin_port = htons(port);
    if (bind(int(s), reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0 ||
        listen(int(s), 1) != 0) {
        error = "bind/listen(" + std::to_string(port) + ") failed: " + std::to_string(last_error());
        close_socket(s);
        return false;
    }
    listener_ = s;
    return true;
}

bool TcpFrameListener::accept_client(int timeout_ms, std::string &peer, std::string &error)
{
    if (listener_ == -1) {
        error = "listener closed";
        return false;
    }
    fd_set set;
    FD_ZERO(&set);
    FD_SET(int(listener_), &set);
    timeval timeout{timeout_ms / 1000, (timeout_ms % 1000) * 1000};
    const int ready = select(int(listener_) + 1, &set, nullptr, nullptr, &timeout);
    if (ready <= 0) return false;

    sockaddr_in address{};
    socklen_type size = sizeof(address);
    intptr_t client = intptr_t(::accept(int(listener_), reinterpret_cast<sockaddr *>(&address), &size));
    if (client == -1) {
        error = "accept() failed: " + std::to_string(last_error());
        return false;
    }
    int one = 1;
    setsockopt(int(client), IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char *>(&one), sizeof(one));
    char text[64];
    inet_ntop(AF_INET, &address.sin_addr, text, sizeof(text));
    peer = std::string(text) + ":" + std::to_string(ntohs(address.sin_port));
    client_ = client;
    return true;
}

namespace {
bool recv_exact(intptr_t socket, uint8_t *data, size_t size)
{
    size_t done = 0;
    while (done < size) {
        const int got = int(recv(int(socket), reinterpret_cast<char *>(data + done), int(size - done), 0));
        if (got <= 0) return false;
        done += size_t(got);
    }
    return true;
}
} // namespace

bool TcpFrameListener::read_message(uint8_t &type, std::vector<uint8_t> &payload, std::string &error)
{
    if (client_ == -1) {
        error = "not connected";
        return false;
    }
    uint8_t header[12];
    if (!recv_exact(client_, header, sizeof(header))) {
        error = "peer closed";
        disconnect();
        return false;
    }
    TcpHeader parsed{};
    std::memcpy(&parsed, header, sizeof(parsed));
    if (parsed.magic != kMagic || parsed.version != kVersion || parsed.length > 0x100000) {
        error = "bad tcp header";
        disconnect();
        return false;
    }
    type = parsed.type;
    payload.resize(parsed.length);
    if (parsed.length != 0 && !recv_exact(client_, payload.data(), payload.size())) {
        error = "short payload";
        disconnect();
        return false;
    }
    return true;
}

void TcpFrameListener::disconnect()
{
    close_socket(client_);
    client_ = -1;
}

void TcpFrameListener::close()
{
    disconnect();
    close_socket(listener_);
    listener_ = -1;
}

} // namespace cv10off
