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

$rootDaemonApk = Join-Path $DistDir "flip4-root-daemon-debug.apk"
$hostApk = Join-Path $DistDir "flip4-host-debug.apk"

if (-not (Test-Path $rootDaemonApk) -or -not (Test-Path $hostApk)) {
    throw "Missing APKs in $DistDir. Run .\scripts\build-apks.ps1 first."
}

Write-Host ">> Restarting adbd as root..."
Invoke-Adb @("root")
Start-Sleep -Seconds 2

Write-Host ">> Installing :flip4-host APK..."
Invoke-Adb @("install", "-r", "-g", $hostApk)

Write-Host ">> Granting runtime, background, and tethering settings..."
$pkg = "com.flip4bridge.flip4.host"
$perms = @(
    "android.permission.BLUETOOTH_CONNECT",
    "android.permission.BLUETOOTH_SCAN",
    "android.permission.BLUETOOTH_ADVERTISE",
    "android.permission.READ_PHONE_STATE",
    "android.permission.CALL_PHONE",
    "android.permission.ANSWER_PHONE_CALLS",
    "android.permission.SEND_SMS",
    "android.permission.RECEIVE_SMS",
    "android.permission.READ_SMS",
    "android.permission.READ_CONTACTS",
    "android.permission.READ_CALL_LOG",
    "android.permission.RECORD_AUDIO",
    "android.permission.POST_NOTIFICATIONS"
)
foreach ($p in $perms) {
    Invoke-Adb @("shell", "pm grant $pkg $p 2>/dev/null || true")
}
Invoke-Adb @("shell", "dumpsys deviceidle whitelist +$pkg")
Invoke-Adb @("shell", "settings put global tether_dun_required 0")

Write-Host ">> Deploying & starting :flip4-root-daemon (uid=0 app_process)..."
Invoke-Adb @("push", $rootDaemonApk, "/data/local/tmp/flip4-root-daemon.apk")
Invoke-Adb @("shell", "pkill -f RootDaemonMain 2>/dev/null || true")
Invoke-Adb @("shell", "nohup sh -c 'CLASSPATH=/data/local/tmp/flip4-root-daemon.apk app_process /system/bin com.flip4bridge.flip4.rootdaemon.RootDaemonMain' >/data/local/tmp/flip4-root-daemon.log 2>&1 &")
Start-Sleep -Seconds 1

Write-Host ">> Starting BridgeHostService..."
Invoke-Adb @("shell", "am start-foreground-service -n $pkg/.BridgeHostService")
Invoke-Adb @("shell", "am start -n $pkg/.HostStatusActivity")

Write-Host ">> Root daemon log tail:"
Invoke-Adb @("shell", "cat /data/local/tmp/flip4-root-daemon.log")
