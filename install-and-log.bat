@echo off
setlocal
rem The debug application has its own ID and installs beside release. Resolve the actual
rem universal APK from the metadata of the build just produced, never from a stale filename.
powershell.exe -NoProfile -File "%~dp0scripts\install_debug.ps1" %*
exit /b %ERRORLEVEL%
