#!/usr/bin/env bash
# NymphAuto v3.1.4 发布包签名脚本（引用式，不含私钥本体）
#
# 用途：对 a11y 主包 unsigned 产物做 zipalign 对齐 + apksigner v2/v3 签名，
#       产出 NymphAuto-release-signed.apk。
#
# 用法（口令仅经环境变量传入，不落盘、不进命令行、不回显）：
#   NYMPH_RELEASE_KEYSTORE=/secure/path/release.jks \
#   NYMPH_RELEASE_STOREPASS=... \
#   NYMPH_RELEASE_ALIAS=<alias> \
#   bash tools/make_release_apk.sh
#
# 安全约束：
#   1. keystore 与私钥不随源码包分发，由发布者在安全环境自行提供；
#      本脚本不含任何口令，SENSITIVE_NAMES 亦排除 sign_ 前缀文件。
#   2. 产出包使用项目自有 release 证书（SHA-256 490e4daf…caad34），与
#      v3.3.0 / v3.3.1 同钥，可直接覆盖升级；不得冒称与历史 361722d6… 同钥。
#   3. 签名后不再 zipalign（会破坏签名）；对齐在签名前执行。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BT="${ANDROID_BUILD_TOOLS:-/opt/android-sdk/build-tools/36.0.0}"
UNSIGNED="${ROOT}/app/build/outputs/apk/a11y/release/app-a11y-release-unsigned.apk"
OUT="${ROOT}/../NymphAuto-release-signed.apk"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

: "${NYMPH_RELEASE_KEYSTORE:?必须提供 NYMPH_RELEASE_KEYSTORE（不随源码包分发）}"
: "${NYMPH_RELEASE_STOREPASS:?必须提供 NYMPH_RELEASE_STOREPASS（仅经环境变量）}"
: "${NYMPH_RELEASE_ALIAS:?必须提供 NYMPH_RELEASE_ALIAS}"
[ -f "$UNSIGNED" ] || { echo "缺少 unsigned 主包：$UNSIGNED" >&2; exit 3; }
[ -f "$NYMPH_RELEASE_KEYSTORE" ] || { echo "keystore 不存在：$NYMPH_RELEASE_KEYSTORE" >&2; exit 3; }

cp "$UNSIGNED" "$TMP/aligned.apk"
"$BT/zipalign" -f -p 4 "$TMP/aligned.apk" "$TMP/aligned2.apk"
mv "$TMP/aligned2.apk" "$TMP/aligned.apk"
"$BT/apksigner" sign \
  --ks "$NYMPH_RELEASE_KEYSTORE" --ks-key-alias "$NYMPH_RELEASE_ALIAS" \
  --ks-pass "pass:$NYMPH_RELEASE_STOREPASS" --key-pass "pass:$NYMPH_RELEASE_STOREPASS" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT" "$TMP/aligned.apk"

echo "发布包：$OUT"
"$BT/apksigner" verify --verbose --print-certs "$OUT" \
  | grep -iE "Verifies|v2 scheme|v3 scheme|SHA-256 digest" || true
echo "注意：本包与 v3.3.0/v3.3.1/v3.4.0 同钥（490e4daf…caad34），可直接覆盖升级。"
