@echo off
setlocal
chcp 65001 >nul

set "SCRIPT_DIR=%~dp0"
for %%I in ("%SCRIPT_DIR%..\..") do set "MAIN_REPO=%%~fI"
set "TARGET_REPO=%MAIN_REPO%"

set "FORCE_PUBLIC=0"
set "EXTRA_ARGS="
:parse_args
if "%~1"=="" goto :after_args
if /I "%~1"=="--public" (
  set "FORCE_PUBLIC=1"
  shift
  goto :parse_args
)
set "EXTRA_ARGS=%EXTRA_ARGS% %1"
shift
goto :parse_args

:after_args
set "ORIG_ARG="
if "%FORCE_PUBLIC%"=="0" (
  if defined REFORGE_ORIGINAL_ASSETS call :try_dir "%REFORGE_ORIGINAL_ASSETS%"
  call :try_dir "%ProgramFiles(x86)%\Steam\steamapps\common\Rusted Warfare"
  call :try_dir "%ProgramFiles%\Steam\steamapps\common\Rusted Warfare"
  call :try_dir "D:\SteamLibrary\steamapps\common\Rusted Warfare"
  call :try_dir "E:\SteamLibrary\steamapps\common\Rusted Warfare"
)

echo [RustedWarfare-Reforge] Repo: %TARGET_REPO%
if defined ORIG_ARG (
  echo [RustedWarfare-Reforge] Original assets: detected automatically
) else (
  echo [RustedWarfare-Reforge] Original assets: none - public placeholder portable build
)
python -B "%SCRIPT_DIR%package_portable_windows.py" --repo "%TARGET_REPO%" %ORIG_ARG% --zip --smoke-test%EXTRA_ARGS%
set EXIT_CODE=%ERRORLEVEL%
if not %EXIT_CODE%==0 (
  echo [FAILED] Portable build failed, exit code: %EXIT_CODE%
  pause
)
endlocal
exit /b %EXIT_CODE%

:try_dir
if defined ORIG_ARG goto :eof
if exist "%~1\game-lib.jar" set "ORIG_ARG=--original-assets "%~1""
goto :eof
