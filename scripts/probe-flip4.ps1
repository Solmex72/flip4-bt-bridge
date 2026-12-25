param(
    [string]$AdbPath = (Join-Path $PSScriptRoot "..\..\tcl-flip-4\adb.exe"),
    [string]$Serial = ""
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path $AdbPath)) { $AdbPath = "adb" }

function Invoke-Adb([string[]]$AdbArgs) {
    $all = @()
    if ($Serial) { $all += @("-s", $Serial) }
    $all += $AdbArgs
    & $AdbPath @all
}

Write-Host "=== Devices ==="
& $AdbPath devices -l

Write-Host "`n=== Switching to adb root ==="
Invoke-Adb @("root")
Start-Sleep -Seconds 2

Write-Host "`n=== Identity & SELinux ==="
Invoke-Adb @("shell", "id; getenforce; getprop ro.build.fingerprint; getprop ro.debuggable")

Write-Host "`n=== Tethering & Bluetooth Status ==="
Invoke-Adb @("shell", "settings get global tether_dun_required; cmd tethering status 2>&1 || true")

Write-Host "`n=== Audio Cards & tinymix (for call audio routing verification) ==="
Invoke-Adb @("shell", "cat /proc/asound/cards 2>/dev/null; which tinymix tinycap tinyplay 2>/dev/null; tinymix 2>/dev/null | head -n 40 || true")
