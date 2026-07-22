@echo off
setlocal

set "NSSM=%~dp0nssm.exe"

"%NSSM%" stop 1CExporter >nul 2>&1
"%NSSM%" remove 1CExporter confirm
if errorlevel 1 (
    echo ERROR: Failed to remove service 1CExporter
    exit /b 1
)

echo Service 1CExporter removed successfully
