// Tests for the post-quantum wipe on Close (2.2.10, B-113, pqc_wipe.go).
//
// gopenpgp's ClearPrivateParams returned without touching an RFC 9980 composite key, so a closed v6 ring kept every
// secret of the key on the heap. These tests look at the key objects themselves before and after Close, so they fail
// the build (build-aar.sh runs go test) if a dependency bump changes a layout the wipe relies on.
package bridge

import (
	"bytes"
	"reflect"
	"testing"

	"github.com/ProtonMail/go-crypto/openpgp/ecdh"
	"github.com/ProtonMail/go-crypto/openpgp/mldsa_eddsa"
	"github.com/ProtonMail/go-crypto/openpgp/mlkem_ecdh"
	"github.com/ProtonMail/go-crypto/openpgp/packet"
	openpgp "github.com/ProtonMail/go-crypto/openpgp/v2"
	"github.com/ProtonMail/gopenpgp/v3/constants"
	"github.com/ProtonMail/gopenpgp/v3/crypto"
	"github.com/ProtonMail/gopenpgp/v3/profile"
	"github.com/cloudflare/circl/kem/mlkem/mlkem1024"
	"github.com/cloudflare/circl/kem/mlkem/mlkem768"
	"github.com/cloudflare/circl/pke/kyber/kyber1024"
	"github.com/cloudflare/circl/pke/kyber/kyber768"
	"github.com/cloudflare/circl/sign/mldsa/mldsa65"
	"github.com/cloudflare/circl/sign/mldsa/mldsa87"
)

// newPqcKeyAt mints a locked armored post-quantum key at a security level: standard is ML-DSA-65+Ed25519 with an
// ML-KEM-768+X25519 subkey (what Proton's opt-in makes), high is ML-DSA-87+Ed448 with ML-KEM-1024+X448.
func newPqcKeyAt(t *testing.T, name string, security int8) string {
	t.Helper()
	pgp := crypto.PGPWithProfile(profile.PQC())
	key, err := pgp.KeyGeneration().AddUserId(name, name+"@example.test").New().GenerateKeyWithSecurity(security)
	if err != nil {
		t.Fatalf("generate PQC key: %v", err)
	}
	locked, err := pgp.LockKey(key, []byte(testPassphrase))
	if err != nil {
		t.Fatalf("lock PQC key: %v", err)
	}
	armored, err := locked.Armor()
	if err != nil {
		t.Fatalf("armor PQC key: %v", err)
	}
	return armored
}

func allZero(b []byte) bool {
	for _, x := range b {
		if x != 0 {
			return false
		}
	}
	return true
}

// pqcSecrets holds references to every secret object of one opened v6 key, taken before Close, so the test can look at
// the very memory Close is meant to clear.
type pqcSecrets struct {
	signEc, signSeed []byte
	signExpanded     reflect.Value // the circl ML-DSA private key (a struct, no pointers)
	kemEc, kemSeed   []byte
	kemExpanded      reflect.Value // the circl ML-KEM private key: its secret z, its pointers sk and pk, the public hpk
	kemInner         reflect.Value // the IND-CPA key it points to, which holds the secret vector
}

func secretsOf(t *testing.T, entity *openpgp.Entity) pqcSecrets {
	t.Helper()
	sign, ok := entity.PrivateKey.PrivateKey.(*mldsa_eddsa.PrivateKey)
	if !ok {
		t.Fatalf("primary key is %T, want an ML-DSA composite key", entity.PrivateKey.PrivateKey)
	}
	if len(entity.Subkeys) != 1 {
		t.Fatalf("%d subkeys, want 1", len(entity.Subkeys))
	}
	kem, ok := entity.Subkeys[0].PrivateKey.PrivateKey.(*mlkem_ecdh.PrivateKey)
	if !ok {
		t.Fatalf("subkey is %T, want an ML-KEM composite key", entity.Subkeys[0].PrivateKey.PrivateKey)
	}
	// Found independently of innerCPAKey, so the test does not take the wipe's own word for where the vector is.
	inner := reflect.ValueOf(kem.SecretMlkem).Elem().FieldByName("sk")
	if !inner.IsValid() || inner.Kind() != reflect.Pointer || inner.IsNil() {
		t.Fatalf("circl's ML-KEM key %T has no sk pointer any more: re-check pqc_wipe.go", kem.SecretMlkem)
	}
	if z := reflect.ValueOf(kem.SecretMlkem).Elem().FieldByName("z"); !z.IsValid() || z.Type() != reflect.TypeFor[[32]byte]() {
		t.Fatalf("circl's ML-KEM key %T has no z [32]byte any more: re-check pqc_wipe.go", kem.SecretMlkem)
	}
	return pqcSecrets{
		signEc:       sign.SecretEc,
		signSeed:     sign.SecretMldsaSeed,
		signExpanded: reflect.ValueOf(sign.SecretMldsa).Elem(),
		kemEc:        kem.SecretEc,
		kemSeed:      kem.SecretMlkemSeed,
		kemExpanded:  reflect.ValueOf(kem.SecretMlkem).Elem(),
		kemInner:     inner.Elem(),
	}
}

func (s pqcSecrets) check(t *testing.T, wantZero bool) {
	t.Helper()
	for name, zero := range map[string]bool{
		"Ed25519/Ed448 half":        allZero(s.signEc),
		"ML-DSA seed":               allZero(s.signSeed),
		"expanded ML-DSA key":       s.signExpanded.IsZero(),
		"X25519/X448 half":          allZero(s.kemEc),
		"ML-KEM seed":               allZero(s.kemSeed),
		"ML-KEM rejection secret z": s.kemExpanded.FieldByName("z").IsZero(),
		"ML-KEM secret vector (sk)": s.kemInner.IsZero(),
	} {
		if zero != wantZero {
			if wantZero {
				t.Errorf("%s still holds its secret after Close", name)
			} else {
				t.Errorf("%s is already zero before Close: the test would prove nothing", name)
			}
		}
	}
}

// TestCloseWipesPostQuantumKeys is B-113's case: every secret of a v6 key is zero once its ring is closed, at both
// security levels, so for all four composite algorithms.
func TestCloseWipesPostQuantumKeys(t *testing.T) {
	cases := []struct {
		name     string
		security int8
		sign     reflect.Type
		kem      reflect.Type
		inner    reflect.Type
	}{
		{"ML-DSA-65+Ed25519 / ML-KEM-768+X25519", constants.StandardSecurity,
			reflect.TypeFor[*mldsa65.PrivateKey](), reflect.TypeFor[*mlkem768.PrivateKey](), reflect.TypeFor[kyber768.PrivateKey]()},
		{"ML-DSA-87+Ed448 / ML-KEM-1024+X448", constants.HighSecurity,
			reflect.TypeFor[*mldsa87.PrivateKey](), reflect.TypeFor[*mlkem1024.PrivateKey](), reflect.TypeFor[kyber1024.PrivateKey]()},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			ring, err := NewKeyRing(newPqcKeyAt(t, "wipe", c.security), testPassphrase)
			if err != nil {
				t.Fatalf("NewKeyRing: %v", err)
			}
			entity := ring.kr.GetKeys()[0].GetEntity()
			sign := entity.PrivateKey.PrivateKey.(*mldsa_eddsa.PrivateKey)
			kem := entity.Subkeys[0].PrivateKey.PrivateKey.(*mlkem_ecdh.PrivateKey)
			if got := reflect.TypeOf(sign.SecretMldsa); got != c.sign {
				t.Fatalf("ML-DSA key is %v, want %v", got, c.sign)
			}
			if got := reflect.TypeOf(kem.SecretMlkem); got != c.kem {
				t.Fatalf("ML-KEM key is %v, want %v", got, c.kem)
			}
			secrets := secretsOf(t, entity)
			if got := secrets.kemInner.Type(); got != c.inner {
				t.Fatalf("ML-KEM inner key is %v, want %v", got, c.inner)
			}
			secrets.check(t, false)

			ring.Close()

			secrets.check(t, true)
		})
	}
}

// TestWipeReachesEveryPostQuantumKeyAndNoClassicalOne pins the count: both keys of a v6 key are wiped completely (a
// circl layout the wipe does not know would make innerCPAKey or clearRejectionSecret fail and the count drop),
// classical keys are left to gopenpgp's own ClearPrivateParams.
func TestWipeReachesEveryPostQuantumKeyAndNoClassicalOne(t *testing.T) {
	pqc := newTestRing(t, newPqcKey(t, "count"))
	defer pqc.Close()
	if got := wipePostQuantumKeys(pqc.kr); got != 2 {
		t.Errorf("wiped %d keys of a v6 key, want 2 (the ML-DSA primary and the ML-KEM subkey)", got)
	}
	classic := newTestRing(t, newTestKey(t, "classic"))
	defer classic.Close()
	if got := wipePostQuantumKeys(classic.kr); got != 0 {
		t.Errorf("wiped %d keys of a v4 key, want 0", got)
	}
}

// TestWipeLeavesCirclsPointersInPlace is review finding CRY-1 (2.2.10, B-113). The first version of the wipe assigned
// the zero ML-KEM key, which set circl's pointers to its IND-CPA keys to nil, and a decryption that already held the
// key (go-crypto's KeysById hands out this very pointer) dereferenced nil and crashed the whole app. Now only the
// secrets are zeroed: the pointers and the public hash stay, and a decryption with the wiped key fails cleanly. The
// ring's own count keeps every bridge call away from a wiped key (ring_close_test.go); this is the second line.
func TestWipeLeavesCirclsPointersInPlace(t *testing.T) {
	ring := newTestRing(t, newPqcKey(t, "pointers"))
	msg, err := ring.Encrypt("BEGIN:VCARD\r\nEND:VCARD")
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	read, err := packet.Read(bytes.NewReader(msg.KeyPacket()))
	if err != nil {
		t.Fatalf("read the key packet: %v", err)
	}
	keyPacket, ok := read.(*packet.EncryptedKey)
	if !ok {
		t.Fatalf("key packet is %T", read)
	}
	held := ring.kr.GetKeys()[0].GetEntity().Subkeys[0].PrivateKey
	expanded := reflect.ValueOf(held.PrivateKey.(*mlkem_ecdh.PrivateKey).SecretMlkem).Elem()
	sk, pk := expanded.FieldByName("sk").Pointer(), expanded.FieldByName("pk").Pointer()

	ring.Close()

	if got := expanded.FieldByName("sk").Pointer(); got == 0 || got != sk {
		t.Errorf("circl's pointer to the IND-CPA private key changed in the wipe: %#x, was %#x", got, sk)
	}
	if got := expanded.FieldByName("pk").Pointer(); got == 0 || got != pk {
		t.Errorf("circl's pointer to the IND-CPA public key changed in the wipe: %#x, was %#x", got, pk)
	}
	if expanded.FieldByName("hpk").IsZero() {
		t.Error("the public key hash was zeroed: the wipe wrote more than the secrets")
	}
	defer func() {
		if r := recover(); r != nil {
			t.Fatalf("decrypting with the wiped key panicked: %v", r)
		}
	}()
	if err := keyPacket.Decrypt(held, nil); err == nil {
		t.Error("the wiped key still opened the key packet")
	}
}

// TestZeroedCirclKeysHoldNoPointers guards the zero assignments in pqc_wipe.go (2.2.10, B-113): they clear every byte of
// circl's expanded ML-DSA keys and of its IND-CPA private keys, and must drop nothing an operation could dereference. A
// circl release that puts a pointer, slice, map, string or interface into one of these types fails here: re-check
// pqc_wipe.go then, as for its ML-KEM key, whose pointers the wipe leaves alone.
func TestZeroedCirclKeysHoldNoPointers(t *testing.T) {
	for _, typ := range []reflect.Type{
		reflect.TypeFor[mldsa65.PrivateKey](), reflect.TypeFor[mldsa87.PrivateKey](),
		reflect.TypeFor[kyber768.PrivateKey](), reflect.TypeFor[kyber1024.PrivateKey](),
	} {
		if !pointerFree(typ) {
			t.Errorf("%v holds a pointer now: assigning its zero value would drop it", typ)
		}
	}
}

// pointerFree reports whether a value of typ is plain data all through: numbers, booleans and arrays or structs of them.
func pointerFree(typ reflect.Type) bool {
	switch typ.Kind() {
	case reflect.Array:
		return pointerFree(typ.Elem())
	case reflect.Struct:
		for i := range typ.NumField() {
			if !pointerFree(typ.Field(i).Type) {
				return false
			}
		}
		return true
	case reflect.Bool, reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64,
		reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64,
		reflect.Float32, reflect.Float64, reflect.Complex64, reflect.Complex128:
		return true
	default:
		return false
	}
}

// TestCloseStillClearsTheClassicalKeysOfAMixedRing: a post-quantum account's ring holds v4 and v6 keys together. The
// wipe must not stand in the way of gopenpgp clearing the v4 ones.
func TestCloseStillClearsTheClassicalKeysOfAMixedRing(t *testing.T) {
	ring := newTestRing(t, newTestKey(t, "classic"))
	if err := ring.AddKey(newPqcKey(t, "quantum"), testPassphrase); err != nil {
		t.Fatalf("AddKey: %v", err)
	}
	v4 := ring.kr.GetKeys()[0].GetEntity()
	encryption, ok := v4.Subkeys[0].PrivateKey.PrivateKey.(*ecdh.PrivateKey)
	if !ok {
		t.Fatalf("v4 subkey is %T, want ECDH", v4.Subkeys[0].PrivateKey.PrivateKey)
	}
	v4Secret := encryption.D
	pqcSecrets := secretsOf(t, ring.kr.GetKeys()[1].GetEntity())
	if allZero(v4Secret) {
		t.Fatal("the v4 secret is zero before Close")
	}

	ring.Close()

	if !allZero(v4Secret) {
		t.Error("the v4 secret survived Close")
	}
	pqcSecrets.check(t, true)
}

// TestClosingOneRingLeavesAnotherOfTheSameKeyWorking: KeyManager opens the same armored key into several rings (the
// account ring, a per-address ring, the passphrase check). Each parses its own copy, so wiping one never reaches another.
func TestClosingOneRingLeavesAnotherOfTheSameKeyWorking(t *testing.T) {
	armored := newPqcKey(t, "shared")
	closed := newTestRing(t, armored)
	open := newTestRing(t, armored)
	defer open.Close()

	closed.Close()

	const plaintext = "BEGIN:VEVENT\r\nSUMMARY:still readable\r\nEND:VEVENT"
	msg, err := open.Encrypt(plaintext)
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	got, err := open.DecryptSplit(msg.KeyPacket(), msg.DataPacket())
	if err != nil || got != plaintext {
		t.Fatalf("the other ring no longer decrypts: %q, %v", got, err)
	}
	sig, err := open.SignDetachedArmored(plaintext)
	if err != nil {
		t.Fatalf("the other ring no longer signs: %v", err)
	}
	if !open.VerifyDetachedArmored(plaintext, sig) {
		t.Error("the other ring's signature does not verify")
	}
}
