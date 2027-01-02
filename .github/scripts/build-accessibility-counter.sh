#!/usr/bin/env bash
# Builds the test accessibility service in renderer/android/accessibility-counter/ into a
# signed APK, with the SDK's own tools and no Gradle: aapt2 for the manifest and resources,
# javac and d8 for the one class, zipalign and apksigner with a throwaway debug key.
#
# Usage: build-accessibility-counter.sh <package> <output directory>
#
# <package> is the application the service counts, written into the APK as the string
# resource target_package. Writes <output directory>/accessibility-counter.apk. Needs ANDROID_SDK_ROOT (or
# ANDROID_HOME) with a build-tools and a platforms/android-* installed, and a JDK.
set -euo pipefail

[[ $# -eq 2 ]] || { echo "usage: $0 <package> <output directory>" >&2; exit 2; }
target_package="$1"
[[ "$target_package" =~ ^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$ ]] ||
    { echo "build-accessibility-counter: '$target_package' is not a package name" >&2; exit 2; }
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
source_dir="$repo_root/renderer/android/accessibility-counter"
out="$2"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
[[ -d "$sdk" ]] || { echo "build-accessibility-counter: no Android SDK (ANDROID_SDK_ROOT)" >&2; exit 1; }
tools="$(ls -d "$sdk"/build-tools/* | sort -V | tail -n 1)"
platform="$(ls -d "$sdk"/platforms/android-* | sort -V | tail -n 1)"
android_jar="$platform/android.jar"

work="$out/accessibility-counter-build"
rm -rf "$work"
mkdir -p "$work/classes" "$work/dex"

# The resources as they are, and the package to count beside them.
cp -R "$source_dir/res" "$work/res"
cat > "$work/res/values/target.xml" <<XML
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="target_package" translatable="false">$target_package</string>
</resources>
XML
"$tools/aapt2" compile --dir "$work/res" -o "$work/res.zip"
"$tools/aapt2" link -o "$work/unsigned.apk" -I "$android_jar" \
    --manifest "$source_dir/AndroidManifest.xml" --min-sdk-version 26 --target-sdk-version 34 \
    "$work/res.zip"
find "$source_dir/src" -name '*.java' > "$work/sources.txt"
javac --release 11 -classpath "$android_jar" -d "$work/classes" @"$work/sources.txt"
find "$work/classes" -name '*.class' > "$work/classes.txt"
"$tools/d8" --lib "$android_jar" --min-api 26 --output "$work/dex" @"$work/classes.txt"
(cd "$work/dex" && zip -q -u "$work/unsigned.apk" classes.dex)
"$tools/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
keytool -genkeypair -keystore "$work/debug.keystore" -storepass android -keypass android \
    -alias debug -keyalg RSA -keysize 2048 -validity 1 -dname "CN=accessibility counter" > /dev/null 2>&1
"$tools/apksigner" sign --ks "$work/debug.keystore" --ks-pass pass:android --key-pass pass:android \
    --out "$out/accessibility-counter.apk" "$work/aligned.apk"
echo "$out/accessibility-counter.apk"
