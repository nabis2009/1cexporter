@echo off
setlocal

:: Navigate to app directory (where nssm.exe and launcher live)
cd /d "%~dp0"

:: Determine paths
set "NSSM=%~dp0nssm.exe"
set "APP_EXE=%~dp0..\1cexporter.exe"
set "APP_DIR=%~dp0.."

:: Stop existing service if running
"%NSSM%" stop 1CExporter >nul 2>&1
"%NSSM%" remove 1CExporter confirm >nul 2>&1

:: Install service
"%NSSM%" install 1CExporter "%APP_EXE%"
if errorlevel 1 (
    echo ERROR: Failed to install service 1CExporter
    exit /b 1
)

:: Configure service
"%NSSM%" set 1CExporter DisplayName "1C Enterprise Event Log Exporter"
"%NSSM%" set 1CExporter Description "Exports 1C:Enterprise event logs to ClickHouse, Elasticsearch and other backends"
"%NSSM%" set 1CExporter Start SERVICE_AUTO_START
"%NSSM%" set 1CExporter AppDirectory "%APP_DIR%"

:: Server port (default: 8080). Uncomment to change:
:: "%NSSM%" set 1CExporter AppEnvironmentExtra SERVER_PORT=8080

:: SIMD-оптимизация парсера (Vector API, ~30% быстрее) уже включена в jpackage-лаунчере.
:: Если задаёте вручную через JAVA_TOOL_OPTIONS на Java 25+, обязательна форма с '=':
:: "%NSSM%" set 1CExporter AppEnvironmentExtra "JAVA_TOOL_OPTIONS=--add-modules=jdk.incubator.vector"

:: Configure log rotation
set "LOG_DIR=C:\ProgramData\1cexporter\logs"
if not exist "%LOG_DIR%" mkdir "%LOG_DIR%"
"%NSSM%" set 1CExporter AppStdout "%LOG_DIR%\service-stdout.log"
"%NSSM%" set 1CExporter AppStderr "%LOG_DIR%\service-stderr.log"
"%NSSM%" set 1CExporter AppRotateFiles 1
"%NSSM%" set 1CExporter AppRotateBytes 10485760

:: Start service
"%NSSM%" start 1CExporter

echo Service 1CExporter installed and started successfully
