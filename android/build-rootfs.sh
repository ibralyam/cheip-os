#!/bin/sh
# Runs inside an aarch64 alpine:edge container, repo mounted at /src.
# Writes /src/android/app/src/main/assets/rootfs.bin
set -e
apk add --no-cache gcc musl-dev cargo eudev-dev libinput-dev libdrm-dev mesa-dev libxkbcommon-dev fontconfig-dev libseat-dev gstreamer-dev gst-plugins-base-dev pkgconf
cd /src/shell
# the generated UI is one huge crate: with LTO the compiler runs out of memory
export CARGO_PROFILE_RELEASE_LTO=false CARGO_PROFILE_RELEASE_CODEGEN_UNITS=16
CARGO_TARGET_DIR=/tmp/target cargo build --release --locked --no-default-features --features android-bridge --bin cheip-android

R=/tmp/rootfs
mkdir -p $R/etc/apk
cp -a /etc/apk/keys /etc/apk/repositories $R/etc/apk/
apk add --root $R --initdb --no-cache alpine-baselayout busybox apk-tools ca-certificates tzdata \
	libgcc libxkbcommon xkeyboard-config fontconfig font-dejavu gstreamer gst-plugins-base gst-plugins-good dbus setpriv \
	pulseaudio pulseaudio-utils alsa-plugins-pulse \
	python3 py3-gobject3 gtk4.0 webkit2gtk-6.0 adwaita-icon-theme
install -Dm755 /src/system/cheip-web/cheip-web $R/usr/bin/cheip-web
install -Dm755 /tmp/target/release/cheip-android $R/usr/bin/cheip-android
echo 'cheip:x:7777:7777:cheip:/home/cheip:/bin/sh' >> $R/etc/passwd
echo 'cheip:x:7777:' >> $R/etc/group
mkdir -p $R/home/cheip $R/proc $R/sys $R/dev $R/run $R/tmp
A=/src/android/app/src/main/assets
mkdir -p $A
tar -C $R -czf $A/rootfs.bin .
cp /src/android/scripts/*.sh $A/
echo "${VERSION:-dev}" > $A/version
