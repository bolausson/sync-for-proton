// Wiping post-quantum private keys when a ring is closed (2.2.10, B-113).
//
// gopenpgp's KeyRing.ClearPrivateParams zeroes the secret of every classical key type, but its switch has no case for
// the RFC 9980 composite keys that go-crypto's -proton build adds, so it returns without touching them. A closed v6
// ring therefore left everything secret about the key on the heap until the garbage collector happened to reuse the
// memory: the Ed25519 and X25519 halves, the ML-DSA and ML-KEM seeds, and circl's expanded ML-DSA and ML-KEM private
// keys. KeyRing.Close now zeroes those first.
//
// What this reaches: every secret the ring's own key objects hold, for all four composite algorithms go-crypto
// implements (30 ML-DSA-65+Ed25519, 31 ML-DSA-87+Ed448, 35 ML-KEM-768+X25519, 36 ML-KEM-1024+X448). Each ring parses
// its key from the armored text itself (NewKeyRing, AddKey), so no other ring shares these objects and wiping one ring
// never touches another (TestClosingOneRingLeavesAnotherOfTheSameKeyWorking).
//
// What no Close can reach, for v4 keys as much as v6 ones: the copies go-crypto makes while it unlocks a key (it never
// zeroes the decrypted key packet body it parses the secret from) and the short-lived buffers of each operation. Those
// are left to the garbage collector, as before. A garbage-collected runtime offers no stronger guarantee.
//
// The wipe zeroes memory in place, as gopenpgp's own does, so it must never run under an operation, and KeyManager
// does close rings a sync may be using (at account removal, at a backup import that replaces an account, when a
// calendar's encryption key is replaced). KeyRing (bridge.go) therefore counts the operations running on a ring and
// leaves the wipe of a ring closed meanwhile to the last of them (TestCloseDuringAnOperationWaitsForIt). The wipe also
// zeroes only secrets, never a pointer: circl's ML-KEM key keeps its pointers to the IND-CPA keys, and only what they
// point to is zeroed. Assigning the zero key, as the first 2.2.10 version did, set them to nil, and a decryption that
// was already running crashed the whole app on them (gomobile does not recover a Go panic); code that still held a key
// would now get a clean failure instead (TestWipeLeavesCirclsPointersInPlace).
package bridge

import (
	"reflect"
	"unsafe"

	"github.com/ProtonMail/go-crypto/openpgp/mldsa_eddsa"
	"github.com/ProtonMail/go-crypto/openpgp/mlkem_ecdh"
	"github.com/ProtonMail/gopenpgp/v3/crypto"
	"github.com/cloudflare/circl/kem/mlkem/mlkem1024"
	"github.com/cloudflare/circl/kem/mlkem/mlkem768"
	"github.com/cloudflare/circl/pke/kyber/kyber1024"
	"github.com/cloudflare/circl/pke/kyber/kyber768"
	"github.com/cloudflare/circl/sign/mldsa/mldsa65"
	"github.com/cloudflare/circl/sign/mldsa/mldsa87"
)

// wipePostQuantumKeys zeroes the post-quantum secrets of every private key in kr, primary keys and subkeys alike, and
// returns how many keys it wiped completely. A key it does not know (every classical one) is left to
// ClearPrivateParams, which Close calls next.
func wipePostQuantumKeys(kr *crypto.KeyRing) int {
	wiped := 0
	for _, key := range kr.GetKeys() {
		wiped += wipePostQuantumKeysOf(key)
	}
	return wiped
}

// wipeKey zeroes every secret of one key that never went into a ring (KeyRing.add): the post-quantum ones, then the
// classical ones as ClearPrivateParams does for a ring.
func wipeKey(key *crypto.Key) {
	if key == nil {
		return
	}
	wipePostQuantumKeysOf(key)
	key.ClearPrivateParams()
}

// wipePostQuantumKeysOf zeroes the post-quantum secrets of one key's primary key and subkeys and returns how many it
// wiped completely.
func wipePostQuantumKeysOf(key *crypto.Key) int {
	entity := key.GetEntity()
	if entity == nil {
		return 0
	}
	wiped := 0
	if entity.PrivateKey != nil && wipePostQuantumKey(entity.PrivateKey.PrivateKey) {
		wiped++
	}
	for _, subkey := range entity.Subkeys {
		if subkey.PrivateKey != nil && wipePostQuantumKey(subkey.PrivateKey.PrivateKey) {
			wiped++
		}
	}
	return wiped
}

// wipePostQuantumKey zeroes one composite private key in place. True only when every secret it holds was reached; a
// circl key type or layout this bridge does not know leaves its expanded key alone and returns false (the tests fail
// then, so build-aar.sh refuses to build). Classical keys return false untouched.
func wipePostQuantumKey(privateKey any) bool {
	switch key := privateKey.(type) {
	case *mldsa_eddsa.PrivateKey:
		clear(key.SecretEc)
		clear(key.SecretMldsaSeed)
		// circl's expanded ML-DSA keys are plain arrays all through (no pointers, TestZeroedCirclKeysHoldNoPointers),
		// so assigning the zero value clears every byte of them and drops nothing: the secret vectors, their NTT forms,
		// the signing seed K and the stored seed.
		switch expanded := key.SecretMldsa.(type) {
		case *mldsa65.PrivateKey:
			*expanded = mldsa65.PrivateKey{}
		case *mldsa87.PrivateKey:
			*expanded = mldsa87.PrivateKey{}
		default:
			return false
		}
		return true
	case *mlkem_ecdh.PrivateKey:
		clear(key.SecretEc)
		clear(key.SecretMlkemSeed)
		// circl's ML-KEM key keeps its secret vector behind a pointer, in a separate IND-CPA key, and its implicit
		// rejection secret z in the key itself. Both are zeroed where they are; the key's pointers (sk, pk) and the
		// public hash hpk stay, so code still holding the key fails cleanly instead of dereferencing nil (2.2.10).
		switch expanded := key.SecretMlkem.(type) {
		case *mlkem768.PrivateKey:
			inner := (*kyber768.PrivateKey)(innerCPAKey(expanded, reflect.TypeOf((*kyber768.PrivateKey)(nil))))
			if inner != nil {
				*inner = kyber768.PrivateKey{}
			}
			return clearRejectionSecret(expanded) && inner != nil
		case *mlkem1024.PrivateKey:
			inner := (*kyber1024.PrivateKey)(innerCPAKey(expanded, reflect.TypeOf((*kyber1024.PrivateKey)(nil))))
			if inner != nil {
				*inner = kyber1024.PrivateKey{}
			}
			return clearRejectionSecret(expanded) && inner != nil
		default:
			return false
		}
	}
	return false
}

// innerCPAKey returns the IND-CPA private key that circl's ML-KEM private key keeps in its unexported field sk. circl
// offers no exported way to reach that key or to clear it, so reflection finds the field and hands back its pointer,
// for the caller to use as the type it was checked to be. Nil, with nothing touched, unless the field is exactly a
// non-nil pointer of type want: a circl release whose layout differs makes this return nil, which
// TestCloseWipesPostQuantumKeys catches before an AAR is built. Not generic, so gomobile has nothing new to look at.
func innerCPAKey(mlkemKey any, want reflect.Type) unsafe.Pointer {
	outer := reflect.ValueOf(mlkemKey)
	if outer.Kind() != reflect.Pointer || outer.IsNil() || outer.Elem().Kind() != reflect.Struct {
		return nil
	}
	field := outer.Elem().FieldByName("sk")
	if !field.IsValid() || field.Type() != want || field.IsNil() {
		return nil
	}
	return field.UnsafePointer()
}

// clearRejectionSecret zeroes, in place, the implicit rejection secret z that circl's ML-KEM private key keeps in its
// unexported field z (2.2.10, B-113). Found as innerCPAKey finds sk, and only when the field is exactly a [32]byte;
// false, with nothing touched, for any other layout. Nothing else of the key is written.
func clearRejectionSecret(mlkemKey any) bool {
	outer := reflect.ValueOf(mlkemKey)
	if outer.Kind() != reflect.Pointer || outer.IsNil() || outer.Elem().Kind() != reflect.Struct {
		return false
	}
	field := outer.Elem().FieldByName("z")
	if !field.IsValid() || field.Type() != reflect.TypeOf([32]byte{}) {
		return false
	}
	*(*[32]byte)(field.Addr().UnsafePointer()) = [32]byte{}
	return true
}
