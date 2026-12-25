#!/usr/bin/env bash
# Build the GopenPGP Android bridge AAR, reproducibly.
#
# Everything this produces is pinned: go.mod fixes the dependency versions and go.sum fixes their
# hashes, so a rebuild from the same commit yields the same crypto. Run with --verify to check the
# pins without building.
#
# Why we build this ourselves rather than taking Proton's prebuilt artefact: GopenPGP is MIT, but
# me.proton.crypto:android-golib and me.proton.core:crypto-android are GPLv3, which this app cannot
# link against. See native/gopenpgp-bridge/README.md.
#
# Prerequisites (see README for install commands):
#   Go, gomobile + gobind built from go.mod's x/mobile (go install from this directory), Android NDK,
#   and a JDK with javac. The bind step needs the Go module proxy (see "gomobile bind" below).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$HERE"

# --- Pins. Bump deliberately, never incidentally. ---------------------------------------------
GOPENPGP_VERSION="v3.4.1-proton"   # github.com/ProtonMail/gopenpgp/v3
GO_CRYPTO_VERSION="v1.4.1-proton"  # go-crypto: ONLY the -proton builds carry RFC 9980 PQC
NDK_VERSION="27.3.13750724"        # r27d LTS. Deliberately not a release candidate.
ANDROID_API="29"                   # must match minSdk in app/build.gradle.kts
ABIS="android/arm64,android/arm,android/amd64"   # arm64-v8a, armeabi-v7a, x86_64
OUT="gopenpgpbridge.aar"

# --- Toolchain ---------------------------------------------------------------------------------
# The build runs on Linux (2.2.10: see "No path of this machine" below; Windows stops there). Set
# ANDROID_HOME and JAVA_HOME and put go and javac on PATH yourself; gomobile and gobind are looked up
# where go install puts them. The defaults below are Android Studio's on Windows, where --verify runs.
: "${ANDROID_HOME:=${LOCALAPPDATA:?set ANDROID_HOME to your Android SDK directory}/Android/Sdk}"
: "${JAVA_HOME:=C:/Program Files/Android/Android Studio/jbr}"
export ANDROID_HOME JAVA_HOME
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/$NDK_VERSION}"
# NOTE: PATH entries must be POSIX form. A Windows-style "C:/..." contains a colon, which bash
# reads as a PATH separator, and javac silently disappears.
export PATH="/c/Program Files/Android/Android Studio/jbr/bin:$HOME/go/bin:$PATH"
# The Go on PATH builds, never one a go.mod's go or toolchain line would fetch: the AAR's bytes depend on it.
export GOTOOLCHAIN=local

fail() { echo "ERROR: $*" >&2; exit 1; }

command -v go       >/dev/null || fail "go not found"
# Where go install puts gomobile and gobind (GOBIN, else the first GOPATH entry's bin), as go list reports it.
GOBIND_TARGET="$(go list -f '{{.Target}}' golang.org/x/mobile/cmd/gobind 2>/dev/null)" || GOBIND_TARGET=""
if [ -n "$GOBIND_TARGET" ]; then
    if command -v cygpath >/dev/null; then GOBIND_TARGET="$(cygpath -u "$GOBIND_TARGET")"; fi
    PATH="$(dirname "$GOBIND_TARGET"):$PATH"
    export PATH
fi
# gomobile and gobind must be the x/mobile go.mod pins: they write the binding glue. Installed from this directory,
# go install takes that version from go.mod and works offline; "go install ...@version" elsewhere needs the module
# proxy (with GOPROXY=off it stops at "loading deprecation ... module lookup disabled").
X_MOBILE_VERSION="$(awk '{ sub(/\r$/, "") } $1 == "golang.org/x/mobile" { print $2 }' go.mod)"
[ -n "$X_MOBILE_VERSION" ] || fail "go.mod does not require golang.org/x/mobile (tools.go keeps it there)"
for tool in gomobile gobind; do
    command -v "$tool" >/dev/null || fail "$tool not found. Install both from this directory: go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind"
    built="$(go version -m "$(command -v "$tool")" 2>/dev/null | awk '($1 == "mod" || $1 == "dep") && $2 == "golang.org/x/mobile" { print $3 }')" || built=""
    [ "$built" = "$X_MOBILE_VERSION" ] || fail "$tool is built from x/mobile ${built:-of an unknown version}, go.mod pins $X_MOBILE_VERSION: reinstall it from this directory (go install golang.org/x/mobile/cmd/$tool)"
done
command -v javac    >/dev/null || fail "javac not found: check JAVA_HOME and the PATH note above"
[ -d "$ANDROID_NDK_HOME" ] || fail "NDK not found at $ANDROID_NDK_HOME"

# --- Verify the pins actually match what is checked in ----------------------------------------
grep -q "gopenpgp/v3 $GOPENPGP_VERSION\$"   go.mod || fail "go.mod does not pin gopenpgp $GOPENPGP_VERSION"
grep -Eq "go-crypto $GO_CRYPTO_VERSION( |\$)" go.mod || fail "go.mod does not pin go-crypto $GO_CRYPTO_VERSION"

echo "gopenpgp   $GOPENPGP_VERSION"
echo "go-crypto  $GO_CRYPTO_VERSION"
echo "NDK        $NDK_VERSION"
echo "minSdk     $ANDROID_API"
echo "ABIs       $ABIS"
echo "x/mobile   $X_MOBILE_VERSION (gomobile, gobind)"

if [ "${1:-}" = "--verify" ]; then
    echo "Pins verified. No build requested."
    exit 0
fi

# Fail rather than silently re-resolving: go.sum is the integrity guarantee for crypto code.
go mod verify >/dev/null || fail "go mod verify failed: dependency hashes do not match go.sum"
# Nothing below may change the pins; checked again after the build.
PINS="$(sha256sum go.mod go.sum)"

# The "-proton" suffix is NOT cosmetic and must not be "tidied" to a plain version.
# Plain go-crypto v1.4.1 stops at Ed448 (28) and has no RFC 9980 post-quantum algorithms at all,
# exactly like BouncyCastle. Only the -proton builds ship openpgp/mldsa_eddsa and openpgp/mlkem_ecdh.
# Shipping the plain build silently reintroduces the bug this whole binding exists to fix: a
# post-quantum key failed with "first packet was not a public/private key", which is what
# go-crypto returns after skipping a key packet whose algorithm it does not recognise.
case "$GO_CRYPTO_VERSION" in
    *-proton) ;;
    *) fail "go-crypto must be a -proton build; $GO_CRYPTO_VERSION has no PQC support" ;;
esac
grep -q "mldsa_eddsa" "$(go env GOMODCACHE)/github.com/!proton!mail/go-crypto@$GO_CRYPTO_VERSION/openpgp/packet/packet.go" 2>/dev/null     || ls "$(go env GOMODCACHE)/github.com/!proton!mail/go-crypto@$GO_CRYPTO_VERSION/openpgp/mldsa_eddsa" >/dev/null 2>&1     || fail "go-crypto $GO_CRYPTO_VERSION does not contain the PQC packages"
echo "PQC        RFC 9980 algorithms present (verified in go-crypto $GO_CRYPTO_VERSION)"

# Belt and braces: the Go tests assert the algorithm IDs and round-trip a generated v6 ML-DSA key.
# Under the race detector where cgo has a host C compiler for it (2.2.10): KeyRing is shared between
# threads and closed under running syncs, and ring_close_test.go races Close against them.
if [ "$(go env CGO_ENABLED)" = "1" ] && command -v "$(go env CC)" >/dev/null 2>&1; then
    go test -race ./... >/dev/null || fail "go tests failed (race detector on): refusing to build the AAR"
else
    echo "  WARNING: no host C compiler for the race detector; running the Go tests without -race"
    go test ./... >/dev/null || fail "go tests failed: refusing to build an AAR that may not read PQC keys"
fi

# gomobile bind lists this module's whole module graph (go list -m all) to write the go.mod of a
# temporary module of its own, and tidies that module. Both need the go.mod of every module in the
# graph: from the module cache, else the Go module proxy. Without them gomobile goes on with an empty
# go.mod and stops at "go mod tidy failed ... missing module declaration", so ask the same question
# here first and say what it means.
go list -m all >/dev/null 2>&1 || fail "go list -m all failed: gomobile bind needs every module of the graph, and the module cache lacks some. Run this with the Go module proxy reachable (GOPROXY is $(go env GOPROXY))"

# --- No path of this machine in the libraries (2.2.10) ----------------------------------------
# gomobile bind builds in a temporary module of its own, whose go.mod replaces this module by its
# directory as `go list -m -json` names it, and Go records that replacement in the build info of every
# libgojni.so (`go version -m` shows "=> <directory>"). -trimpath leaves it alone: it keeps the source
# files' paths out, not a replacement's directory. So every AAR up to 2.2.10's rebuild carried the
# build machine's path to this folder (its home folder and the repository's name). Go names the
# directory it runs in after $PWD, so gomobile runs from SRC_ALIAS, this directory opened as file
# descriptor 9, which every process of the build inherits: each library records "=> /dev/fd/9", the
# same on every machine and wherever the repository is checked out. On Linux, where /dev/fd is
# /proc/self/fd; where Go does not see the alias (Windows), this stops before anything is built.
SRC_ALIAS="/dev/fd/9"
exec 9<"$HERE"
SEEN="$( (cd "$SRC_ALIAS" 2>/dev/null && [ -f go.mod ] && go list -m -f '{{.Dir}}') 2>/dev/null)" || SEEN=""
[ "$SEEN" = "$SRC_ALIAS" ] || fail "Go does not see this directory as $SRC_ALIAS here (it says '${SEEN:-nothing}'), so the AAR would record this machine's path to it: build on Linux"

echo "Building $OUT ..."
# 16 KB page alignment is MANDATORY, not an optimisation. gomobile links at the old 4 KB default
# (0x1000), and Android then refuses the library on 16 KB-page devices: Android 15+ surfaces it as
# "This app is not 16 KB compatible, ELF alignment check failed", and Google Play rejects such
# uploads. Caught on a real device before release; without this flag the whole GopenPGP route is
# unshippable. Verified below. -trimpath keeps the source files' paths out of the library.
(cd "$SRC_ALIAS" && gomobile bind -trimpath -target="$ABIS" -androidapi "$ANDROID_API" \
    -ldflags="-extldflags=-Wl,-z,max-page-size=16384" \
    -o "$HERE/$OUT" .)
exec 9<&-

# Refuse to hand over an AAR that would be rejected on device.
case "$(uname -s)" in
    Linux*)  NDK_HOST="linux-x86_64";   EXE="" ;;
    Darwin*) NDK_HOST="darwin-x86_64";  EXE="" ;;
    *)       NDK_HOST="windows-x86_64"; EXE=".exe" ;;
esac
READELF="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$NDK_HOST/bin/llvm-readelf$EXE"
TMPD="$(mktemp -d)"
trap 'rm -rf "$TMPD"' EXIT
# Extract everything: this unzip does not reliably honour a 'jni/*' member filter.
unzip -o -q "$OUT" -d "$TMPD/new"
LIBS=("$TMPD"/new/jni/*/libgojni.so)
IFS=, read -ra TARGETS <<<"$ABIS"
[ "${#LIBS[@]}" -eq "${#TARGETS[@]}" ] && [ -f "${LIBS[0]}" ] || fail "$OUT does not hold a libgojni.so for each of $ABIS"
if [ -x "$READELF" ]; then
    for so in "${LIBS[@]}"; do
        abi="$(basename "$(dirname "$so")")"
        align="$("$READELF" -lW "$so" | awk '/LOAD/{print $NF}' | sort -u | tail -1)"
        [ "$align" = "0x4000" ] || fail "$abi is aligned $align, expected 0x4000 (16 KB)"
        echo "  $abi 16 KB aligned ($align)"
    done
else
    echo "  WARNING: llvm-readelf not found; 16 KB alignment NOT verified"
fi

# Every module linked into the libraries must be one go.sum pins, version and hash. gomobile builds
# in its own temporary module, tidied online, so this is where a module it resolved differently
# shows (it once linked another golang.org/x/crypto, before go.mod pinned it).
linked_version() { go version -m "$1" | awk -v module="$2" '$1 == "dep" && $2 == module { print $3 }'; }
for so in "${LIBS[@]}"; do
    abi="$(basename "$(dirname "$so")")"
    [ "$(linked_version "$so" github.com/ProtonMail/go-crypto)" = "$GO_CRYPTO_VERSION" ] || fail "$abi does not link go-crypto $GO_CRYPTO_VERSION"
    [ "$(linked_version "$so" github.com/ProtonMail/gopenpgp/v3)" = "$GOPENPGP_VERSION" ] || fail "$abi does not link gopenpgp $GOPENPGP_VERSION"
    while read -r module version hash; do
        tr -d '\r' <go.sum | grep -qxF "$module $version $hash" || fail "$abi links $module $version ($hash), which go.sum does not pin"
    done < <(go version -m "$so" | awk '$1 == "dep" && $4 ~ /^h1:/ { print $2, $3, $4 }')
    echo "  $abi links only modules go.sum pins"
done
[ "$(sha256sum go.mod go.sum)" = "$PINS" ] || fail "go.mod or go.sum changed during the build: review it (git diff -- go.mod go.sum) before using $OUT"

# No path of this machine in any library (see "No path of this machine" above): this module recorded
# as SRC_ALIAS, and neither this directory's path nor one into a home folder anywhere in the bytes.
HOME_PATH='/home/[a-z_][A-Za-z0-9_.-]*/|/Users/[A-Za-z][A-Za-z0-9_.-]*/|[A-Za-z]:[\\/]+Users[\\/]'
HERE_REAL="$(cd "$HERE" && pwd -P)"
for so in "${LIBS[@]}"; do
    abi="$(basename "$(dirname "$so")")"
    recorded="$(go version -m "$so" | awk '$1 == "=>" { print $2 }' | sort -u)"
    [ "$recorded" = "$SRC_ALIAS" ] || fail "$abi records this module's directory as '${recorded:-nothing}', expected $SRC_ALIAS"
    for path in "$HERE" "$HERE_REAL"; do
        if grep -aqF -- "$path" "$so"; then fail "$abi holds this directory's path ($path)"; fi
    done
    home="$(LC_ALL=C grep -aoE "$HOME_PATH" "$so" | sort -u | head -3 | tr '\n' ' ' || true)"
    [ -z "$home" ] || fail "$abi holds a path into a home folder: $home"
    echo "  $abi holds no path of this machine (this module recorded as $SRC_ALIAS)"
done

# The Java API gobind made, against the AAR the app uses now. A change that only touches unexported
# Go code (2.2.10's ring count, say) must leave it as it was. Reported, not enforced: an API change
# can be meant, and then the Kotlin side has to follow it.
CURRENT="../../app/libs/$OUT"
if [ -f "$CURRENT" ] && command -v javap >/dev/null; then
    unzip -o -q "$CURRENT" -d "$TMPD/current"
    # Every class of the package gobind made public, by each AAR's own list: a new one or one that is gone shows too.
    bound_api() { unzip -Z1 "$1/classes.jar" 'bridge/*.class' | grep -v '\$' | sort | sed 's/\.class$//; s,/,.,g' | xargs javap -cp "$1/classes.jar"; }
    if diff <(bound_api "$TMPD/current") <(bound_api "$TMPD/new") >"$TMPD/api.diff"; then
        echo "  Java API as in app/libs/$OUT"
    else
        cat "$TMPD/api.diff"
        echo "  NOTE: the Java API differs from app/libs/$OUT (above); the Kotlin side must match it"
    fi
else
    echo "  WARNING: app/libs/$OUT or javap not found; Java API NOT compared"
fi

echo
ls -la "$OUT" | awk '{printf "%s  %.1f MB\n", $9, $5/1048576}'
echo "SHA-256: $(sha256sum "$OUT" | cut -d' ' -f1)"
echo
echo "Install into the app with:  cp $OUT ../../app/libs/"
