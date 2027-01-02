#!/bin/sh
# Builds the app engine: the APK that keeps the Android apps inside cheipOS.
# It is Black's BlackBox (Apache-2.0, a NewBlackbox fork) at a fixed commit,
# with our small app on top of its library. $1 = where to put engine.apk
set -e
here=$(cd "$(dirname "$0")" && pwd)
out=$1
src=$(mktemp -d)
git init -q "$src"
cd "$src"
git fetch -q --depth 1 https://github.com/Black00Z/Blacks-BlackBox ef0b30d8d7291b152ac35b1c46915927ead294c8
git checkout -q FETCH_HEAD

java=Bcore/src/main/java/top/niunaijun/blackbox
# upstream uploads crash logs to a third party's chat: never
cp "$here/LogSender.java" $java/utils/LogSender.java
if grep -rn 'logs-sender' Bcore/src; then echo "log upload still there"; exit 1; fi

# upstream asks the activity manager for its own process name, which can be
# missing just after a start ("processName = null"): ask the process itself
f=$java/BlackBoxCore.java
grep -q 'private static String getProcessName(Context context) {' $f
sed -i 's/private static String getProcessName(Context context) {/&\n        if (Build.VERSION.SDK_INT >= 28) return android.app.Application.getProcessName();/' $f

# for the emulator test only: an x86_64 build, without the native hooks
# library (Dobby has no x86_64 build)
if [ -n "$ENGINE_TEST" ]; then
	sed -i "s/abiFilters 'arm64-v8a' , 'armeabi-v7a'/abiFilters 'x86_64'/" Bcore/build.gradle
	sed -i 's/^APP_ABI := .*/APP_ABI := x86_64/' Bcore/src/main/cpp/Application.mk
	cpp=Bcore/src/main/cpp
	mkdir -p $cpp/Dobby/x86_64
	cp "$here/dobby_stub.c" $cpp/Dobby/x86_64/
	python3 - $cpp/Android.mk <<'P'
import sys
p = sys.argv[1]
s = open(p).read()
old = "LOCAL_SRC_FILES := Dobby/$(TARGET_ARCH_ABI)/libdobby.a\ninclude $(PREBUILT_STATIC_LIBRARY)"
assert old in s
s = s.replace(old, "LOCAL_SRC_FILES := Dobby/x86_64/dobby_stub.c\ninclude $(BUILD_STATIC_LIBRARY)")
open(p, "w").write(s)
P
fi

# apps start on the display inside the cheipOS window
cp "$here/java/org/cheipos/android/apps/Stage.java" $java/core/system/am/CheipStage.java
sed -i 's/^package .*;/package top.niunaijun.blackbox.core.system.am;/; s/class Stage\b/class CheipStage/; s/\bStage()/CheipStage()/' $java/core/system/am/CheipStage.java
f=$java/core/system/am/ActivityStack.java
grep -q 'BlackBoxCore.getContext().startActivity(shadow);' $f
sed -i 's/BlackBoxCore.getContext().startActivity(shadow);/BlackBoxCore.getContext().startActivity(shadow, CheipStage.options(BlackBoxCore.getContext()));/' $f
sed -i -E 's/<activity([[:space:]]|$)/<activity android:allowEmbedded="true"\1/' Bcore/src/main/AndroidManifest.xml

# the package installer hook, as a class inside the package manager proxy
f=$java/fake/service/IPackageManagerProxy.java
[ "$(grep -v '^[[:space:]]*$' $f | tail -1)" = '}' ]
last=$(grep -n '^}' $f | tail -1 | cut -d: -f1)
sed -i "${last}d" $f
cat "$here/patches/InstallerHook.java" >> $f
echo '}' >> $f

rm -rf app/src app/build.gradle app/libs
cp "$here/app.gradle" app/build.gradle
[ -z "$ENGINE_TEST" ] || sed -i "s/abiFilters 'arm64-v8a'/abiFilters 'x86_64'/" app/build.gradle
mkdir -p app/src/main
cp "$here/AndroidManifest.xml" app/src/main/
cp -r "$here/java" app/src/main/java
mkdir -p app/src/main/res/drawable
cp "$here"/../app/src/main/res/drawable/icon*.xml app/src/main/res/drawable/
sed -i "/blackbox-gallery-stub/d" settings.gradle
# their mirrors in China fail from CI: Google, Maven Central and JitPack are enough
sed -i '/maven.aliyun.com/d' settings.gradle build.gradle
sh ./gradlew --no-daemon -q :app:assembleDebug
mkdir -p "$out"
cp app/build/outputs/apk/debug/*.apk "$out/engine.apk"
