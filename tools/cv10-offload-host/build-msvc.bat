@echo off
rem SPDX-License-Identifier: MIT
rem Build from an x64 Native Tools Command Prompt for VS 2022.
setlocal
if not exist build mkdir build
cl /nologo /std:c++17 /EHsc /O2 /W4 /D_WIN32_WINNT=0x0A00 /I src ^
   src\main.cpp src\net.cpp src\vendor_tracker.cpp ^
   /Fe:build\cv10-offload-host.exe /Fo:build\ ws2_32.lib
if errorlevel 1 exit /b 1
echo built build\cv10-offload-host.exe
endlocal
