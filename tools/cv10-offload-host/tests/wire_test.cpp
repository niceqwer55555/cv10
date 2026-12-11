// SPDX-License-Identifier: MIT
// End-to-end test of the network layer over real sockets (Linux/POSIX).
// It speaks exactly what Cv10KitRawStreamer.java sends: HELLO + HAND_IMU over UDP and
// CONFIG + one 614476-byte FRAME over TCP.
#include "net.h"
#include "protocol.h"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>
#include <vector>

using namespace cv10off;

namespace {

int failures = 0;

void check(bool condition, const char *what)
{
    std::printf("%s %s\n", condition ? "[ok]  " : "[FAIL]", what);
    if (!condition) failures++;
}

int connect_local(uint16_t port)
{
    int fd = int(socket(AF_INET, SOCK_STREAM, IPPROTO_TCP));
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    address.sin_addr.s_addr = inet_addr("127.0.0.1");
    if (connect(fd, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

bool send_all(int fd, const void *data, size_t size)
{
    const auto *bytes = static_cast<const uint8_t *>(data);
    size_t done = 0;
    while (done < size) {
        const ssize_t sent = send(fd, bytes + done, size - done, MSG_NOSIGNAL);
        if (sent <= 0) return false;
        done += size_t(sent);
    }
    return true;
}

void send_udp(uint16_t port, const std::vector<uint8_t> &packet)
{
    int fd = int(socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP));
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    address.sin_addr.s_addr = inet_addr("127.0.0.1");
    sendto(fd, packet.data(), packet.size(), 0, reinterpret_cast<sockaddr *>(&address), sizeof(address));
    close(fd);
}

std::vector<uint8_t> tcp_message(uint8_t type, const std::vector<uint8_t> &payload)
{
    std::vector<uint8_t> message(sizeof(TcpHeader) + payload.size());
    TcpHeader header{kMagic, kVersion, type, 0, uint32_t(payload.size())};
    std::memcpy(message.data(), &header, sizeof(header));
    std::memcpy(message.data() + sizeof(header), payload.data(), payload.size());
    return message;
}

} // namespace

int main()
{
    std::string error;

    // ---- UDP: HELLO then HAND_IMU ------------------------------------------------
    UdpListener udp;
    check(udp.open(0, error), "udp binds an ephemeral port");
    check(udp.local_port() != 0, "udp reports its port");

    std::vector<uint8_t> hello(sizeof(UdpHeader) + 4, 0);
    UdpHeader hello_header{kMagic, kVersion, kUdpHello, 4, 0xAABBCCDDu, 0};
    std::memcpy(hello.data(), &hello_header, sizeof(hello_header));
    send_udp(udp.local_port(), hello);

    uint8_t buffer[2048];
    uint32_t peer_ip = 0;
    uint16_t peer_port = 0;
    const int received = udp.receive(buffer, sizeof(buffer), peer_ip, peer_port, 1000);
    check(received == int(hello.size()), "udp delivers the whole hello");
    UdpHeader parsed{};
    if (received >= int(sizeof(parsed))) std::memcpy(&parsed, buffer, sizeof(parsed));
    check(parsed.magic == kMagic && parsed.type == kUdpHello && parsed.session == 0xAABBCCDDu,
          "udp hello parses with session");

    std::vector<uint8_t> imu(sizeof(UdpHeader) + sizeof(WireHandImu), 0);
    UdpHeader imu_header{kMagic, kVersion, kUdpHandImu, uint16_t(sizeof(WireHandImu)), 0xAABBCCDDu, 0};
    std::memcpy(imu.data(), &imu_header, sizeof(imu_header));
    WireHandImu imu_payload{};
    imu_payload.right = 1;
    imu_payload.device_ns = 1'234'567'890'123ull;
    imu_payload.ax = 0.25f;
    imu_payload.gz = -1.5f;
    std::memcpy(imu.data() + sizeof(UdpHeader), &imu_payload, sizeof(imu_payload));
    send_udp(udp.local_port(), imu);

    const int imu_received = udp.receive(buffer, sizeof(buffer), peer_ip, peer_port, 1000);
    check(imu_received == int(imu.size()), "udp delivers one imu record");
    WireHandImu imu_parsed{};
    if (imu_received >= int(sizeof(imu_parsed))) {
        std::memcpy(&imu_parsed, buffer + sizeof(UdpHeader), sizeof(imu_parsed));
    }
    check(imu_parsed.right == 1 && imu_parsed.device_ns == 1'234'567'890'123ull &&
              imu_parsed.ax == 0.25f && imu_parsed.gz == -1.5f,
          "imu record round-trips without loss");

    // ---- TCP: CONFIG then a full stereo frame -----------------------------------
    TcpFrameListener tcp;
    check(tcp.open(0, error), "tcp binds an ephemeral port");
    const int client = connect_local(tcp.local_port());
    check(client >= 0, "test client connects");
    std::string peer;
    check(tcp.accept_client(1000, peer, error), "tcp accepts the phone");

    std::vector<uint8_t> config(kHandConfigBytes, 0x5A);
    const auto config_message = tcp_message(kTcpConfig, config);
    check(send_all(client, config_message.data(), config_message.size()), "config sent");

    uint8_t type = 0;
    std::vector<uint8_t> payload;
    check(tcp.read_message(type, payload, error) && type == kTcpConfig, "config message received");
    check(payload.size() == kHandConfigBytes && payload[0] == 0x5A && payload.back() == 0x5A,
          "config payload is intact");

    std::vector<uint8_t> frame(kFramePayloadBytes);
    WireFrameHeader frame_header{};
    frame_header.device_ns = 9'876'543'210ull;
    frame_header.frame_number = 4242;
    frame_header.exposure_us = 1500;
    frame_header.a_frame = 1;
    frame_header.head_pose[0] = 0x11;
    frame_header.head_pose[0x37] = 0x22;
    std::memcpy(frame.data(), &frame_header, sizeof(frame_header));
    std::memset(frame.data() + sizeof(frame_header), 0x33, kImageBytes);
    std::memset(frame.data() + sizeof(frame_header) + kImageBytes, 0x44, kImageBytes);

    const auto frame_message = tcp_message(kTcpFrame, frame);
    check(send_all(client, frame_message.data(), frame_message.size()), "frame sent");

    check(tcp.read_message(type, payload, error) && type == kTcpFrame, "frame message received");
    check(payload.size() == kFramePayloadBytes, "frame payload is 614476 bytes");
    WireFrameHeader frame_parsed{};
    std::memcpy(&frame_parsed, payload.data(), sizeof(frame_parsed));
    check(frame_parsed.device_ns == 9'876'543'210ull && frame_parsed.frame_number == 4242 &&
              frame_parsed.exposure_us == 1500 && frame_parsed.a_frame == 1,
          "frame header round-trips");
    check(payload[sizeof(frame_parsed)] == 0x33 && payload[sizeof(frame_parsed) + kImageBytes] == 0x44,
          "both camera planes survive the split");

    close(client);
    std::printf("%s (%d failure(s))\n", failures == 0 ? "PASS" : "FAIL", failures);
    return failures == 0 ? 0 : 1;
}
