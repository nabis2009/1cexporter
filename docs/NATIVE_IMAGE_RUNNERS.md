# Настройка GitLab Runners для Native Image сборки

## Linux Runner

Linux-сборка выполняется через Docker (Dockerfile.native-linux), поэтому специальная настройка runner-а не требуется. Достаточно стандартного Docker executor с тегом `shared_docker`.

### Требования

- Docker 27+
- Минимум 8 GB RAM (рекомендуется 16 GB для Native Image компиляции)
- Минимум 20 GB свободного дискового пространства

## Windows Runner

Windows-сборка использует shell executor с предустановленным GraalVM и Visual Studio Build Tools.

### 1. Установка Visual Studio Build Tools

Скачать и установить [Visual Studio Build Tools](https://visualstudio.microsoft.com/visual-cpp-build-tools/) с компонентами:

- MSVC v143 (или новее) - C++ x64/x86 build tools
- Windows SDK (последняя версия)

```powershell
# Или через winget
winget install Microsoft.VisualStudio.2022.BuildTools --override "--add Microsoft.VisualStudio.Workload.VCTools --includeRecommended --quiet --wait"
```

### 2. Установка GraalVM JDK 25

```powershell
# Скачать GraalVM JDK 25
Invoke-WebRequest -Uri "https://download.oracle.com/graalvm/25/latest/graalvm-jdk-25_windows-x64_bin.zip" -OutFile graalvm.zip
Expand-Archive graalvm.zip -DestinationPath C:\graalvm
Remove-Item graalvm.zip

# Настроить переменные окружения (от имени администратора)
[System.Environment]::SetEnvironmentVariable("JAVA_HOME", "C:\graalvm\graalvm-jdk-25", "Machine")
[System.Environment]::SetEnvironmentVariable("GRAALVM_HOME", "C:\graalvm\graalvm-jdk-25", "Machine")
$path = [System.Environment]::GetEnvironmentVariable("Path", "Machine")
[System.Environment]::SetEnvironmentVariable("Path", "C:\graalvm\graalvm-jdk-25\bin;$path", "Machine")
```

### 3. Проверка native-image

```powershell
java -version
native-image --version
```

### 4. Установка Maven

```powershell
winget install Apache.Maven
# Или вручную: скачать с https://maven.apache.org/download.cgi и добавить bin/ в PATH
```

### 5. Регистрация GitLab Runner

```powershell
# Скачать gitlab-runner
Invoke-WebRequest -Uri "https://gitlab-runner-downloads.s3.amazonaws.com/latest/binaries/gitlab-runner-windows-amd64.exe" -OutFile gitlab-runner.exe

# Зарегистрировать.
# $GITLAB_URL — адрес вашего GitLab, $RUNNER_TOKEN — registration token из
# Settings -> CI/CD -> Runners целевого проекта.
.\gitlab-runner.exe register `
  --url "$GITLAB_URL" `
  --token "$RUNNER_TOKEN" `
  --executor shell `
  --shell powershell `
  --tag-list "windows,graalvm" `
  --description "Windows GraalVM Native Image Runner"

# Установить как сервис
.\gitlab-runner.exe install
.\gitlab-runner.exe start
```

### 6. Проверка работоспособности

Запустить тестовый pipeline на ветке develop (job `native-build-windows` доступен через manual trigger).

```powershell
# Локальная проверка сборки
cd C:\path\to\1cexporter

# Открыть "x64 Native Tools Command Prompt for VS 2022" или выполнить:
cmd /c '"C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" && mvn -B package -pl onec-log-cli -am -DskipTests -Pnative'

# Проверить бинарник
.\onec-log-cli\target\onec-log-cli.exe --version
.\onec-log-cli\target\onec-log-cli.exe --help
```

## Требования к ресурсам

| Параметр | Linux | Windows |
|----------|-------|---------|
| RAM | 8 GB min / 16 GB rec | 8 GB min / 16 GB rec |
| Диск | 20 GB | 30 GB (VS Build Tools) |
| Время сборки | ~5-10 мин | ~10-15 мин |
| CPU | 4+ cores | 4+ cores |
