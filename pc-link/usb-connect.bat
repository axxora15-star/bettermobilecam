@echo off
REM For the plain .html version: forwards the phone's PC-link port through the USB cable.
REM Needs "adb" (Android platform-tools) in PATH, or put adb.exe next to this file.
set PORT=8765
if exist "%~dp0adb.exe" (set ADB="%~dp0adb.exe") else (set ADB=adb)
%ADB% start-server
%ADB% forward tcp:%PORT% tcp:%PORT%
if errorlevel 1 (
  echo.
  echo Could not forward the port. Check: USB cable, USB debugging ON, and "Allow USB debugging" accepted on the phone.
) else (
  echo.
  echo Done. Open astrocam-pc-link.html, type the PIN shown in the phone app and press Connect.
)
pause
