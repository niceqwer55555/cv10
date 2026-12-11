#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
# Cross-compile the Windows x64 host from Linux.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build
x86_64-w64-mingw32-g++ -std=c++17 -O2 -Wall -Wextra -D_WIN32_WINNT=0x0A00 \
    -Isrc src/main.cpp src/net.cpp src/vendor_tracker.cpp \
    -static -static-libgcc -static-libstdc++ -lws2_32 \
    -o build/cv10-offload-host.exe
echo "built build/cv10-offload-host.exe"
