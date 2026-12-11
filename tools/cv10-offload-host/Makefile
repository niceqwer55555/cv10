# SPDX-License-Identifier: MIT
# Portable tests run anywhere; the host itself needs Windows x64 + the OEM DLLs.
CXX ?= g++
CXXFLAGS ?= -std=c++17 -O2 -Wall -Wextra

test: build/host_test build/wire_test
	./build/host_test
	./build/wire_test

build/host_test: tests/host_test.cpp src/protocol.h src/pose_math.h
	@mkdir -p build
	$(CXX) $(CXXFLAGS) -Isrc tests/host_test.cpp -o $@

build/wire_test: tests/wire_test.cpp src/net.cpp src/net.h src/protocol.h
	@mkdir -p build
	$(CXX) $(CXXFLAGS) -Isrc tests/wire_test.cpp src/net.cpp -o $@

# Cross-compile the Windows host from Linux (i686-w64-mingw32-g++ also works for x86,
# but the OEM DLLs shipped in the PC assistant are x86-64).
windows:
	@mkdir -p build
	x86_64-w64-mingw32-g++ -std=c++17 -O2 -D_WIN32_WINNT=0x0A00 \
		-Isrc src/main.cpp src/net.cpp src/vendor_tracker.cpp \
		-static -static-libgcc -static-libstdc++ -lws2_32 -o build/cv10-offload-host.exe

clean:
	rm -rf build
