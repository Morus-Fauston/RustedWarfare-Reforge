@echo off
setlocal
chcp 65001 >nul

set "SCRIPT_DIR=%~dp0"
for %%I in ("%SCRIPT_DIR%..\..") do set "TARGET_REPO=%%~fI"

set "FORCE_PUBLIC=0"
set "MANUAL_ORIG=0"
call :scan_args %*

set "ORIG_DIR="
if "%FORCE_PUBLIC%"=="0" if "%MANUAL_ORIG%"=="0" (
  if defined REFORGE_ORIGINAL_ASSETS call :try_dir "%REFORGE_ORIGINAL_ASSETS%"
  call :try_dir "%ProgramFiles(x86)%\Steam\steamapps\common\Rusted Warfare"
  call :try_dir "%ProgramFiles%\Steam\steamapps\common\Rusted Warfare"
  call :try_dir "D:\SteamLibrary\steamapps\common\Rusted Warfare"
  call :try_dir "E:\SteamLibrary\steamapps\common\Rusted Warfare"
)

echo [RustedWarfare-Reforge] Repo: %TARGET_REPO%
if "%FORCE_PUBLIC%"=="1" (
  echo [RustedWarfare-Reforge] Android build mode: public self-owned distribution APK
  python -B "%SCRIPT_DIR%package_android_apk.py" --repo "%TARGET_REPO%" %*
) else if "%MANUAL_ORIG%"=="1" (
  echo [RustedWarfare-Reforge] Android build mode: private original-assets APK - manual --original-assets
  python -B "%SCRIPT_DIR%package_android_apk.py" --repo "%TARGET_REPO%" %*
) else if defined ORIG_DIR (
  echo [RustedWarfare-Reforge] Android build mode: private original-assets APK - detected automatically
  python -B "%SCRIPT_DIR%package_android_apk.py" --repo "%TARGET_REPO%" --original-assets "%ORIG_DIR%" %*
) else (
  echo [RustedWarfare-Reforge] Android build mode: public self-owned distribution APK
  python -B "%SCRIPT_DIR%package_android_apk.py" --repo "%TARGET_REPO%" %*
)
set "EXIT_CODE=%ERRORLEVEL%"
if not "%EXIT_CODE%"=="0" (
  echo [FAILED] Android APK build failed, exit code: %EXIT_CODE%
  pause
)
endlocal
exit /b %EXIT_CODE%

:scan_args
if "%~1"=="" goto :eof
set "ARG_CUR=%~1"
if /I "%ARG_CUR%"=="--public" set "FORCE_PUBLIC=1"
if /I "%ARG_CUR%"=="--original-assets" set "MANUAL_ORIG=1"
if /I "%ARG_CUR:~0,18%"=="--original-assets=" set "MANUAL_ORIG=1"
shift
goto :scan_args

:try_dir
if defined ORIG_DIR goto :eof
if exist "%~1\game-lib.jar" set "ORIG_DIR=%~1"
goto :eof
