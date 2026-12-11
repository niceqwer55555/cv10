// SPDX-License-Identifier: MIT
// CV10 wireless 6DoF offload host: receives raw kit data from the phone over Wi-Fi, runs the
// OEM hand module on the PC and publishes grip poses to the ALVR server over localhost UDP.
#include "net.h"
#include "pose_math.h"
#include "protocol.h"

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
#include "vendor_tracker.h"
#include <windows.h>
#endif

namespace {

using namespace cv10off;

struct Options {
    std::string directory;
    std::string config_path;
    uint16_t port = kDefaultUdpPort;
    uint16_t alvr_port = kDefaultPublishPort;
    bool verbose = false;
    bool save_config = false;
    bool selftest = false;
};

Options parse(int argc, char **argv)
{
    Options options;
    for (int i = 1; i < argc; ++i) {
        const std::string arg = argv[i];
        auto next = [&](const char *name) -> std::string {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "%s needs a value\n", name);
                std::exit(2);
            }
            return argv[++i];
        };
        if (arg == "--dir") options.directory = next("--dir");
        else if (arg == "--config") options.config_path = next("--config");
        else if (arg == "--port") options.port = uint16_t(std::stoi(next("--port")));
        else if (arg == "--alvr-port") options.alvr_port = uint16_t(std::stoi(next("--alvr-port")));
        else if (arg == "--save-config") options.save_config = true;
        else if (arg == "--selftest") options.selftest = true;
        else if (arg == "--verbose") options.verbose = true;
        else if (arg == "--help" || arg == "-h") {
            std::printf(
                "cv10-offload-host\n"
                "  --dir <folder>       folder containing HandlerDLL.dll (default: exe folder or vendor\\win64)\n"
                "  --config <file>      optional 7224-byte hand config (also cached from the phone)\n"
                "  --save-config        write the config received from the phone next to the exe\n"
                "  --port <port>        UDP port, TCP uses port+1 (default %u)\n"
                "  --alvr-port <port>   localhost pose port for alvr_server_core (default %u)\n"
                "  --selftest           run the OEM module on synthetic frames and exit\n"
                "  --verbose            log per-second counters\n",
                unsigned(kDefaultUdpPort), unsigned(kDefaultPublishPort));
            std::exit(0);
        }
    }
    return options;
}

std::string executable_directory()
{
#ifdef _WIN32
    wchar_t buffer[MAX_PATH] = {};
    GetModuleFileNameW(nullptr, buffer, MAX_PATH);
    std::wstring path(buffer);
    const size_t slash = path.find_last_of(L"\\/");
    std::wstring directory = slash == std::wstring::npos ? path : path.substr(0, slash);
    std::string narrow(directory.begin(), directory.end());
    return narrow;
#else
    return ".";
#endif
}

std::vector<uint8_t> read_file(const std::string &path)
{
    std::ifstream input(path, std::ios::binary);
    return std::vector<uint8_t>(std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>());
}

bool write_file(const std::string &path, const std::vector<uint8_t> &data)
{
    std::ofstream output(path, std::ios::binary);
    output.write(reinterpret_cast<const char *>(data.data()), std::streamsize(data.size()));
    return bool(output);
}

#ifdef _WIN32

int send_socket = -1;

bool open_publisher(uint16_t port, std::string &error)
{
    send_socket = int(socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP));
    if (send_socket == -1) {
        error = "publisher socket failed";
        return false;
    }
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    address.sin_addr.s_addr = inet_addr("127.0.0.1");
    if (connect(send_socket, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0) {
        error = "publisher connect failed";
        return false;
    }
    return true;
}

void publish(const HandPoseOutput &left, const HandPoseOutput &right)
{
    WirePublishedPoses packet{};
    packet.magic = kPublishMagic;
    packet.version = kVersion;
    packet.count = 2;
    const HandPoseOutput *hands[2] = {&left, &right};
    for (int i = 0; i < 2; ++i) {
        packet.hands[i].right = hands[i]->right;
        packet.hands[i].valid = hands[i]->valid;
        packet.hands[i].pose_ns = hands[i]->pose_ns;
        packet.hands[i].px = hands[i]->position.x;
        packet.hands[i].py = hands[i]->position.y;
        packet.hands[i].pz = hands[i]->position.z;
        packet.hands[i].qx = hands[i]->orientation.x;
        packet.hands[i].qy = hands[i]->orientation.y;
        packet.hands[i].qz = hands[i]->orientation.z;
        packet.hands[i].qw = hands[i]->orientation.w;
    }
    send(send_socket, reinterpret_cast<const char *>(&packet), sizeof(packet), 0);
}

HandPoseOutput convert(bool right, uint64_t ns, const VendorPose &pose)
{
    if (pose.side != (right ? '1' : '0') || pose.state == 255) {
        HandPoseOutput invalid;
        invalid.right = right ? 1 : 0;
        invalid.valid = 0;
        invalid.pose_ns = ns;
        return invalid;
    }
    return make_grip_pose(right, ns, Vec3{pose.position[0], pose.position[1], pose.position[2]},
                          Quat{pose.quaternion[0], pose.quaternion[1], pose.quaternion[2], pose.quaternion[3]},
                          pose.state);
}

int run_selftest(VendorTracker &tracker, const Options &options)
{
    if (options.config_path.empty()) {
        std::fprintf(stderr, "--selftest needs --config <hand-config.bin>\n");
        return 2;
    }
    const std::vector<uint8_t> config = read_file(options.config_path);
    std::string error;
    if (!tracker.open(config, error)) {
        std::fprintf(stderr, "open failed: %s\n", error.c_str());
        return 1;
    }
    std::vector<uint8_t> zero(kImageBytes, 0);
    uint8_t head[0x38] = {};
    const float imu[6] = {0, 0, 9.8f, 0, 0, 0};
    for (int frame = 0; frame < 60; ++frame) {
        const uint64_t ns = 1'000'000'000ull + uint64_t(frame) * 66'666'667ull;
        tracker.push_imu(false, ns, imu);
        tracker.push_imu(true, ns, imu);
        tracker.push_frame(ns, uint32_t(frame), 2000, true, head, zero.data(), zero.data());
        std::this_thread::sleep_for(std::chrono::milliseconds(16));
    }
    VendorPose left{}, right{};
    const bool ready = tracker.poll(1'000'000'000ull + 60 * 66'666'667ull, left, right);
    std::printf("selftest: poll=%d left(side=%c state=%u) right(side=%c state=%u)\n", ready ? 1 : 0,
                left.side ? left.side : '?', left.state, right.side ? right.side : '?', right.state);
    return 0;
}

int run_host(const Options &options)
{
    SetConsoleOutputCP(CP_UTF8);
    std::string error;
    VendorTracker tracker;
    if (!tracker.load(std::wstring(options.directory.begin(), options.directory.end()), error)) {
        std::fprintf(stderr, "%s\n", error.c_str());
        return 1;
    }
    std::printf("HandlerDLL loaded from %s\n", options.directory.c_str());

    if (options.selftest) return run_selftest(tracker, options);

    std::vector<uint8_t> cached;
    if (!options.config_path.empty()) cached = read_file(options.config_path);
    if (cached.size() == kHandConfigBytes) {
        if (tracker.open(cached, error)) std::printf("hand module ready from %s\n", options.config_path.c_str());
        else std::fprintf(stderr, "hand module: %s\n", error.c_str());
    } else {
        std::printf("waiting for hand config from the phone...\n");
    }

    UdpListener udp;
    if (!udp.open(options.port, error)) {
        std::fprintf(stderr, "udp: %s\n", error.c_str());
        return 1;
    }
    TcpFrameListener tcp;
    if (!tcp.open(uint16_t(options.port + 1), error)) {
        std::fprintf(stderr, "tcp: %s\n", error.c_str());
        return 1;
    }
    if (!open_publisher(options.alvr_port, error)) {
        std::fprintf(stderr, "%s\n", error.c_str());
        return 1;
    }
    std::printf("listening udp %u / tcp %u, publishing to 127.0.0.1:%u\n", options.port,
                unsigned(options.port + 1), options.alvr_port);

    std::mutex vendor_mutex;
    std::atomic<uint64_t> latest_ns{0};
    std::atomic<bool> running{true};
    std::atomic<uint64_t> imu_count{0};
    std::atomic<uint64_t> frame_count{0};
    std::atomic<uint64_t> pose_count{0};
    std::atomic<uint32_t> session_id{0};

    std::thread tcp_thread([&] {
        std::string peer;
        while (running.load()) {
            if (!tcp.connected()) {
                if (!tcp.accept_client(100, peer, error)) continue;
                std::printf("frame channel connected: %s\n", peer.c_str());
            }
            uint8_t type = 0;
            std::vector<uint8_t> payload;
            if (!tcp.read_message(type, payload, error)) {
                std::printf("frame channel closed (%s)\n", error.c_str());
                continue;
            }
            if (type == kTcpConfig) {
                if (payload.size() != kHandConfigBytes) {
                    std::fprintf(stderr, "bad config size %zu\n", payload.size());
                    continue;
                }
                if (options.save_config) {
                    const std::string path = options.directory + "/hand-config.bin";
                    if (write_file(path, payload)) std::printf("saved %s\n", path.c_str());
                }
                std::lock_guard<std::mutex> lock(vendor_mutex);
                if (tracker.open(payload, error)) std::printf("hand module ready (%zu byte config)\n", payload.size());
                else std::fprintf(stderr, "hand module: %s\n", error.c_str());
            } else if (type == kTcpFrame) {
                if (payload.size() != kFramePayloadBytes) {
                    std::fprintf(stderr, "bad frame size %zu\n", payload.size());
                    continue;
                }
                WireFrameHeader header{};
                std::memcpy(&header, payload.data(), sizeof(header));
                const uint8_t *camera0 = payload.data() + sizeof(header);
                const uint8_t *camera1 = camera0 + kImageBytes;
                {
                    std::lock_guard<std::mutex> lock(vendor_mutex);
                    tracker.push_frame(header.device_ns, header.frame_number, header.exposure_us,
                                       header.a_frame != 0, header.head_pose, camera0, camera1);
                }
                latest_ns.store(header.device_ns);
                frame_count++;
            } else if (type == kTcpBye) {
                tcp.disconnect();
            }
        }
    });

    uint64_t last_publish = 0;
    uint64_t last_stats = monotonic_ns();
    uint64_t last_imu_seen = 0;
    uint64_t last_frame_seen = 0;
    uint64_t last_pose_seen = 0;
    uint8_t buffer[2048];
    uint32_t peer_ip = 0;
    uint16_t peer_port = 0;
    while (running.load()) {
        const int received = udp.receive(buffer, sizeof(buffer), peer_ip, peer_port, 2);
        if (received >= int(sizeof(UdpHeader))) {
            UdpHeader header{};
            std::memcpy(&header, buffer, sizeof(header));
            if (header_ok(header, size_t(received))) {
                if (header.type == kUdpHello) {
                    session_id.store(header.session);
                    std::printf("phone hello from %u.%u.%u.%u:%u session %08x\n", (peer_ip >> 24) & 255,
                                (peer_ip >> 16) & 255, (peer_ip >> 8) & 255, peer_ip & 255, peer_port,
                                header.session);
                } else if (header.type == kUdpHandImu && header.length == sizeof(WireHandImu)) {
                    WireHandImu imu{};
                    std::memcpy(&imu, buffer + sizeof(UdpHeader), sizeof(imu));
                    const float axes[6] = {imu.ax, imu.ay, imu.az, imu.gx, imu.gy, imu.gz};
                    {
                        std::lock_guard<std::mutex> lock(vendor_mutex);
                        tracker.push_imu(imu.right != 0, imu.device_ns, axes);
                    }
                    imu_count++;
                }
            }
        }

        const uint64_t ns = latest_ns.load();
        const uint64_t now = monotonic_ns();
        if (ns != 0 && now - last_publish > 5'000'000) { // <= 200 Hz
            VendorPose left{}, right{};
            HandPoseOutput out_left, out_right;
            bool got = false;
            {
                std::lock_guard<std::mutex> lock(vendor_mutex);
                got = tracker.poll(ns, left, right);
            }
            if (got) {
                out_left = convert(false, ns, left);
                out_right = convert(true, ns, right);
                publish(out_left, out_right);
                pose_count++;
            }
            last_publish = now;
        }

        if (now - last_stats > 5'000'000'000ull) {
            const uint64_t imu = imu_count.load(), frames = frame_count.load(), poses = pose_count.load();
            std::printf("imu +%llu/s frames +%llu/s poses +%llu/s\n",
                        static_cast<unsigned long long>(imu - last_imu_seen) / 5,
                        static_cast<unsigned long long>(frames - last_frame_seen) / 5,
                        static_cast<unsigned long long>(poses - last_pose_seen) / 5);
            last_stats = now;
            last_imu_seen = imu;
            last_frame_seen = frames;
            last_pose_seen = poses;
        }
    }
    running.store(false);
    tcp.close();
    if (tcp_thread.joinable()) tcp_thread.join();
    return 0;
}

#endif // _WIN32

} // namespace

int main(int argc, char **argv)
{
    Options options = parse(argc, argv);
    if (options.directory.empty()) {
        options.directory = executable_directory();
        const std::string bundled = options.directory + "\\vendor\\win64";
        if (GetFileAttributesA((bundled + "\\HandlerDLL.dll").c_str()) != INVALID_FILE_ATTRIBUTES) {
            options.directory = bundled;
        }
    }
#ifdef _WIN32
    return run_host(options);
#else
    std::fprintf(stderr,
                 "cv10-offload-host is a Windows x64 program: it loads the OEM HandlerDLL.dll.\n"
                 "Use 'make test' on this platform to run the portable protocol/pose tests.\n");
    return 1;
#endif
}
