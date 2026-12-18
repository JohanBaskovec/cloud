#!/bin/bash
# Prepares a Claude Code cloud environment (Ubuntu 24.04, root) to build and
# test everything here. In the environment's settings on claude.ai/code:
#
#   Setup script:
#     curl -fsSL https://raw.githubusercontent.com/JohanBaskovec/cloud/main/scripts/cloud-setup.sh -o /tmp/setup.sh && bash /tmp/setup.sh
#   Network access: Limited, with "Allow package managers", and these allowed domains:
#     dl.google.com
#     raw.githubusercontent.com
#
# The result is cached, if this takes less than about five minutes. To run it
# again after changing it, edit the setup script field (e.g. add a comment).
#
# Same paths as on the server, so the tests run unchanged.
set -euo pipefail

ANDROID_ONLY=0
[ "${1:-}" = "--android-only" ] && ANDROID_ONLY=1

SDK=/opt/android-sdk
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
step() { echo "== $* ($SECONDS s)"; }

step "Ubuntu packages"
export DEBIAN_FRONTEND=noninteractive
packages=(curl ca-certificates unzip)
if [ "$ANDROID_ONLY" = 0 ]; then
    packages+=(sqlite3 python3 nginx)
    command -v cc >/dev/null || packages+=(build-essential)
fi
# Robolectric (the Android tests) needs Java 21 for Android 16.
java_ok() { [ "$(javac -version 2>&1 | sed -nE 's/^javac ([0-9]+).*/\1/p')" -ge 21 ] 2>/dev/null; }
java_ok || packages+=(openjdk-21-jdk-headless)
apt-get update -q
apt-get install -qy --no-install-recommends "${packages[@]}" >/dev/null
# An older Java was already there and is still the default.
java_ok || for tool in java javac; do
    update-alternatives --set $tool /usr/lib/jvm/java-21-openjdk-amd64/bin/$tool
done

if [ "$ANDROID_ONLY" = 0 ]; then
    step "Rust"
    export PATH="$HOME/.cargo/bin:$PATH"
    if ! command -v rustup >/dev/null; then
        rustup_url=https://static.rust-lang.org/rustup/dist/x86_64-unknown-linux-gnu/rustup-init
        curl -fsSL --proto =https --proto-redir =https "$rustup_url" -o "$tmp/rustup-init"
        curl -fsSL --proto =https --proto-redir =https "$rustup_url.sha256" -o "$tmp/rustup-init.sha256"
        echo "$(awk '{print $1}' "$tmp/rustup-init.sha256")  $tmp/rustup-init" | sha256sum -c --quiet
        chmod +x "$tmp/rustup-init"
        "$tmp/rustup-init" -y --profile minimal --default-toolchain stable
    else
        rustup toolchain install stable --profile minimal --no-self-update
        rustup default stable
    fi
    # The commands in CLAUDE.md read this file.
    mkdir -p "$HOME/.cargo"
    [ -e "$HOME/.cargo/env" ] || echo 'export PATH="$HOME/.cargo/bin:$PATH"' >"$HOME/.cargo/env"
fi

step "Android SDK"
# Directly with curl: Google's sdkmanager is a 170 MB download by itself.
sdk() { # directory, file, SHA-1 (from dl.google.com/android/repository/repository2-3.xml)
    [ -e "$SDK/$1/source.properties" ] && return
    curl -fsSL --proto =https --proto-redir =https "https://dl.google.com/android/repository/$2" -o "$tmp/$2"
    echo "$3  $tmp/$2" | sha1sum -c --quiet
    mkdir "$tmp/unpacked"
    unzip -q "$tmp/$2" -d "$tmp/unpacked"
    mkdir -p "$(dirname "$SDK/$1")"
    mv "$tmp/unpacked"/* "$SDK/$1"
    rmdir "$tmp/unpacked"
}
sdk platforms/android-37.2 platform-37.2_r02.zip d52b3062af96f7c4dfdca5a479cd1db33ae83762
sdk build-tools/36.0.0 build-tools_r36_linux.zip b0b6376977657e8ad9b969bacf4093601da2c6fb
# Gradle doesn't understand this zip's own description (version "37.2"); Google's
# installer writes this file.
cat >"$SDK/platforms/android-37.2/package.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<ns2:repository xmlns:ns2="http://schemas.android.com/repository/android/common/02" xmlns:ns6="http://schemas.android.com/sdk/android/repo/repository2/04">
  <localPackage path="platforms;android-37.2" obsolete="false">
    <type-details xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="ns6:platformDetailsType">
      <api-level>37.2</api-level>
      <codename></codename>
      <extension-level>24</extension-level>
      <base-extension>true</base-extension>
      <layoutlib api="15" />
    </type-details>
    <revision><major>2</major></revision>
    <display-name>Android SDK Platform 37.2</display-name>
  </localPackage>
</ns2:repository>
XML

step "Done"
