@echo off
rem Installs the TapDesk agent as a SYSTEM service: it starts with Windows and can click UAC prompts.
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
cd /d "%~dp0"

rem Messages in Turkish when the Windows display language is Turkish, otherwise in English.
set "DIL="
for /f %%L in ('powershell -NoProfile -Command "(Get-UICulture).TwoLetterISOLanguageName"') do set "DIL=%%L"
if /i "%DIL%"=="tr" (
  set "M_FF=ffmpeg bulunamadi. ffmpeg kurup PATH'e ekleyin."
  set "M_ADRES=Telefonda girilecek adres:"
  set "M_YOK=Tailscale IP'si alinamadi. Telefonda PC'nin yerel IP adresini girin ya da Agda ara dugmesini kullanin."
  set "M_SIFRE=Telefonda girilecek sifre - bosluk ve tirnak olmadan: "
  set "M_BOS=Sifre bos olamaz."
  set "M_GUNLUK=Gunluk:"
) else (
  set "M_FF=ffmpeg was not found. Install ffmpeg and add it to PATH."
  set "M_ADRES=Address to enter on the phone:"
  set "M_YOK=Could not get the Tailscale IP. Enter the PC's LAN IP on the phone, or use Search network."
  set "M_SIFRE=Password to enter on the phone - no spaces or quotes: "
  set "M_BOS=The password cannot be empty."
  set "M_GUNLUK=Log:"
)

set "EXE=%~dp0tapdesk-host.exe"
if not exist "%EXE%" set "EXE=%~dp0host\target\release\tapdesk-host.exe"
set "FF="
for /f "delims=" %%i in ('where ffmpeg 2^>nul') do if not defined FF set "FF=%%i"
if not defined FF (echo %M_FF% & pause & exit /b 1)

rem The address for the phone: the PC's Tailscale IP.
set "TS="
for /f "delims=" %%i in ('where tailscale 2^>nul') do if not defined TS set "TS=%%i"
if not defined TS if exist "%ProgramFiles%\Tailscale\tailscale.exe" set "TS=%ProgramFiles%\Tailscale\tailscale.exe"
set "IP="
if defined TS for /f "delims=" %%i in ('call "%TS%" ip -4 2^>nul') do if not defined IP set "IP=%%i"
echo.
if defined IP echo %M_ADRES% %IP%   port: 47800
if not defined IP echo %M_YOK%
echo.
set /p "SIFRE=%M_SIFRE%"
if "%SIFRE%"=="" (echo %M_BOS% & pause & exit /b 1)

sc stop TapDesk >nul 2>&1
sc delete TapDesk >nul 2>&1
timeout /t 2 /nobreak >nul
sc create TapDesk binPath= "\"%EXE%\" --hizmet --sifre %SIFRE% --ffmpeg \"%FF%\"" start= auto DisplayName= "TapDesk"
sc description TapDesk "TapDesk remote desktop agent"
sc failure TapDesk reset= 60 actions= restart/5000/restart/5000/restart/5000
sc start TapDesk
echo.
if defined IP echo %M_ADRES% %IP%   port: 47800
echo %M_GUNLUK% %ProgramData%\TapDesk\tapdesk.log
pause
