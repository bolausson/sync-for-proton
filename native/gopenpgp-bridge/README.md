# GopenPGP Android bridge

A gomobile binding of [GopenPGP](https://github.com/ProtonMail/gopenpgp), built here rather than
taken off the shelf. Produces `gopenpgpbridge.aar`, which the app consumes from `app/libs/`.

## Why this exists

BouncyCastle's OpenPGP layer does not implement the RFC 9980 post-quantum algorithms (public-key
IDs 30-36). Not in 1.80, and not on its `main` branch as of August 2026:
`PublicKeyAlgorithmTags` stops at `Ed448 = 28` and jumps to the experimental range at 100.

Proton began rolling out opt-in post-quantum protection in 2026. Those accounts get OpenPGP **v6**
keys using the composite algorithms, and BouncyCastle cannot even PARSE them:

```
IOException: unknown signature key algorithm: 30
  at org.bouncycastle.bcpg.SignaturePacket.parseV6
  at org.bouncycastle.openpgp.PGPSecretKeyRing.<init>
```

That fails before any passphrase is tried, so affected users cannot sign in at all.

## The -proton suffix is mandatory, and this is the trap

**Plain `gopenpgp v3.4.1` / `go-crypto v1.4.1` have NO post-quantum support either.** Their
`PublicKeyAlgorithm` constants stop at `Ed448 = 28`, exactly like BouncyCastle. Only the
**`-proton`** builds ship `openpgp/mldsa_eddsa` and `openpgp/mlkem_ecdh` and define:

```
PubKeyAlgoMldsa65Ed25519 = 30      PubKeyAlgoMlkem768X25519 = 35
PubKeyAlgoMldsa87Ed448   = 31      PubKeyAlgoMlkem1024X448  = 36
```

We shipped v1.9.0 against the plain builds on the assumption that "GopenPGP supports PQC", and the
sign-in still failed for post-quantum accounts, with:

```
gopenpgp: error in reading key ring: openpgp: invalid data: first packet was not a public/private key
```

which is what go-crypto returns after **skipping** a key packet whose algorithm it does not know, so
the next packet it hands back is a signature rather than the key. If you ever see that error on a
key that is definitely a key, suspect the pin.

`build-aar.sh` now refuses to build unless the pin is a `-proton` build containing the PQC packages,
and runs `go test` first. `pqc_test.go` generates a real v6 ML-DSA key and drives it through the
bridge, so the claim is tested rather than assumed.

## Licensing: read before adding dependencies

| Artefact | Licence | Usable here? |
|---|---|---|
| `github.com/ProtonMail/gopenpgp` (source) | **MIT** | **Yes** (what we build against) |
| `me.proton.crypto:android-golib` (prebuilt AAR) | **GPLv3** | **No** |
| `me.proton.core:crypto-android` | **GPLv3** | **No** |

Linking either GPLv3 artefact would oblige us to publish the app under
GPLv3. Building our own binding from the MIT source is precisely what keeps that clean. **Do not
"simplify" this by depending on Proton's prebuilt AAR.**

## Prerequisites

Go, a JDK with `javac`, an Android SDK with the NDK below, and gomobile and gobind built from the
x/mobile that `go.mod` pins. The build runs on Linux (since 2.2.10, see "No path of the build machine"
below): install Go and a JDK with your package manager and export `ANDROID_HOME` (an SDK with
sdkmanager) and `JAVA_HOME`; the script picks the Linux NDK tools itself. On Windows (Git Bash, with
Android Studio's paths as the script's defaults) `./build-aar.sh --verify` checks the pins and the tools,
and a build stops before it starts.

```bash
sdkmanager --sdk_root="$ANDROID_HOME" "ndk;27.3.13750724"   # several GB
# From THIS directory: go install takes the x/mobile version from go.mod and works offline.
go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
```

- `go install` puts both into `$(go env GOBIN)`, else `$(go env GOPATH)/bin`, where build-aar.sh looks
  for them. It refuses a gomobile or gobind built from another x/mobile version: they write the binding
  glue. `go install ...@<version>` from another directory also works, but needs the Go module proxy even
  when the module cache holds that version (with `GOPROXY=off` it stops at "loading deprecation ...
  module lookup disabled").
- **Do not run `gomobile init`.** `gomobile bind` does not need it, and it replaces gobind with
  `gobind@latest` from the network.

## Building

```bash
./build-aar.sh --verify     # check the pins and the tools, build nothing
./build-aar.sh              # build gopenpgpbridge.aar and print its SHA-256
cp gopenpgpbridge.aar ../../app/libs/
```

**The build needs the Go module proxy** (`GOPROXY` as Go sets it, network reachable), even with every
module of the bridge in the cache: `gomobile bind` lists the bridge's whole module graph to write the
go.mod of a temporary module of its own, and tidies that module, which takes the go.mod of modules the
bridge never builds (test-only dependencies of its dependencies). Offline, gomobile goes on with an empty
go.mod and stops at the misleading `go mod tidy failed ... missing module declaration`; build-aar.sh asks
`go list -m all` first and stops with a message that says so.

After the build, build-aar.sh checks the AAR itself:

- each ABI's `libgojni.so` is 16 KB aligned;
- each links go-crypto and gopenpgp at the pins, and every module it links (`go version -m`, version and
  hash) is one go.sum pins: gomobile's temporary module is tidied online, so this is where a module it
  resolved differently would show;
- go.mod and go.sum did not change;
- no library holds a path of the build machine: each records this module's directory as `/dev/fd/9`
  (below), and neither this directory's path nor one into a home folder is anywhere in its bytes;
- the Java API gobind made (`javap` of `bridge.Bridge`, `KeyRing`, `SessionKey`, `EncryptedMessage`)
  is the one of the AAR in `app/libs`; a difference is printed, not refused, since an API change can be
  meant, and the Kotlin side then has to follow it.

**No path of the build machine (2.2.10).** `gomobile bind` builds in a temporary module of its own, whose
go.mod replaces this module by its directory, as `go list -m -json` names it, and Go records that
replacement in each library's build info (`go version -m` shows `=> <directory>`). `-trimpath` does not
remove it: it keeps the source files' paths out, not a replacement's directory. So every AAR up to the
2.2.10 rebuild carried the path to this folder on the machine that built it (its user folder and the
repository's name), and its bytes depended on where the repository was checked out. Go names the
directory it runs in after `$PWD`, so build-aar.sh opens this directory as file descriptor 9 and runs
gomobile from `/dev/fd/9`, which every process of the build inherits: the libraries record
`=> /dev/fd/9` wherever they are built. That needs Linux, where `/dev/fd` is `/proc/self/fd`; where Go
does not see the directory under that name (Windows), the script stops before it builds anything.

A new AAR changes the crypto binary of the app: run the app's unit tests and a sign-in and sync on a
device with a v4 account and with a post-quantum account before it ships.

## Reproducibility

Everything is pinned, and the script refuses to run if the pins drift:

- `go.mod` pins **gopenpgp v3.4.1-proton** and **go-crypto v1.4.1-proton** (go-crypto does the actual OpenPGP work; the `-proton` suffix carries PQC)
- `go.mod` also pins golang.org/x/crypto at v0.54.0, the version `gomobile bind` links: it builds in a module of
  its own and resolved a newer x/crypto than the bridge needs, so the pin keeps `go test` on what ships
- `go.sum` pins their hashes; the script runs `go mod verify` and aborts on a mismatch
- The NDK version, `-androidapi`, and the ABI list are constants at the top of the script
- gomobile and gobind must be built from the x/mobile in `go.mod`; the script reads their build info and refuses others
- The build runs with `GOTOOLCHAIN=local`: the Go on PATH builds, never one a go.mod line would fetch
- Each build prints the AAR's SHA-256. The AAR in app/libs is the 2.3.2 build (2026-12-25: B-047's password
  archives as streams), made on Linux with Go 1.27.4, NDK
  27.3.13750724 and `-trimpath`, from `/dev/fd/9`; its SHA-256 is in app/libs/gopenpgpbridge.aar.sha256. The same
  machine built the bytes of the 2.2.10 AAR (2026-12-19) again from its unchanged source just before. A rebuild with
  another Go version or NDK does not, so compare the module versions instead: `go version -m` on an extracted
  `jni/<abi>/libgojni.so` lists every module and its hash, and the script checks each against go.sum

Bump the pins deliberately, in their own commit. Afterwards run `go test ./...` here,
`./gradlew testDirectDebugUnitTest` at the top of the repository, and a sign-in and sync on a
device with a v4 account and with a post-quantum account. This is crypto, and a silent dependency
bump is not acceptable.

## Design

gomobile can only bind a restricted subset of Go types, so every exported signature is flat:
`string`, `[]byte`, `int`, `bool`, `error`, a bound struct pointer, or one of the two one-method interfaces of the
password archives.

The façade exposes **crypto primitives only**. All Proton-specific orchestration (which key
belongs to which address, calendar key maps, caching, key-ring lifetime) stays in Kotlin's
`KeyManager`, which already works and is proven in the field. That split keeps this module small
enough to review as security-relevant code, and keeps the risky part of the migration confined to
swapping primitives rather than rewriting logic.

### Bound surface

| Type | Purpose |
|---|---|
| `Bridge` (package funcs) | version, key metadata, session-key construction and use |
| `KeyRing` | a handle to unlocked private keys or public keys; decrypt, encrypt, sign, verify |
| `SessionKey` | the symmetric key that encrypts a body, shared across recipients |
| `EncryptedMessage` | the two halves of a PGP message: `KeyPacket()` and `DataPacket()` |
| `PasswordWriter`, `PasswordReader` | the local backup archives, encrypted and decrypted with a passphrase as a stream |
| `ByteSink`, `ByteSource` | the archive's encrypted side, implemented in Kotlin |

### Password archives are streams (2.3.2, B-047)

`EncryptWithPassword` and `DecryptWithPassword` took and gave whole archives, up to four copies at once with the Java side's,
and a large backup failed for want of memory. The writer and the reader hold one chunk. The format did not change:
`password_stream_test.go` opens the archives of the old functions (kept there) with the new ones and the other way round, and
both ways with gpg where it is installed. **A message is whole only when `Read` has returned none**: the integrity packet comes
last, so a caller keeps what it reads aside until then.

- A message that was never encrypted (`gpg --store`) is refused; the old functions opened it with any passphrase.
- The passphrase is hashed over 65,011,712 octets, the most OpenPGP has, where ProtonV1 takes 65,536 (`passphraseCount`). The
  count stands in the file, so the old functions and gpg open such archives.
- Text in front of an armored archive, a mail's head say, is skipped however long it is.
- **An object that implements `ByteSink` or `ByteSource` must not know the one that holds the `PasswordWriter` or
  `PasswordReader`**: a cycle across the two garbage collectors is never collected, and keeps the session key.

`desktop-jvm.sh` builds the bridge for the JVM of a Linux computer; the app's `BackupBridgeTest` then runs the Kotlin side of
the archives over it, the way across included, without a phone. It is skipped where the script has not run.

### Session keys and Proton's split model

Proton does not store a PGP message as one blob. It splits it into a **key packet** (the PKESK,
wrapping the session key to one recipient) and a **data packet** (the SEIPD ciphertext), stored in
separate API fields. Sharing an event means re-wrapping the *same* session key per attendee: one
data packet, N key packets.

GopenPGP models this natively (`BinaryKeyPacket`/`BinaryDataPacket`, `DecryptSessionKey`,
`EncryptSessionKey`). The BouncyCastle implementation had no equivalent and hand-rolled it: a PKESK
parser, RFC 6637 X25519 agreement, the KDF, and RFC 3394 AES unwrapping, roughly 100 lines of
packet arithmetic. Replacing that with a library call is the single largest correctness win of this
migration, and it is why the bridge exposes session keys as a first-class type.

## Tests

`bridge_test.go` covers every exported primitive through the façade: round trips, the split model,
session-key reuse across recipients, detached signatures (including the negative cases: tampered
data, wrong signer), multi-key routing by key packet, and safe behaviour on a closed ring.

```bash
go test ./...
go test -race ./...     # what build-aar.sh runs where cgo has a host C compiler
```

They test **through the bridge API**, not against GopenPGP directly: what can break here is this
façade's own wiring (a builder configured wrong, a key packet returned where a data packet was
meant), not the library underneath. A Go test runs in a second where a device round trip costs
minutes, so this is the first gate for any change to `bridge.go`.

### Closing a ring wipes post-quantum keys too (2.2.10, B-113)

`KeyRing.Close()` used to rely on gopenpgp's `ClearPrivateParams`, which has no case for the RFC 9980 composite keys
and returned without touching them: a closed v6 ring kept its Ed25519/X25519 halves, its ML-DSA and ML-KEM seeds and
circl's expanded ML-DSA and ML-KEM keys on the heap. `pqc_wipe.go` now zeroes them first. circl keeps the ML-KEM secret
vector behind an unexported pointer, so the wipe finds it by reflection and checks its exact type first.
`pqc_wipe_test.go` looks at the key objects before and after `Close()`, for all four composite algorithms: **a
circl or go-crypto bump that changes these layouts fails it, and build-aar.sh then refuses to build.** Re-check
`pqc_wipe.go` against the new layout instead of deleting the test. Copies go-crypto makes while unlocking a key (the
decrypted key packet body) and short-lived buffers are out of any Close's reach, for v4 keys as much as v6 ones.

The wipe zeroes secrets only, never a pointer: circl's ML-KEM key keeps its pointers to the IND-CPA keys and its public
hash, and only the secret vector they point to and the rejection secret `z` are zeroed. The first 2.2.10 version
assigned the zero key, which set those pointers to nil (`TestWipeLeavesCirclsPointersInPlace`; the types whose zero
value the wipe does assign are checked to hold no pointer, `TestZeroedCirclKeysHoldNoPointers`).

### A ring is closed only when nothing runs on it (2.2.10, B-113)

The wipe zeroes key memory in place, and KeyManager closes rings a sync may be using: at account removal (on the main
thread, while a sync thread can be inside a decryption), at a backup import that replaces an account, and when a
calendar's encryption key is replaced. Under a running operation the wipe crashed the app on a post-quantum key (a nil
pointer in circl's key; gomobile does not recover a Go panic) and handed back signatures made with half-zeroed keys as
valid ones, on v4 keys too. So `KeyRing` counts its running operations: every method reaches the keys only between
`use` and `done`, and `Close` wipes at once when nothing runs, else the last running operation wipes as it ends.
`Close` never waits, and calls that start after it fail with "key ring is closed", as before. `AddKey` grows a copy of
the key list instead of appending in place, so an operation keeps the list it started with.
`ring_close_test.go` holds the ring to this: a deterministic Close during an operation, Close raced against decryption
and signing (no panic, no invalid signature, every refusal "key ring is closed"), AddKey under a running operation, and
a key that finishes unlocking after Close. Run `go test -race` after any change to the ring.

`session_v6_test.go` pins what the app relies on for v6 key packets (an AEAD session key written under as SEIPDv2,
through the handle `DecryptSessionKey` returns) and for the sender's own copy on a post-quantum address (v3 key packet,
SEIPDv1, AES-256), both through the existing API.

## Size

About 12.8 MB (the size build-aar.sh prints) for `arm64-v8a` + `armeabi-v7a` + `x86_64` (~5 MB of
native code per ABI after stripping, mostly the Go runtime). The direct APK is universal, so it carries
all three ABIs in full; Play's App Bundle is split per device.

## Gotchas

- **`tools.go` must stay.** Nothing imports `x/mobile`, so `go mod tidy` prunes it and the next
  build fails with `missing golang.org/x/mobile dependency`. The `//go:build tools` tag keeps it
  out of the real build.
- **PATH entries must be POSIX form** in bash. A Windows-style `C:/...` contains a colon, which
  bash reads as a PATH separator; `javac` then silently vanishes and gomobile fails late.
