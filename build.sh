#!/bin/bash
# Stipare — manual debug build. No Gradle, no network: uses aapt2 + kotlinc + d8.
# Requires: Android SDK platform android-36 and build-tools 37.0.0 in $ANDROID_SDK_ROOT
# (or ~/Android/Sdk), and kotlinc in .build-tools/kotlinc (see README.md).
# Output: ./Stipare.apk (debug-signed, installable with `adb install Stipare.apk`).
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
# JDK lives at ~/jdk17 on this machine; fall back to it if java isn't on PATH.
if ! command -v java >/dev/null 2>&1 && [ -d "$HOME/jdk17/bin" ]; then
  export PATH="$HOME/jdk17/bin:$PATH"
fi
SDK="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/37.0.0"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
KOTLINC="$ROOT/.build-tools/kotlinc/bin/kotlinc"
APP="$ROOT/app"
OUT="$ROOT/out"

for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$ANDROID_JAR" "$KOTLINC"; do
  [ -e "$f" ] || { echo "MISSING: $f"; exit 1; }
done

rm -rf "$OUT"; mkdir -p "$OUT"

# 1. Compile resources
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res.zip"

# 1b. Shizuku API (v13.1.5): the AARs are vendored in vendor/shizuku/
# (no network at build time). Extract each classes.jar for the kotlinc
# classpath and d8. The annotation jar is used as-is.
SHIZUKU_DIR="$ROOT/vendor/shizuku"
for aar in api aidl shared provider; do
  [ -f "$SHIZUKU_DIR/$aar-13.1.5.aar" ] || { echo "MISSING: $SHIZUKU_DIR/$aar-13.1.5.aar"; exit 1; }
done
[ -f "$SHIZUKU_DIR/annotation-1.3.0.jar" ] || { echo "MISSING: $SHIZUKU_DIR/annotation-1.3.0.jar"; exit 1; }
python3 - "$SHIZUKU_DIR" "$OUT" <<'EOF'
import sys, zipfile, os
shizuku_dir, out = sys.argv[1], sys.argv[2]
for name in ("api", "aidl", "shared", "provider"):
    aar = os.path.join(shizuku_dir, "%s-13.1.5.aar" % name)
    with zipfile.ZipFile(aar) as z:
        data = z.read("classes.jar")
    with open(os.path.join(out, "shizuku-%s.jar" % name), "wb") as f:
        f.write(data)
EOF
SHIZUKU_JARS="$OUT/shizuku-api.jar:$OUT/shizuku-aidl.jar:$OUT/shizuku-shared.jar:$OUT/shizuku-provider.jar:$SHIZUKU_DIR/annotation-1.3.0.jar"

# 2. Link (manifest + resources + assets)
"$BT/aapt2" link -o "$OUT/app.unaligned.apk" \
  --manifest "$APP/AndroidManifest.xml" \
  -I "$ANDROID_JAR" -R "$OUT/res.zip" -A "$APP/assets" --auto-add-overlay

# 3. Compile Kotlin
"$KOTLINC" -classpath "$ANDROID_JAR:$SHIZUKU_JARS" -d "$OUT/classes" "$APP/src"

# 4. Dex (app classes + kotlin-stdlib + Shizuku). Jar the classes first: d8 rejects the
# raw classes dir because kotlinc leaves a .kotlin_module file in it.
mkdir -p "$OUT/dex"
(cd "$OUT/classes" && jar cf ../app-classes.jar .)
"$BT/d8" --lib "$ANDROID_JAR" --output "$OUT/dex" \
  "$OUT/app-classes.jar" "$ROOT/.build-tools/kotlinc/lib/kotlin-stdlib.jar" \
  "$OUT/shizuku-api.jar" "$OUT/shizuku-aidl.jar" "$OUT/shizuku-shared.jar" \
  "$OUT/shizuku-provider.jar" "$SHIZUKU_DIR/annotation-1.3.0.jar"

# 5. Add classes.dex to the APK
python3 - "$OUT/app.unaligned.apk" "$OUT/dex/classes.dex" <<'EOF'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
EOF

# 6. Align + sign with a debug key
"$BT/zipalign" -f 4 "$OUT/app.unaligned.apk" "$OUT/app.aligned.apk"
if [ ! -f "$ROOT/debug.keystore" ]; then
  keytool -genkeypair -keystore "$ROOT/debug.keystore" -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Android Debug,O=Android,C=US" -noprompt
fi
"$BT/apksigner" sign --ks "$ROOT/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$ROOT/Stipare.apk" "$OUT/app.aligned.apk"
"$BT/apksigner" verify "$ROOT/Stipare.apk"
echo "APK OK: $ROOT/Stipare.apk"
ls -la "$ROOT/Stipare.apk"
