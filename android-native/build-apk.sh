#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$PWD/tools/android-sdk}}"
ECJ="${ECJ_JAR:-$PWD/tools/ecj.jar}"
BT="${ANDROID_BUILD_TOOLS:-$SDK/build-tools/35.0.0}"
if [[ ${1:-} != --compile-only ]]; then
 exec python3 tools/orbita-build.py "$@"
fi
AAPT2="${AAPT2:-$BT/aapt2}"
if [ ! -x "$AAPT2" ] && command -v aapt2 >/dev/null 2>&1; then
 AAPT2=$(command -v aapt2)
fi
for required in "$SDK/platforms/android-35/android.jar" "$ECJ" "$AAPT2" "$BT/lib/d8.jar" "$BT/lib/apksigner.jar"; do
 if [ ! -f "$required" ]; then
  echo "Dependência ausente: $required" >&2
  exit 1
 fi
done
rm -rf build/classes build/dex build/gen build/assets
mkdir -p build/classes build/dex build/gen build/assets
cp -R assets/fonts assets/licenses build/assets/
"$AAPT2" compile --dir res -o build/resources.zip
"$AAPT2" link -o build/base.apk -I "$SDK/platforms/android-35/android.jar" --manifest AndroidManifest.xml --java build/gen --custom-package com.orbita.ide -A build/assets build/resources.zip
java -jar "$ECJ" -8 -nowarn -classpath "libs/okhttp.jar:libs/okio.jar" -bootclasspath "$SDK/platforms/android-35/android.jar:$BT/core-lambda-stubs.jar" -d build/classes src/com/orbita/ide/*.java build/gen/com/orbita/ide/R.java
mapfile -t CLASSES < <(find build/classes -name '*.class')
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --lib "$SDK/platforms/android-35/android.jar" --min-api 26 --output build/dex "${CLASSES[@]}" libs/*.jar
python3 - <<'PY'
from zipfile import ZipFile, ZIP_DEFLATED
from pathlib import Path
with ZipFile('build/base.apk') as src, ZipFile('build/unsigned.apk','w',ZIP_DEFLATED) as dst:
 for item in src.infolist(): dst.writestr(item,src.read(item.filename))
 for dex in Path('build/dex').glob('*.dex'): dst.write(dex,dex.name)
PY
if [ ! -x "$BT/zipalign" ] || ! "$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk 2>/dev/null; then
 python3 tools/align-apk.py build/unsigned.apk build/aligned.apk
fi
