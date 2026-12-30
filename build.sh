#!/usr/bin/env bash
# Bangun muse-touch.apk manual tanpa Gradle.
# Syarat: JDK 17 + Android SDK (platform android-34, build-tools 34.0.0).
# Set JAVA_HOME dan ANDROID_HOME, atau letakkan toolchain di ./toolchain/{jdk,sdk}.
# Keystore dibuat otomatis lokal (keystore.jks + keystore.pass) bila belum ada;
# keduanya rahasia pribadi, jangan pernah di-commit (sudah masuk .gitignore).
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-$PWD/toolchain/jdk}"
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$PWD/toolchain/sdk}}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/build-tools/34.0.0:$PATH"

ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
BUILD=build
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "== aapt2 compile =="
aapt2 compile --dir res -o "$BUILD/res.zip"

echo "== aapt2 link =="
aapt2 link -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --java "$BUILD/gen" \
  -o "$BUILD/unsigned.apk" \
  "$BUILD/res.zip"

echo "== javac =="
find src "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
javac -encoding UTF-8 --release 11 -cp "$ANDROID_JAR" -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "== d8 =="
d8 --lib "$ANDROID_JAR" --min-api 29 --output "$BUILD/dex" \
  $(find "$BUILD/classes" -name '*.class')

echo "== kemas classes.dex =="
(cd "$BUILD/dex" && zip -q ../unsigned.apk classes.dex)

echo "== zipalign =="
zipalign -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "== keystore =="
if [ ! -f keystore.jks ]; then
  if [ ! -f keystore.pass ]; then
    head -c 36 /dev/urandom | base64 | tr -d '\n' > keystore.pass
    chmod 600 keystore.pass
  fi
  keytool -genkeypair -keystore keystore.jks -alias muse-touch \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$(cat keystore.pass)" -keypass "$(cat keystore.pass)" \
    -dname "CN=Muse Touch, O=Personal, C=ID" >/dev/null
fi

echo "== apksigner =="
apksigner sign --ks keystore.jks --ks-key-alias muse-touch \
  --ks-pass "pass:$(cat keystore.pass)" --key-pass "pass:$(cat keystore.pass)" \
  --out muse-touch.apk "$BUILD/aligned.apk"

apksigner verify --verbose muse-touch.apk
aapt2 dump badging muse-touch.apk | sed -n '1,5p'
ls -lh muse-touch.apk
echo "Selesai: $PWD/muse-touch.apk"
