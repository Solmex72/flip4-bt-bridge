param(
    [string]$AndroidSdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "$env:LOCALAPPDATA\Android\Sdk" }),
    [string]$JavaHome = $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "C:\Program Files\JetBrains\IntelliJ IDEA 2025.2.5\jbr" })
)

$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent $PSScriptRoot

if (-not (Test-Path (Join-Path $AndroidSdk "platforms"))) {
    throw "Android SDK platforms not found at '$AndroidSdk'. Install Android SDK Platform 35 and Build-Tools 35.0.0 (via Android Studio or sdkmanager), then set `$env:ANDROID_HOME."
}

$gradleBat = Get-Command gradle -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
if (-not $gradleBat) {
    $cached = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.10.2-bin" -Filter "gradle.bat" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cached) { $gradleBat = $cached.FullName }
}
if (-not $gradleBat) {
    throw "Gradle not found in PATH or ~/.gradle/wrapper/dists."
}

$env:ANDROID_HOME = $AndroidSdk
$env:ANDROID_SDK_ROOT = $AndroidSdk
$env:JAVA_HOME = $JavaHome

Push-Location $ProjectRoot
try {
    & $gradleBat assembleDebug
    if ($LASTEXITCODE -ne 0) { throw "Gradle assembleDebug failed" }

    $dist = Join-Path $ProjectRoot "dist"
    New-Item -ItemType Directory -Force -Path $dist | Out-Null

    $outputs = @(
        "flip4-root-daemon\build\outputs\apk\debug\flip4-root-daemon-debug.apk",
        "flip4-host\build\outputs\apk\debug\flip4-host-debug.apk",
        "s26-link\build\outputs\apk\debug\s26-link-debug.apk",
        "s26-phone\build\outputs\apk\debug\s26-phone-debug.apk",
        "s26-messages\build\outputs\apk\debug\s26-messages-debug.apk"
    )
    foreach ($rel in $outputs) {
        $src = Join-Path $ProjectRoot $rel
        if (Test-Path $src) {
            Copy-Item $src $dist -Force
            Write-Host "Copied -> $dist\$(Split-Path -Leaf $src)"
        }
    }
} finally {
    Pop-Location
}
