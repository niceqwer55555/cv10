// SPDX-License-Identifier: MIT
// Portable self-test for the wire format, grip transform and velocity estimator.
// Runs on Linux/CI without the OEM DLLs:  make test
#include "pose_math.h"
#include "protocol.h"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

using namespace cv10off;

namespace {

constexpr float kPi = 3.14159265358979f;
int failures = 0;

void check(bool condition, const char *what)
{
    std::printf("%s %s\n", condition ? "[ok]  " : "[FAIL]", what);
    if (!condition) failures++;
}

bool near(float a, float b, float epsilon = 1e-4f)
{
    return std::fabs(a - b) <= epsilon;
}

} // namespace

int main()
{
    // Wire sizes must match Cv10KitRawStreamer.java.
    check(sizeof(UdpHeader) == 16, "udp header is 16 bytes");
    check(sizeof(WireHandImu) == 40, "imu payload is 40 bytes");
    check(sizeof(WireFrameHeader) == 76, "frame header is 76 bytes");
    check(kFramePayloadBytes == 614476, "stereo frame payload is 614476 bytes");
    check(sizeof(TcpHeader) == 12, "tcp header is 12 bytes");
    check(sizeof(WirePublishedPoses) == 88, "published pose packet is 88 bytes");

    // A HELLO datagram parses, a truncated one does not.
    std::vector<uint8_t> datagram(sizeof(UdpHeader) + 4, 0);
    UdpHeader header{kMagic, kVersion, kUdpHello, 4, 0x12345678u, 0};
    std::memcpy(datagram.data(), &header, sizeof(header));
    UdpHeader parsed{};
    std::memcpy(&parsed, datagram.data(), sizeof(parsed));
    check(header_ok(parsed, datagram.size()), "valid hello accepted");
    check(!header_ok(parsed, sizeof(UdpHeader)), "truncated hello rejected");
    parsed.magic = 0;
    check(!header_ok(parsed, datagram.size()), "bad magic rejected");

    // Identity orientation: grip offset is (x, y, z) with x mirrored for the right hand.
    const Vec3 zero{};
    const Quat identity{};
    const HandPoseOutput left = make_grip_pose(false, 123, zero, identity, 0);
    const HandPoseOutput right = make_grip_pose(true, 123, zero, identity, 0);
    check(near(left.position.x, kGripOffsetX) && near(left.position.y, kGripOffsetY) &&
              near(left.position.z, kGripOffsetZ),
          "left grip offset");
    check(near(right.position.x, -kGripOffsetX) && near(right.position.y, kGripOffsetY) &&
              near(right.position.z, kGripOffsetZ),
          "right grip offset");
    const float half = kGripPitch * 0.5f;
    check(near(left.orientation.x, std::sin(half)) && near(left.orientation.y, 0) &&
              near(left.orientation.z, 0) && near(left.orientation.w, std::cos(half)),
          "grip quaternion is ring * pitch");
    check(make_grip_pose(false, 0, zero, identity, 255).valid == 0, "state 255 is invalid");
    check(make_grip_pose(false, 0, zero, identity, 0).valid == 1, "state 0 is valid");

    // Yaw the ring by 90 degrees: the forward offset must move to +X.
    const Quat yaw = quat_axis_angle(0, 1, 0, kPi * 0.5f);
    const HandPoseOutput turned = make_grip_pose(false, 0, zero, yaw, 0);
    check(near(turned.position.x, kGripOffsetZ, 1e-3f) && near(turned.position.z, -kGripOffsetX, 1e-3f),
          "grip offset rotates with the ring");

    // quat_mul/q_normalize sanity.
    const Quat half_turn = quat_axis_angle(0, 0, 1, kPi);
    const Vec3 rotated = quat_rotate(half_turn, Vec3{1, 0, 0});
    check(near(rotated.x, -1, 1e-3f) && near(rotated.y, 0, 1e-3f), "180 deg rotation flips X");

    // Velocity estimator: 1 m in 1 s.
    VelocityEstimator estimator;
    Vec3 linear, angular;
    estimator.update(Vec3{0, 0, 0}, identity, 0, linear, angular);
    estimator.update(Vec3{1, 0, 0}, identity, 1'000'000'000ull, linear, angular);
    check(near(linear.x, 1.0f, 1e-3f), "linear velocity 1 m/s");

    std::printf("%s (%d failure(s))\n", failures == 0 ? "PASS" : "FAIL", failures);
    return failures == 0 ? 0 : 1;
}
