#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Phone-side transport simulator for cv10-offload-host.

Useful without the glasses: it exercises the exact UDP/TCP wire format the Android
streamer uses, so you can verify the host's sockets, frame assembly and logging on
Windows. It does NOT produce real hand poses (images are synthetic), so the OEM module
will report invalid hands and ALVR will keep the phone's poses.

    python phone_sim.py --host 192.168.1.50 --config hand-config.bin
"""
import argparse
import socket
import struct
import sys
import time

MAGIC = 0x4F364356
VERSION = 1
UDP_HELLO, UDP_HELLO_ACK, UDP_HAND_IMU, UDP_BYE = 1, 2, 3, 4
TCP_CONFIG, TCP_FRAME, TCP_BYE = 1, 2, 3
HEADER = struct.Struct("<IBBHII")
TCP_HEADER = struct.Struct("<IBBHI")
IMU = struct.Struct("<BB3xQ6fI")
IMU_BYTES = IMU.size
WIDTH, HEIGHT = 640, 480
HEAD_POSE = bytes(0x38)
CAMERA = (bytes(range(256)) * (WIDTH * HEIGHT // 256 + 1))[: WIDTH * HEIGHT]


def udp_packet(kind, session, payload):
    return HEADER.pack(MAGIC, VERSION, kind, len(payload), session, 0) + payload


def tcp_message(kind, payload):
    return TCP_HEADER.pack(MAGIC, VERSION, kind, 0, len(payload)) + payload


def frame_payload(index, a_frame=True):
    header = struct.pack("<QIIB3x", int(time.monotonic_ns()), index, 2000, 1 if a_frame else 0)
    return header + HEAD_POSE + CAMERA + CAMERA


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", required=True)
    parser.add_argument("--port", type=int, default=41940)
    parser.add_argument("--config", help="7224-byte hand config; omit to only test IMU/frames")
    parser.add_argument("--frames", type=int, default=30)
    parser.add_argument("--duration", type=float, default=0.0, help="0 = until Ctrl+C")
    args = parser.parse_args()

    session = int(time.time()) & 0xFFFFFFFF
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    tcp = None
    config = b""
    if args.config:
        with open(args.config, "rb") as handle:
            config = handle.read()
        if len(config) != 0x1C38:
            sys.exit(f"config must be 7224 bytes, got {len(config)}")
        tcp = socket.create_connection((args.host, args.port + 1), timeout=3)
        tcp.sendall(tcp_message(TCP_CONFIG, config))
        print(f"sent {len(config)}-byte config over tcp/{args.port + 1}")
    elif args.frames:
        print("no --config: the host will wait for the hand module; frames are still accepted")

    start = time.monotonic()
    next_hello = 0.0
    next_imu = 0.0
    next_frame = 0.0
    sent_frames = 0
    try:
        while True:
            now = time.monotonic()
            if args.duration and now - start > args.duration:
                break
            if now >= next_hello:
                udp.sendto(udp_packet(UDP_HELLO, session, b"\x01\x00\x00\x00"), (args.host, args.port))
                next_hello = now + 0.5
            if now >= next_imu:
                for right in (0, 1):
                    phi = now * 3.0 + right
                    payload = IMU.pack(
                        1, right, int(now * 1e9),
                        0.0, 0.0, 9.8,
                        0.2 * phi, 0.0, 0.0,
                        0,
                    )
                    udp.sendto(udp_packet(UDP_HAND_IMU, session, payload), (args.host, args.port))
                next_imu = now + 0.0025  # 400 Hz per hand
            if tcp is not None and now >= next_frame and sent_frames < args.frames:
                tcp.sendall(tcp_message(TCP_FRAME, frame_payload(sent_frames)))
                sent_frames += 1
                next_frame = now + 1 / 15
                print(f"frame {sent_frames}/{args.frames}", end="\r")
            time.sleep(0.001)
    except KeyboardInterrupt:
        pass
    finally:
        try:
            if tcp is not None:
                tcp.sendall(tcp_message(TCP_BYE, b""))
                tcp.close()
            udp.sendto(udp_packet(UDP_BYE, session, b""), (args.host, args.port))
        except OSError:
            pass
        udp.close()
        print(f"\nsent {sent_frames} frames, {args.frames} requested")


if __name__ == "__main__":
    main()
