@echo off
rem TapDesk hizmetini durdurup kaldirir.
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
sc stop TapDesk
timeout /t 2 /nobreak >nul
sc delete TapDesk
pause
