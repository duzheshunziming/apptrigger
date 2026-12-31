#!/usr/bin/env bash
# apptrigger 打包脚本：aapt2 + javac + d8 + zipalign + (可选) apksigner
#
# 环境变量（默认值：ANDROID_JAR 必须自己给）：
#   ANDROID_JAR   android.jar（platform 35）  [必填]
#   AAPT2         可执行路径，默认 PATH 里的 aapt2
#   SIGN=1 + KEYSTORE/ALIAS/KPASS            给了才签名，否则产出 out/apptrigger-unsigned.apk
#
# 用法: bash build.sh
set -euo pipefail

APP="$(cd "$(dirname "$0")" && pwd)"
NAME="apptrigger"
JAR="${ANDROID_JAR:?请先设置 ANDROID_JAR=/path/to/android-35/android.jar}"
AAPT2="${AAPT2:-aapt2}"
MIN="${MIN:-30}"
TGT="${TGT:-35}"

VER="0.1"; CODE=""
if [ -f "$APP/VERSION" ]; then
  VER="$(sed -n 1p "$APP/VERSION" | tr -d ' \r')"
  CODE="$(sed -n 2p "$APP/VERSION" | tr -d ' \r' || true)"
fi
[ -n "$CODE" ] || CODE="$(printf '%s' "$VER" | awk -F. '{print ($1*100)+($2*10)}')"

OUT="$APP/out"; W="$APP/.work"
rm -rf "$W"; mkdir -p "$W/classes" "$W/dex" "$W/gen" "$W/reszip" "$OUT"

echo "== $NAME v$VER (code $CODE) min$MIN target$TGT"

echo "== 1/6 aapt2 compile"
"$AAPT2" compile --dir "$APP/res" -o "$W/reszip/res.zip"

echo "== 2/6 aapt2 link"
"$AAPT2" link -o "$W/base.apk" --manifest "$APP/AndroidManifest.xml" -I "$JAR" \
  --min-sdk-version "$MIN" --target-sdk-version "$TGT" \
  --version-code "$CODE" --version-name "$VER" \
  --java "$W/gen" --auto-add-overlay -R "$W/reszip/res.zip"

echo "== 3/6 javac"
CP="$JAR"; LIBS=()
for j in "$APP"/libs/*.jar; do
  [ -e "$j" ] || continue
  CP="$CP:$j"; LIBS+=("$j")
done
find "$APP/src" "$W/gen" -name '*.java' > "$W/src.list"
javac -nowarn -source 8 -target 8 -encoding UTF-8 -cp "$CP" -d "$W/classes" @"$W/src.list" 2> "$W/javac.log" \
  || { grep -v "bootstrap class path" "$W/javac.log" | tail -30; exit 5; }
echo "   class: $(find "$W/classes" -name '*.class' | wc -l)"

echo "== 4/6 d8"
find "$W/classes" -name '*.class' > "$W/cls.list"
d8 --min-api "$MIN" --lib "$JAR" --output "$W/dex" $(cat "$W/cls.list") "${LIBS[@]}" > /dev/null

echo "== 5/6 组装 + zipalign"
cp "$W/base.apk" "$W/unsigned.apk"
( cd "$W/dex" && zip -q -X "$W/unsigned.apk" classes*.dex )
zipalign -p -f 4 "$W/unsigned.apk" "$W/aligned.apk"

if [ "${SIGN:-0}" = "1" ]; then
  echo "== 6/6 签名"
  : "${KEYSTORE:?SIGN=1 需要 KEYSTORE}"; : "${ALIAS:?}"; : "${KPASS:?}"
  apksigner sign --ks "$KEYSTORE" --ks-type PKCS12 --ks-key-alias "$ALIAS" \
    --ks-pass "pass:$KPASS" --key-pass "pass:$KPASS" \
    --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
    --out "$OUT/$NAME.apk" "$W/aligned.apk"
  apksigner verify --print-certs "$OUT/$NAME.apk" | grep -iE "SHA-256|Signer" || true
  echo "== 完: $OUT/$NAME.apk"
else
  cp "$W/aligned.apk" "$OUT/$NAME-unsigned.apk"
  echo "== 完（未签名）: $OUT/$NAME-unsigned.apk"
fi
