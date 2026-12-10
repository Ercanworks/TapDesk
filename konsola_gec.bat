@echo off
rem Run this while connected with Remote Desktop (RDP): it moves the session to the physical console and closes RDP,
rem so TapDesk can capture the screen and send input. The screen stays unlocked.
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
for /f "tokens=3" %%s in ('query user %USERNAME% ^| findstr /b ">"') do tscon %%s /dest:console
