@echo off
setlocal
chcp 65001 >nul
set PYTHONUTF8=1
set SCRIPT_DIR=%~dp0
powershell -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT_DIR%start_companion.ps1" %*
endlocal
