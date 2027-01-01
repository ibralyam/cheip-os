#!/bin/sh
# Builds the app engine: the APK that keeps the Android apps inside Cheip OS.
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

# apps start on the display inside the Cheip OS window
cp "$here/java/org/cheipos/android/apps/Stage.java" $java/core/system/am/CheipStage.java
sed -i 's/^package .*;/package top.niunaijun.blackbox.core.system.am;/; s/class Stage\b/class CheipStage/; s/\bStage()/CheipStage()/' $java/core/system/am/CheipStage.java
f=$java/core/system/am/ActivityStack.java
grep -q 'BlackBoxCore.getContext().startActivity(shadow);' $f
sed -i 's/BlackBoxCore.getContext().startActivity(shadow);/BlackBoxCore.getContext().startActivity(shadow, CheipStage.options(BlackBoxCore.getContext()));/' $f
sed -i 's/<activity$/<activity android:allowEmbedded="true"/; s/<activity /<activity android:allowEmbedded="true" /' Bcore/src/main/AndroidManifest.xml

rm -rf app/src app/build.gradle app/libs
cp "$here/app.gradle" app/build.gradle
mkdir -p app/src/main
cp "$here/AndroidManifest.xml" app/src/main/
cp -r "$here/java" app/src/main/java
rm app/src/main/java/org/cheipos/android/apps/Stage.java
sed -i "/blackbox-gallery-stub/d" settings.gradle
# their mirrors in China fail from CI: Google, Maven Central and JitPack are enough
sed -i '/maven.aliyun.com/d' settings.gradle build.gradle
sh ./gradlew --no-daemon -q :app:assembleDebug
mkdir -p "$out"
cp app/build/outputs/apk/debug/*.apk "$out/engine.apk"
