@echo off
rem Stops and removes the TapDesk service and its firewall rules.
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
sc stop TapDesk
timeout /t 2 /nobreak >nul
sc delete TapDesk
powershell -NoProfile -Command "Remove-NetFirewallRule -DisplayName 'TapDesk','TapDesk (LAN)' -ErrorAction SilentlyContinue"
pause
