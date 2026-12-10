@echo off
rem Stops and removes the TapDesk service.
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
sc stop TapDesk
timeout /t 2 /nobreak >nul
sc delete TapDesk
pause
