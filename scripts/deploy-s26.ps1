param(
    [string]$AdbPath = (Join-Path $PSScriptRoot "..\..\tcl-flip-4\adb.exe"),
    [string]$Serial = "",
    [string]$DistDir = (Join-Path $PSScriptRoot "..\dist")
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path $AdbPath)) { $AdbPath = "adb" }

function Invoke-Adb([string[]]$AdbArgs) {
    $all = @()
    if ($Serial) { $all += @("-s", $Serial) }
    $all += $AdbArgs
    & $AdbPath @all
    if ($LASTEXITCODE -ne 0) { throw "adb failed: $($AdbArgs -join ' ')" }
}

$apks = @(
    "s26-link-debug.apk",
    "s26-phone-debug.apk",
    "s26-messages-debug.apk"
)

foreach ($apkName in $apks) {
    $path = Join-Path $DistDir $apkName
    if (-not (Test-Path $path)) {
        throw "Missing $path. Run .\scripts\build-apks.ps1 first."
    }
    Write-Host ">> Installing $apkName on Samsung S26+..."
    Invoke-Adb @("install", "-r", $path)
}

Write-Host ">> Whitelisting S26+ Link from battery optimization (best-effort)..."
Invoke-Adb @("shell", "dumpsys deviceidle whitelist +com.flip4bridge.s26.link 2>/dev/null || true")
Invoke-Adb @("shell", "am start -n com.flip4bridge.s26.link/.LinkDashboardActivity")
Write-Host "Done. Pair Flip 4 in Android Bluetooth Settings, then select it inside Flip4 Link."
