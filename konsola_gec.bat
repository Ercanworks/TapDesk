@echo off
rem Uzak Masaustu (RDP) ile bagliyken calistir: oturumu fiziksel ekrana (konsola) aktarir, RDP kapanir.
rem Boylece TapDesk ekrani yakalayip tus gonderebilir. Ekran kilitlenmeden kalir.
net session >nul 2>&1 || (powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath '%~f0'" & exit /b)
for /f "tokens=3" %%s in ('query user %USERNAME% ^| findstr /b ">"') do tscon %%s /dest:console
