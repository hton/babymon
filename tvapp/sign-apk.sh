#!/bin/sh
# Подписать собранный APK постоянным ключом видеоняни: sign-apk.sh <вход.apk> <выход.apk>
# Ключ и пароль — вне проекта (~/.babymon-signing, в git не попадают). Цепочка смены подписи (lineage):
# прежняя отладочная подпись заверяет новую, поэтому Android 9+ ставит обновление поверх, данные сохраняются.
set -e
IN="$1"; OUT="$2"
D="${BABYMON_SIGNING:-$HOME/.babymon-signing}"
[ -f "$D/signing.properties" ] || { echo "нет $D/signing.properties — ключ подписи не найден" >&2; exit 1; }
storeFile=$(sed -n 's/^storeFile=//p' "$D/signing.properties")
keyAlias=$(sed -n 's/^keyAlias=//p' "$D/signing.properties")
BABYMON_KS_PASS=$(sed -n 's/^storePassword=//p' "$D/signing.properties"); export BABYMON_KS_PASS
SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
"$BT/apksigner" sign --in "$IN" --out "$OUT" \
  --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --ks-key-alias androiddebugkey \
  --next-signer --ks "$storeFile" --ks-pass env:BABYMON_KS_PASS --ks-key-alias "$keyAlias" \
  --lineage "$D/lineage.bin" --rotation-min-sdk-version 28
rm -f "$OUT.idsig"
"$BT/apksigner" verify --min-sdk-version 28 "$OUT"
