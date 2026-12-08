@echo off
setlocal
cd /d "%~dp0"
where gradle >nul 2>nul
if errorlevel 1 (
  echo Install Gradle 8.9, JDK 17 and Android SDK 35 first, or use GitHub Actions.
  exit /b 1
)
call gradle --no-daemon :app:assembleDebug :app:lintDebug
if errorlevel 1 exit /b 1
if not exist output mkdir output
copy /Y app\build\outputs\apk\debug\app-debug.apk output\FreeWalkie-v1.2-debug.apk
if errorlevel 1 exit /b 1
echo APK: %CD%\output\FreeWalkie-v1.2-debug.apk
