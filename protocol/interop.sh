#!/bin/bash
# The real Android code and the real Mac code send files to each other.
set -euo pipefail
cd "$(dirname "$0")/.."; T="$(mktemp -d)"
git clone -q --depth 1 https://github.com/stleary/JSON-java "$T/json"; mkdir "$T/cls"
javac -nowarn -d "$T/cls" $(find "$T/json/src/main" -name '*.java' ! -name module-info.java) 2>/dev/null
kotlinc -nowarn -cp "$T/cls" -include-runtime -d "$T/k.jar" android/app/src/main/java/app/flash/core/*.kt protocol/Interop.kt
(cd mac && swift build --product FlashChecks && cp "$(swift build --show-bin-path)/FlashChecks" "$T/")
"$T/FlashChecks" --serve > "$T/mac.txt" & P=$!
for _ in $(seq 50); do grep -q PORT "$T/mac.txt" && break; sleep 0.2; done
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$T/k.jar:$T/cls" InteropKt "$(awk '/PORT/{print $2}' "$T/mac.txt")" > "$T/phone.txt"; wait $P
same() { diff <(grep SENT "$T/$1" | cut -d' ' -f2- | sort) <(grep GOT "$T/$2" | cut -d' ' -f2- | sort); }
same phone.txt mac.txt && same mac.txt phone.txt && cat "$T/mac.txt" && echo "INTEROP PASS"
