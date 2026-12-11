@echo off
chcp 65001 >nul
REM ============================================================
REM  Monado CV10 - 6dof-inprocess 一键启动器
REM  用法:把本文件放在解压后的服务端包根目录(与 MonadoCV10Gamepad.exe 同级)
REM        然后双击本文件即可,无需手动敲命令
REM ============================================================

cd /d "%~dp0"

REM 关键:必须设置这个变量,6DoF 卸载才会启用(双击 exe 不会自动带)
set ALVR_CV10_OFFLOAD=1

REM 可选:如需改端口或 DLL 目录,去掉下面两行前面的 REM
REM set ALVR_CV10_OFFLOAD_PORT=41940
REM set ALVR_CV10_OFFLOAD_DIR=%~dp0alvr_streamer_windows\vendor\win64

echo 正在启动 ALVR Dashboard(已启用 CV10 6DoF 卸载)...
echo 端口: UDP 41940 / TCP 41941
echo.

start "" "%~dp0alvr_streamer_windows\ALVR Dashboard.exe"

echo Dashboard 已启动。成功标志(server 日志):
echo   CV10 offload: OEM hand module loaded
echo   CV10 offload: phone connected
echo   CV10 offload: frame channel connected
echo.
pause
