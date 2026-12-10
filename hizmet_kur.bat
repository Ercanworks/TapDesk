@echo off
rem TapDesk ajanini SYSTEM hizmeti olarak kurar. Boylece Kullanici Hesabi Denetimi penceresine ve
rem kilit ekranina da tiklanabilir, ajan bilgisayar acilinca kendiliginden baslar.
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
cd /d "%~dp0"
set "EXE=%~dp0tapdesk-host.exe"
if not exist "%EXE%" set "EXE=%~dp0host\target\release\tapdesk-host.exe"
set "FF="
for /f "delims=" %%i in ('where ffmpeg 2^>nul') do if not defined FF set "FF=%%i"
if not defined FF (echo ffmpeg bulunamadi. & pause & exit /b 1)
rem Telefona yazilacak adres: PC'nin Tailscale IP'si.
set "TS="
for /f "delims=" %%i in ('where tailscale 2^>nul') do if not defined TS set "TS=%%i"
if not defined TS if exist "%ProgramFiles%\Tailscale\tailscale.exe" set "TS=%ProgramFiles%\Tailscale\tailscale.exe"
set "IP="
if defined TS for /f "delims=" %%i in ('call "%TS%" ip -4 2^>nul') do if not defined IP set "IP=%%i"
echo.
if defined IP echo Telefonda girilecek adres: %IP%   port: 47800
if not defined IP echo Tailscale IP'si alinamadi. Telefonda PC'nin yerel IP adresini gir. Port: 47800
echo.
set /p "SIFRE=Telefonda girilecek sifre (bosluk ve tirnak olmadan): "
if "%SIFRE%"=="" (echo Sifre bos olamaz. & pause & exit /b 1)
sc stop TapDesk >nul 2>&1
sc delete TapDesk >nul 2>&1
timeout /t 2 /nobreak >nul
sc create TapDesk binPath= "\"%EXE%\" --hizmet --sifre %SIFRE% --ffmpeg \"%FF%\"" start= auto DisplayName= "TapDesk"
sc description TapDesk "Telefondan uzak masaustu ajani"
sc failure TapDesk reset= 60 actions= restart/5000/restart/5000/restart/5000
sc start TapDesk
echo.
if defined IP echo Telefonda adres: %IP%   port: 47800
echo Gunluk: %ProgramData%\TapDesk\tapdesk.log
pause
