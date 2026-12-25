#!/usr/bin/env bash
# Builds this bridge for the JVM of this computer (Linux), so that the app's own Kotlin code runs against the real Go code
# in a unit test, without a phone: BackupBridgeTest (app/src/test) is skipped until this has run, and says so when it ran
# before bridge.go last changed. Nothing here ships.
#
# gobind writes the same glue gomobile bind puts into the AAR; only Android's logging is replaced, and the files lose the
# _android in their names, by which Go would leave them out. The Java side is the AAR's own (app/libs), so run this for the
# bridge.go that AAR was built from. Needs what build-aar.sh needs but the NDK, a host C compiler, and no network.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$HERE"
export GOTOOLCHAIN=local GOPROXY=off CGO_ENABLED=1
: "${JAVA_HOME:?set JAVA_HOME to a JDK}"
GOBIND="$(go list -f '{{.Target}}' golang.org/x/mobile/cmd/gobind)"
[ -x "$GOBIND" ] || { echo "ERROR: gobind not found, see README.md (Prerequisites)" >&2; exit 1; }

OUT="$HERE/desktop"
WORK="$(mktemp -d)"
trap 'rm -rf "${WORK:?}"' EXIT
mkdir -p "$OUT" "$WORK/inc/android"
"$GOBIND" -lang=go,java -outdir="$WORK/glue" .
cd "$WORK/glue/src/gobind"
for file in *_android.*; do mv "$file" "${file/_android/_desktop}"; done
sed -i 's/_android\.h"/_desktop.h"/' ./*.h ./*.c ./*.go
sed -i 's/^\/\/#cgo CFLAGS: -Werror/\/\/#cgo CFLAGS: -D__GOBIND_ANDROID__/; /^\/\/#cgo LDFLAGS: -llog/d' seq_desktop.go
sed -i 's/AttachCurrentThread(jvm, &env/AttachCurrentThread(jvm, (void**)\&env/' seq_desktop.c
cat >"$WORK/inc/android/log.h" <<'LOG'
#include <stdio.h>
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_FATAL 7
#define __android_log_print(level, tag, ...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#define __android_log_vprint(level, tag, format, args) vfprintf(stderr, format, args)
LOG
sed 's/^module .*/module desktop/' "$HERE/go.mod" >go.mod
printf '\nrequire me.proton.sync/gopenpgpbridge v0.0.0\nreplace me.proton.sync/gopenpgpbridge => %s\n' "$HERE" >>go.mod
cp "$HERE/go.sum" go.sum
CGO_CFLAGS="-I$JAVA_HOME/include -I$JAVA_HOME/include/linux -I$WORK/inc" \
    go build -mod=mod -trimpath -buildmode=c-shared -o "$OUT/libgojni.so" .
sha256sum "$HERE/bridge.go" | cut -d' ' -f1 >"$OUT/bridge.go.sha256"
echo "Built $OUT/libgojni.so. Now run the app's BackupBridgeTest."
