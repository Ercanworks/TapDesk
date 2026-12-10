@echo off
rem TapDesk PC ajanini yonetici olarak baslatir (yonetici olarak acilan oyunlar tuslari ancak boyle alir).
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
cd /d "%~dp0"
rem Sifreyi degistir. Diger secenekler: --fps 60 --bitrate 20 --ekran 0 --adres 0.0.0.0:47800
set "EXE=%~dp0tapdesk-host.exe"
if not exist "%EXE%" set "EXE=%~dp0host\target\release\tapdesk-host.exe"
"%EXE%" --sifre DEGISTIR
pause
