#!/bin/bash
# For GitHub Actions (Ubuntu 24.04, root, after cloud-setup.sh): installs an
# Android 14 emulator and starts it. Needs /dev/kvm, the hardware virtualization.
# The server has its own, see android/README.md.
set -euo pipefail

export ANDROID_HOME=/opt/android-sdk ANDROID_AVD_HOME=/opt/avd
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

sdk() { # directory, file (with its folder), SHA-1 (from dl.google.com/android/repository/**/*2-3.xml)
    curl -fsSL --proto =https --proto-redir =https --retry 3 "https://dl.google.com/android/repository/$2" -o "$tmp/sdk.zip"
    echo "$3  $tmp/sdk.zip" | sha1sum -c --quiet
    mkdir "$tmp/unpacked"
    unzip -q "$tmp/sdk.zip" -d "$tmp/unpacked"
    mkdir -p "$(dirname "$ANDROID_HOME/$1")"
    mv "$tmp/unpacked"/* "$ANDROID_HOME/$1"
    rm -r "$tmp/unpacked" "$tmp/sdk.zip"
}
apt-get install -qy --no-install-recommends libpulse0 libnss3 libx11-6 libxcb1 >/dev/null
sdk platform-tools platform-tools_r37.0.3-linux.zip e1579b288a7ae4e9bc28dedec6a154d78b3c04ed
sdk emulator emulator-linux_x64-16970787.zip 5f7314368fc6c05c937f6991bb4106214dc389e7
# "Automated test device": without the apps a phone has, so it starts faster.
sdk system-images/android-34/aosp_atd/x86_64 sys-img/aosp_atd/x86_64-34_r02.zip 9ce4068934b26fa99ca104ffe6d10dec22abb317

mkdir -p $ANDROID_AVD_HOME/test.avd
printf '%s\n' avd.ini.encoding=UTF-8 path=$ANDROID_AVD_HOME/test.avd target=android-34 >$ANDROID_AVD_HOME/test.ini
cat >$ANDROID_AVD_HOME/test.avd/config.ini <<'INI'
avd.ini.encoding=UTF-8
AvdId=test
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=3
hw.ramSize=3072
hw.lcd.width=1080
hw.lcd.height=2400
hw.lcd.density=420
hw.keyboard=yes
hw.mainKeys=no
disk.dataPartition.size=4G
image.sysdir.1=system-images/android-34/aosp_atd/x86_64/
tag.id=aosp_atd
target=android-34
INI

log=$tmp/emulator.log
nohup $ANDROID_HOME/emulator/emulator -avd test -no-window -no-audio -no-snapshot -no-boot-anim \
    -accel on -gpu swiftshader_indirect >$log 2>&1 &
pid=$!
adb=$ANDROID_HOME/platform-tools/adb
$adb start-server >/dev/null 2>&1 # not from a $(...) below, it would keep it open
for _ in $(seq 150); do
    kill -0 $pid 2>/dev/null || break
    if [ "$($adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; then
        echo "the emulator is ready ($SECONDS s)"
        exit 0
    fi
    sleep 2
done
tail -n 40 $log
echo "the emulator didn't start"
exit 1
