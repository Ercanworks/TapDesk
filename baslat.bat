@echo off
rem Runs the TapDesk agent as administrator (games started as administrator only accept input from elevated processes).
rem Not needed when the TapDesk service is installed (hizmet_kur.bat).
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
cd /d "%~dp0"
rem Replace DEGISTIR with your password. Other options: --fps 60 --bitrate 20 --ekran 0 --adres 0.0.0.0:47800
set "EXE=%~dp0tapdesk-host.exe"
if not exist "%EXE%" set "EXE=%~dp0host\target\release\tapdesk-host.exe"
"%EXE%" --sifre DEGISTIR
pause
