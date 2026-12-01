# Builds usbres.c for the E01 head unit (arm64 and arm, Android 5.1 = API 22, PIE required) with the NDK clang.
# Usage:  powershell -ExecutionPolicy Bypass -File tools\usbres\build.ps1 [-Ndk <path>]
# Output: app\src\main\assets\e01-usb\usbres-arm64, usbres-arm  (shipped in the APK, extracted on demand, run as root).
param(
    [string]$Ndk = "$env:USERPROFILE\..\..\WeChatProjects\miniprogram-7\android-sdk\ndk\28.2.13676358",
    [string]$Sdk = "c:\Users\Bruno\WeChatProjects\miniprogram-7\android-sdk\ndk\28.2.13676358"
)
$ErrorActionPreference = 'Stop'
$ndkDir = if (Test-Path $Ndk) { $Ndk } else { $Sdk }
if (-not (Test-Path $ndkDir)) {
    $ndkDir = (Get-ChildItem -Path (Join-Path $PSScriptRoot '..\..\..\android-sdk\ndk') -Directory | Select-Object -First 1).FullName
}
$clang = Join-Path $ndkDir 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
if (-not (Test-Path $clang)) { throw "clang not found under $ndkDir" }
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$src = Join-Path $here 'usbres.c'
$out = Join-Path $here '..\..\app\src\main\assets\e01-usb'
New-Item -ItemType Directory -Force -Path $out | Out-Null
$targets = @(
    @{ triple = 'aarch64-linux-android21'; name = 'usbres-arm64' },
    @{ triple = 'armv7a-linux-androideabi21'; name = 'usbres-arm' }
)
foreach ($t in $targets) {
    $exe = Join-Path $out $t.name
    & $clang --target=$($t.triple) -O2 -fPIE -pie -s -Wall -Wextra -o $exe $src
    if ($LASTEXITCODE -ne 0) { throw "build failed for $($t.triple)" }
    $len = (Get-Item $exe).Length
    Write-Host ("{0}: {1} bytes" -f $t.name, $len)
}
