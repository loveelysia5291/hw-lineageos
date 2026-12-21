# Build libswdap_quad.so (aarch64, Android 10+/API 29) with the local Android NDK.
# Usage:  powershell -ExecutionPolicy Bypass -File build_swdap_quad.ps1
$ErrorActionPreference = 'Stop'

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$ndkRoots = @(
    "$env:LOCALAPPDATA\Android\ndk",
    "$env:LOCALAPPDATA\Android\Sdk\ndk",
    "$env:ANDROID_NDK_HOME",
    "$env:ANDROID_NDK_ROOT"
) | Where-Object { $_ -and (Test-Path $_) }

$cc = $null
foreach ($root in $ndkRoots) {
    $candidates = Get-ChildItem $root -Recurse -Filter 'aarch64-linux-android29-clang.cmd' -ErrorAction SilentlyContinue |
        Sort-Object FullName -Descending
    if ($candidates) {
        $cc = $candidates[0].FullName
        break
    }
}
if (-not $cc) {
    throw 'aarch64-linux-android29-clang.cmd not found; install an Android NDK or set ANDROID_NDK_HOME.'
}

$out = Join-Path $here 'libswdap_quad.so'
& $cc -O2 -fPIC -shared -Wall -Wextra -Wno-unused-parameter `
    -o $out (Join-Path $here 'libswdap_quad.c') -llog -ldl
if ($LASTEXITCODE -ne 0) {
    throw "Compilation failed (exit $LASTEXITCODE)"
}
Get-Item $out | Select-Object FullName, Length, LastWriteTime