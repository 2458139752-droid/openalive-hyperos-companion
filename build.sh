#!/bin/bash
# Build the HyperOS AOD bridge module with the local Android toolchain.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
TC="${ANDROID_TOOLCHAIN:-$HOME/android-toolchain}"
JAVA="$TC/jdk17/bin"
BT="$TC/sdk/build-tools/35.0.0"
ANDROID_JAR="$TC/sdk/platforms/android-35/android.jar"
OUT="$ROOT/build"
APK_NAME="OpenAlive-HyperOS-AOD-2.8.apk"
DEST="$ROOT/build/output.apk"
export JAVA_HOME="$TC/jdk17"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/stub-classes" "$OUT/dex" "$ROOT/build"

# 1. resources + manifest
"$BT/aapt2" compile --dir "$ROOT/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" --manifest "$ROOT/AndroidManifest.xml" \
  -I "$ANDROID_JAR" -A "$ROOT/assets" "$OUT/res.zip"

# 2. compile Xposed API stubs (compile-only, excluded from dex)
find "$ROOT/stubs" -name '*.java' > "$OUT/stub-sources.txt"
"$JAVA/javac" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -d "$OUT/stub-classes" @"$OUT/stub-sources.txt"

# 3. compile module sources against stubs + android.jar
find "$ROOT/src" -name '*.java' > "$OUT/sources.txt"
"$JAVA/javac" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -classpath "$OUT/stub-classes" -d "$OUT/classes" @"$OUT/sources.txt"

# 4. dex (module classes only)
find "$OUT/classes" -name '*.class' > "$OUT/class-list.txt"
"$JAVA/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --min-api 28 --lib "$ANDROID_JAR" --output "$OUT/dex" @"$OUT/class-list.txt"

# 5. assemble, align, sign with a local development key
python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unsigned.apk" <<'PY'
import sys, zipfile
base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(base) as zin, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        if item.filename == "resources.arsc":
            info = zipfile.ZipInfo(item.filename, date_time=item.date_time)
            info.compress_type = zipfile.ZIP_STORED
            info.external_attr = item.external_attr
            zout.writestr(info, zin.read(item.filename))
        else:
            zout.writestr(item.filename, zin.read(item.filename))
    zout.write(dex, "classes.dex")
PY
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
KEY="$ROOT/local-dev.jks"
if [ ! -f "$KEY" ]; then
  "$JAVA/keytool" -genkeypair -keystore "$KEY" -storepass "${KEYSTORE_PASSWORD:-android}" -keypass "${KEY_PASSWORD:-android}" \
    -alias dev -keyalg RSA -keysize 3072 -validity 10000 \
    -dname "CN=OpenAlive HyperOS Bridge Development" >/dev/null 2>&1
fi
"$JAVA/java" -jar "$BT/lib/apksigner.jar" sign --ks "$KEY" \
  --ks-pass "pass:${KEYSTORE_PASSWORD:-android}" --key-pass "pass:${KEY_PASSWORD:-android}" --ks-key-alias dev \
  --out "$DEST" "$OUT/aligned.apk"
"$JAVA/java" -jar "$BT/lib/apksigner.jar" verify --verbose "$DEST" | head -5
"$BT/aapt2" dump badging "$DEST" | head -8
ls -l "$DEST"
sha256sum "$DEST"
