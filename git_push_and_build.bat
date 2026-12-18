@echo off
setlocal
title Schumann LineageOS 24 - Git Push and Cloud Build
set "PATH=%LOCALAPPDATA%\Programs\Git\cmd;C:\Program Files\Git\cmd;%LOCALAPPDATA%\Programs\gh\bin;C:\Program Files\GitHub CLI;%PATH%"
cd /d "%~dp0"

where py.exe >nul 2>&1
if errorlevel 1 goto :use_python
py "%~dp006_build_automation\git_push_and_build.py" %*
set "EXIT_CODE=%ERRORLEVEL%"
goto :done

:use_python
python "%~dp006_build_automation\git_push_and_build.py" %*
set "EXIT_CODE=%ERRORLEVEL%"

:done
echo.
if not "%1"=="--dry-run" pause
exit /b %EXIT_CODE%
