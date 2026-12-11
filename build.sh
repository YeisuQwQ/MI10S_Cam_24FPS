#!/usr/bin/env bash
# 需要：
#   BT            Android build-tools 目录（含 aapt2 / d8 / zipalign / apksigner）
#   ANDROID_JAR   平台 android.jar
#   api-82.jar    放在本目录（Xposed API 82, compileOnly）
#   JDK 17        注意 JDK 27 跑 d8 会 NPE
set -e
ROOT=$(cd "$(dirname "$0")" && pwd)
cd "$ROOT"

: "${BT:?请设置 BT 指向 Android build-tools 目录}"
: "${ANDROID_JAR:?请设置 ANDROID_JAR 指向 android.jar}"
LIB="$ROOT/api-82.jar"
[ -f "$LIB" ] || { echo "缺少 api-82.jar"; exit 1; }

# 兼容 Windows(.bat/.exe) 与 Linux/macOS 无后缀
pick() {
  for c in "$BT/$1" "$BT/$1.bat" "$BT/$1.exe"; do
    [ -f "$c" ] && { echo "$c"; return; }
  done
  echo "$BT/$1"
}
D8=$(pick d8)
AAPT2=$(pick aapt2)
ZIPALIGN=$(pick zipalign)
APKSIGNER=$(pick apksigner)

APK_NAME=cam24fps.apk

rm -rf classes dexout *.apk
mkdir -p classes dexout

echo "== javac"
javac --release 11 -encoding UTF-8 -cp "$LIB:$ANDROID_JAR" -d classes $(find src -name '*.java')

echo "== d8"
find classes -name '*.class' > classlist.txt
"$D8" --min-api 26 --lib "$ANDROID_JAR" --output dexout $(cat classlist.txt | tr '\n' ' ')

echo "== aapt2 link"
"$AAPT2" link -o unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  -A assets \
  --min-sdk-version 26 --target-sdk-version 33 \
  --version-code 1 --version-name 1.1 \
  --no-version-vectors

echo "== add dex"
python - <<'PY'
import zipfile, shutil
shutil.copy('unsigned.apk', 'withdex.apk')
with zipfile.ZipFile('withdex.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    z.write('dexout/classes.dex', 'classes.dex')
print('dex added')
PY

echo "== zipalign / sign"
"$ZIPALIGN" -f 4 withdex.apk aligned.apk
if [ ! -f ks.jks ]; then
  keytool -genkeypair -keystore ks.jks -alias cam -keyalg RSA -keysize 2048 \
    -validity 10950 -storepass android -keypass android \
    -dname "CN=Cam24fps, OU=dev, O=dev, L=CN, ST=CN, C=CN" 2>/dev/null
fi
"$APKSIGNER" sign --ks ks.jks --ks-key-alias cam \
  --ks-pass pass:android --key-pass pass:android \
  --min-sdk-version 26 --out "$APK_NAME" aligned.apk

"$APKSIGNER" verify --print-certs "$APK_NAME" | head -3
ls -la "$APK_NAME"
echo BUILD_OK
