@echo off
rem Installs the TapDesk agent as a SYSTEM service: it starts with Windows and can click UAC prompts.
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
cd /d "%~dp0"

rem Messages in Turkish when the Windows display language is Turkish, otherwise in English.
set "LANG2="
for /f %%L in ('powershell -NoProfile -Command "(Get-UICulture).TwoLetterISOLanguageName"') do set "LANG2=%%L"
if /i "%LANG2%"=="tr" (
  set "M_FFMPEG=ffmpeg bulunamadi. ffmpeg kurup PATH'e ekleyin."
  set "M_ADDRESS=Telefonda girilecek adres:"
  set "M_NO_IP=Tailscale IP'si alinamadi. Telefonda PC'nin yerel IP adresini girin ya da Agda ara dugmesini kullanin."
  set "M_PASSWORD=Telefonda girilecek sifre - bosluk ve tirnak olmadan: "
  set "M_EMPTY=Sifre bos olamaz."
  set "M_LOG=Gunluk:"
) else (
  set "M_FFMPEG=ffmpeg was not found. Install ffmpeg and add it to PATH."
  set "M_ADDRESS=Address to enter on the phone:"
  set "M_NO_IP=Could not get the Tailscale IP. Enter the PC's LAN IP on the phone, or use Search network."
  set "M_PASSWORD=Password to enter on the phone - no spaces or quotes: "
  set "M_EMPTY=The password cannot be empty."
  set "M_LOG=Log:"
)

set "EXE=%~dp0tapdesk-host.exe"
if not exist "%EXE%" set "EXE=%~dp0host\target\release\tapdesk-host.exe"
set "FFMPEG="
for /f "delims=" %%i in ('where ffmpeg 2^>nul') do if not defined FFMPEG set "FFMPEG=%%i"
if not defined FFMPEG (echo %M_FFMPEG% & pause & exit /b 1)

rem The address for the phone: the PC's Tailscale IP.
set "TS="
for /f "delims=" %%i in ('where tailscale 2^>nul') do if not defined TS set "TS=%%i"
if not defined TS if exist "%ProgramFiles%\Tailscale\tailscale.exe" set "TS=%ProgramFiles%\Tailscale\tailscale.exe"
set "IP="
if defined TS for /f "delims=" %%i in ('call "%TS%" ip -4 2^>nul') do if not defined IP set "IP=%%i"
echo.
if defined IP echo %M_ADDRESS% %IP%   port: 47800
if not defined IP echo %M_NO_IP%
echo.
set /p "PASSWORD=%M_PASSWORD%"
if "%PASSWORD%"=="" (echo %M_EMPTY% & pause & exit /b 1)

sc stop TapDesk >nul 2>&1
sc delete TapDesk >nul 2>&1
timeout /t 2 /nobreak >nul
sc create TapDesk binPath= "\"%EXE%\" --service --password %PASSWORD% --ffmpeg \"%FFMPEG%\"" start= auto DisplayName= "TapDesk"
sc description TapDesk "TapDesk remote desktop agent"
sc failure TapDesk reset= 60 actions= restart/5000/restart/5000/restart/5000

rem Firewall: allow the agent on private networks (Tailscale), and from the local subnet on public networks
rem (so "Search network" and direct LAN connections work even when the home network is marked public).
powershell -NoProfile -Command "Remove-NetFirewallRule -DisplayName 'TapDesk','TapDesk (LAN)' -ErrorAction SilentlyContinue; New-NetFirewallRule -DisplayName 'TapDesk' -Direction Inbound -Program '%EXE%' -Action Allow -Profile Private | Out-Null; New-NetFirewallRule -DisplayName 'TapDesk (LAN)' -Direction Inbound -Program '%EXE%' -Action Allow -Profile Public -RemoteAddress LocalSubnet | Out-Null"

sc start TapDesk
echo.
if defined IP echo %M_ADDRESS% %IP%   port: 47800
echo %M_LOG% %ProgramData%\TapDesk\tapdesk.log
pause
