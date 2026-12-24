#!/bin/bash
# Builds "Flash proof.app" with only the Command Line Tools (no Xcode).
set -euo pipefail
cd "$(dirname "$0")"
swift build -c release
BIN="$(swift build -c release --show-bin-path)/FlashProof"
APP="build/Flash proof.app"
rm -rf "$APP" && mkdir -p "$APP/Contents/MacOS"
cp "$BIN" "$APP/Contents/MacOS/FlashProof"
cp Resources/Info.plist "$APP/Contents/Info.plist"

# Sign with a certificate that stays the same between builds, so macOS remembers the permissions.
# It lives in its own keychain, is only used on this Mac, and is not trusted for anything else.
# To remove it: security delete-keychain "$HOME/Library/Keychains/flash-signing.keychain-db"
KC="$HOME/Library/Keychains/flash-signing.keychain-db"
PWF="$HOME/Library/Application Support/Flash/signing-password"
make_identity() {
  local t; t="$(mktemp -d)"
  mkdir -p "$(dirname "$PWF")"
  (umask 077; /usr/bin/openssl rand -hex 24 > "$PWF")
  printf '[req]\ndistinguished_name=dn\nx509_extensions=v3\nprompt=no\n[dn]\nCN=Flash Local Signing\n[v3]\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=critical,codeSigning\nbasicConstraints=critical,CA:false\n' > "$t/c.cnf"
  /usr/bin/openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -config "$t/c.cnf" -keyout "$t/k.pem" -out "$t/c.pem" 2>/dev/null &&
  /usr/bin/openssl pkcs12 -export -inkey "$t/k.pem" -in "$t/c.pem" -out "$t/i.p12" -passout "file:$PWF" &&
  security create-keychain -p "$(cat "$PWF")" "$KC" &&
  security set-keychain-settings "$KC" &&
  security import "$t/i.p12" -k "$KC" -P "$(cat "$PWF")" -T /usr/bin/codesign >/dev/null &&
  security set-key-partition-list -S apple-tool:,apple: -s -k "$(cat "$PWF")" "$KC" >/dev/null
  local ok=$?; rm -rf "$t"
  [ $ok -eq 0 ] || security delete-keychain "$KC" 2>/dev/null
  return $ok
}
sign_local() {
  [ -f "$KC" ] || make_identity || return 1
  security unlock-keychain -p "$(cat "$PWF")" "$KC" || return 1
  local id; id="$(security find-identity -p codesigning "$KC" | awk '/Flash Local Signing/{print $2; exit}')"
  [ -n "$id" ] || return 1
  # codesign only sees keychains on the search list, so add ours just for this step.
  local before=() line r
  while IFS= read -r line; do line="${line#*\"}"; before+=("${line%\"*}"); done < <(security list-keychains -d user)
  [ ${#before[@]} -gt 0 ] || return 1
  security list-keychains -d user -s "${before[@]}" "$KC"
  codesign --force --sign "$id" "$APP"; r=$?
  security list-keychains -d user -s "${before[@]}"
  return $r
}
if sign_local; then echo "Signed with your local Flash certificate"
else echo "Local certificate not available, using a basic signature"; codesign --force --sign - "$APP"; fi
codesign --verify "$APP" || echo "Note: signature check reported a problem"
echo "Built $APP"
if [ "${1:-}" = "run" ]; then open "$APP"; fi
