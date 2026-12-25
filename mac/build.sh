#!/bin/bash
# Builds Flash.app with only the Command Line Tools (no Xcode).
#   ./build.sh        build into build/Flash.app
#   ./build.sh run    build, install to Applications and open
set -euo pipefail
cd "$(dirname "$0")"
swift build -c release --product Flash
BIN="$(swift build -c release --show-bin-path)/Flash"
APP="build/Flash.app"
EXT="$APP/Contents/PlugIns/FlashShare.appex"
rm -rf "$APP" && mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources" "$EXT/Contents/MacOS" "$EXT/Contents/Resources"
cp "$BIN" "$APP/Contents/MacOS/Flash"
cp Resources/Info.plist "$APP/Contents/Info.plist"
# The version comes from version.json. The folder it is built from is noted so Flash can update itself from here.
about() { /usr/bin/plutil -extract "$1" raw -o - ../version.json; }
put() { /usr/libexec/PlistBuddy -c "Set :$1 $2" "$APP/Contents/Info.plist"; }
put CFBundleShortVersionString "$(about version)"; put CFBundleVersion "$(about build)"
/usr/bin/plutil -insert FlashSource -string "$(cd .. && pwd)" "$APP/Contents/Info.plist"
iconutil -c icns Resources/AppIcon.iconset -o "$APP/Contents/Resources/AppIcon.icns"
# The Share menu entry is a small add-on inside the app.
swiftc -O -parse-as-library -application-extension -module-name FlashShare -target "$(uname -m)-apple-macos14.0" \
  Share/Share.swift -o "$EXT/Contents/MacOS/FlashShare" -framework AppKit -Xlinker -e -Xlinker _NSExtensionMain
cp Share/Info.plist "$EXT/Contents/Info.plist"
# macOS picks the look of system windows, such as the file picker, from the SDK version noted in the app. The Command Line Tools
# can note the oldest supported macOS there instead, which gives an old look, so write down the one that was really used.
SDK="$(xcrun --sdk macosx --show-sdk-version)"
modern() {
  local have; have="$(otool -l "$1" | awk '$1=="sdk"{print $2; exit}')"
  [ "$have" = "$SDK" ] && return 0
  xcrun vtool -set-build-version macos 14.0 "$SDK" -replace -output "$1.new" "$1" 2>/dev/null && mv "$1.new" "$1" && chmod +x "$1" && echo "SDK label: $have, corrected to $SDK" && return 0
  rm -f "$1.new"; echo "Note: could not correct the SDK label ($have), so system windows may look older"
}
modern "$APP/Contents/MacOS/Flash"; modern "$EXT/Contents/MacOS/FlashShare"
cp "$APP/Contents/Resources/AppIcon.icns" "$EXT/Contents/Resources/"

seal() {
  codesign --force --sign "$1" --entitlements Share/Share.entitlements "$EXT" && codesign --force --sign "$1" "$APP"
}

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
  seal "$id"; r=$?
  security list-keychains -d user -s "${before[@]}"
  return $r
}
if sign_local; then echo "Signed with your local Flash certificate"
else echo "Local certificate not available, using a basic signature. macOS may ask for permissions again after each build."; seal -; fi
codesign --verify --deep "$APP" || echo "Note: signature check reported a problem"
echo "Built $APP"

if [ "${1:-}" = "run" ]; then
  DEST="/Applications"; [ -w "$DEST" ] || { DEST="$HOME/Applications"; mkdir -p "$DEST"; }
  # Build finished: only now is the running copy closed and replaced.
  if [ -z "${FLASH_UPDATE:-}" ]; then osascript -e 'quit app id "app.flash.mac"' >/dev/null 2>&1 || true
  else pkill -TERM -x Flash || true; fi
  for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do pgrep -xq Flash || break; sleep 0.3; done
  pkill -KILL -x Flash 2>/dev/null || true
  rm -rf "$DEST/Flash.app" && cp -R "$APP" "$DEST/" && rm -rf "$APP" || { echo "Could not install in $DEST"; exit 1; }
  /System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister -f "$DEST/Flash.app" || true
  pluginkit -a "$DEST/Flash.app/Contents/PlugIns/FlashShare.appex" || true
  pluginkit -e use -i app.flash.mac.share || true
  echo "Installed in $DEST"
  open "$DEST/Flash.app"
fi
