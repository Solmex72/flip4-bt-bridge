#!/usr/bin/env bash
set -euo pipefail

export JAVA_HOME="$HOME/tools/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$HOME/tools/android-sdk"

mkdir -p "$SDK/cmdline-tools"

if [[ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]]; then
  echo ">> Downloading Android command-line tools..."
  curl -fsSL "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" -o /tmp/cmdline.zip
  python3 -m zipfile -e /tmp/cmdline.zip "$SDK/cmdline-tools/"
  mv "$SDK/cmdline-tools/cmdline-tools" "$SDK/cmdline-tools/latest"
  chmod +x "$SDK/cmdline-tools/latest/bin/"*
  rm -f /tmp/cmdline.zip
fi

echo ">> Accepting licenses and installing platform-35, build-tools, NDK..."
yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null || true
"$SDK/cmdline-tools/latest/bin/sdkmanager" \
  "platforms;android-35" \
  "build-tools;35.0.0" \
  "ndk;27.2.12479018"

echo ">> Toolchain ready in $SDK"
