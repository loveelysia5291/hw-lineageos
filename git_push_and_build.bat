@echo off
setlocal EnableDelayedExpansion
title Schumann LineageOS 24 - Git Direct Push and Cloud Firmware Build (No Token)

set "PATH=C:\Program Files\Git\cmd;%LOCALAPPDATA%\Programs\gh\bin;%PATH%"
cd /d "%~dp0"

echo ==================================================================
echo   Huawei MediaPad M6 (SCM-W09) LineageOS 24 Git Direct Push Tool
echo   Uses official Git.exe + GitHub Browser Login (NO Token needed!)
echo ==================================================================
echo.

REM 1. Browser OAuth login if not already signed in (requests repo + workflow permissions via browser)
gh auth status >nul 2>&1
if errorlevel 1 (
    echo [Step 1/4] Opening browser to sign in and authorize Git / GitHub Actions...
    gh auth login --hostname github.com --git-protocol https --web --scopes "repo,workflow"
    if errorlevel 1 (
        echo ERROR: GitHub browser login was cancelled or failed.
        pause
        exit /b 1
    )
) else (
    echo [Step 1/4] Already signed in to GitHub. Ensuring workflow permission...
    gh auth refresh --hostname github.com --scopes "repo,workflow"
)
gh auth setup-git --hostname github.com >nul 2>&1

REM 2. Create GitHub repository automatically or push to existing origin
git remote get-url origin >nul 2>&1
if errorlevel 1 (
    echo.
    set "REPO_NAME=hw-lineageos"
    set /p "USER_REPO=Enter new or existing GitHub repo name [default: hw-lineageos]: "
    if not "!USER_REPO!"=="" set "REPO_NAME=!USER_REPO!"

    echo [Step 2/4] Creating repository "!REPO_NAME!" and pushing via git.exe...
    gh repo create "!REPO_NAME!" --private --source=. --remote=origin --push
    if errorlevel 1 (
        echo [info] Repo may already exist; linking origin and pushing with git push...
        for /f "delims=" %%U in ('gh api user --jq .login') do set "GH_USER=%%U"
        git remote remove origin >nul 2>&1
        git remote add origin "https://github.com/!GH_USER!/!REPO_NAME!.git"
        git push -u origin main --force
        if errorlevel 1 (
            echo ERROR: git push failed.
            pause
            exit /b 1
        )
    )
) else (
    echo [Step 2/4] Pushing latest commit directly via git.exe...
    git push -u origin main
    if errorlevel 1 (
        echo ERROR: git push failed.
        pause
        exit /b 1
    )
)

REM 3. Ask for original ROM .zip local path or download URL
echo.
echo [Step 3/4] Provide your original lineage-24.0-20261206-RELEASE-schumann.zip:
echo   - Drag and drop the local .zip file into this window, OR
echo   - Paste its Google Drive / SourceForge / direct download URL
set /p "ROM_INPUT=ROM path or URL: "
set "ROM_INPUT=!ROM_INPUT:"=!"

if "!ROM_INPUT!"=="" (
    echo ERROR: No ROM path or URL entered.
    pause
    exit /b 1
)

if exist "!ROM_INPUT!" (
    echo Uploading local ROM file to GitHub Release 'v0-base-rom' on your repo...
    gh release delete v0-base-rom --yes >nul 2>&1
    gh release create v0-base-rom "!ROM_INPUT!" --title "Base ROM Input" --notes "Original ROM input for automated cloud build" --prerelease
    if errorlevel 1 (
        echo ERROR: Failed to upload local ROM file to GitHub Release.
        pause
        exit /b 1
    )
    echo [Step 4/4] Starting GitHub Actions cloud firmware build...
    gh workflow run build_schumann_kernel.yml -f publish_release=true
) else (
    echo [Step 4/4] Starting GitHub Actions cloud firmware build from URL...
    gh workflow run build_schumann_kernel.yml -f "rom_or_kernel_url=!ROM_INPUT!" -f publish_release=true
)

for /f "delims=" %%R in ('gh repo view --json url --jq .url') do set "REPO_URL=%%R"
echo.
echo ==================================================================
echo SUCCESS! Pushed via Git and triggered cloud firmware compilation!
echo   Live build progress: !REPO_URL!/actions
echo   Download finished FIXED .zip (~10-15 min): !REPO_URL!/releases
echo ==================================================================
echo.
pause
