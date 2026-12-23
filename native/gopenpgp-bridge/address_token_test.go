// The signature of an address key's token (2.2.12, B-131; KeyManager.addressKeyPassphrase, AddressKeyToken).
//
// Proton keeps the passphrase of each address key as a token: 32 random bytes as 64 hex characters, encrypted to a user key
// of the account, with a detached text signature by that same user key beside it (WebClients addressKeys.ts
// encryptAddressKeyToken: signMessage({ textData, detached: true })). Its clients take the token only when a user key of the
// account verifies that signature. The app checks it with the ring contact cards are checked with (the public halves of the
// user keys that opened with the account's mailbox password). These tests pin what that rests on, through the bridge as it
// is: no bridge code changed for this. Made-up keys only.
package bridge

import (
	"strings"
	"testing"
	"time"

	"github.com/ProtonMail/go-crypto/openpgp/packet"
	openpgp "github.com/ProtonMail/go-crypto/openpgp/v2"
	"github.com/ProtonMail/gopenpgp/v3/crypto"
)

const madeUpToken = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"

func TestAddressKeyTokenSignedByAUserKeyVerifiesAndByAnyOtherKeyDoesNot(t *testing.T) {
	v4 := newTestKey(t, "classic")
	v6 := newPqcKey(t, "quantum")
	stranger := newTestKey(t, "stranger")
	strangerV6 := newPqcKey(t, "strangerquantum")
	users := cardCheckRing(t, v4, v6)
	defer users.Close()

	for name, signer := range map[string]struct {
		armor string
		want  bool
	}{
		"v4 user key":                {v4, true},
		"v6 user key (post-quantum)": {v6, true},
		"a key of somebody else":     {stranger, false},
		"a v6 key of somebody else":  {strangerV6, false},
	} {
		t.Run(name, func(t *testing.T) {
			ring := newTestRing(t, signer.armor)
			defer ring.Close()
			// As Proton's web signs it (text), and as other Proton clients may (binary)
			binary, err := ring.SignDetachedArmored(madeUpToken)
			if err != nil {
				t.Fatalf("sign: %v", err)
			}
			for kind, sig := range map[string]string{"text": webTextSignature(t, ring, madeUpToken), "binary": binary} {
				if got := users.VerifyDetachedArmored(madeUpToken, sig); got != signer.want {
					t.Errorf("%s signature: verified = %v, want %v", kind, got, signer.want)
				}
				// The signature of one token is none of another: a real one cannot be moved to a made-up token.
				if users.VerifyDetachedArmored(strings.Repeat("ab", 32), sig) {
					t.Errorf("%s signature verified over another token", kind)
				}
			}
		})
	}
}

func TestUserKeyWithANewerUserIdDoesNotVerifyItsOlderTokenSignatures(t *testing.T) {
	now := time.Now()
	made, signed, replaced := now.AddDate(-6, 0, 0), now.AddDate(-3, 0, 0), now.AddDate(-1, 0, 0)
	at := func(when time.Time) *packet.Config {
		return &packet.Config{Algorithm: packet.PubKeyAlgoEdDSA, Time: func() time.Time { return when }}
	}
	// A very old v4 user key, whose user id is the placeholder "UserID", and a token it signed three years ago.
	entity, err := openpgp.NewEntity("UserID", "", "", at(made))
	if err != nil {
		t.Fatalf("new key: %v", err)
	}
	signer := unlockedRing(t, entity)
	defer signer.Close()
	old := signedAt(t, signer, madeUpToken, signed.Unix(), true)
	if !verifiesWithPublicHalf(t, signer, madeUpToken, old) {
		t.Fatal("the signature does not verify even before the user id is replaced")
	}

	// Proton's web gives such a key a new user id when it reactivates it (WebClients reactivateKeyHelper.ts
	// resetOrReplaceUserId, cloneKeyAndChangeUserIDs): the only self-certification left is of that day.
	for id := range entity.Identities {
		delete(entity.Identities, id)
	}
	if err := entity.AddUserId("classic", "", "classic@example.test", at(replaced)); err != nil {
		t.Fatalf("new user id: %v", err)
	}
	reactivated := unlockedRing(t, entity)
	defer reactivated.Close()

	// The genuine key's own signature, but go-crypto finds no self-certification of its time and refuses it. The app must not
	// lose such an account's address keys over that (AddressKeyToken.Verdict.BEFORE_NEW_USER_ID).
	if verifiesWithPublicHalf(t, reactivated, madeUpToken, old) {
		t.Error("a signature older than the key's only self-certification verified; the app's exception for it is not needed")
	}
	recent := signedAt(t, reactivated, madeUpToken, now.AddDate(0, -1, 0).Unix(), true)
	if !verifiesWithPublicHalf(t, reactivated, madeUpToken, recent) {
		t.Error("a signature made after the user id was replaced did not verify")
	}
}

// unlockedRing is a ring of a copy of entity as it is now.
func unlockedRing(t *testing.T, entity *openpgp.Entity) *KeyRing {
	t.Helper()
	key, err := crypto.NewKeyFromEntity(entity)
	if err != nil {
		t.Fatalf("key: %v", err)
	}
	locked, err := crypto.PGP().LockKey(key, []byte(testPassphrase))
	if err != nil {
		t.Fatalf("lock: %v", err)
	}
	armored, err := locked.Armor()
	if err != nil {
		t.Fatalf("armor: %v", err)
	}
	return newTestRing(t, armored)
}

// verifiesWithPublicHalf checks signature as the app does, with the public half of signer's key in a ring of its own.
func verifiesWithPublicHalf(t *testing.T, signer *KeyRing, text, signature string) bool {
	t.Helper()
	public, err := signer.ArmoredPublicKey()
	if err != nil {
		t.Fatalf("public key: %v", err)
	}
	ring, err := NewPublicKeyRing(public)
	if err != nil {
		t.Fatalf("public ring: %v", err)
	}
	defer ring.Close()
	if testing.Verbose() {
		t.Logf("public key:\n%s\nsignature:\n%s", public, signature)
	}
	return ring.VerifyDetachedArmored(text, signature)
}

// The bridge opens a key that is not locked with any password, and one of which only a part is locked with that part's, so
// neither says that somebody knew the mailbox password. The app refuses both before the bridge sees them (SecretKeyLock).
func TestAKeyThatIsNotLockedOpensWithAnyPassword(t *testing.T) {
	account, err := openpgp.NewEntity("classic", "", "classic@example.test", nil)
	if err != nil {
		t.Fatalf("key: %v", err)
	}
	if err := account.EncryptPrivateKeys([]byte(testPassphrase), nil); err != nil {
		t.Fatalf("lock: %v", err)
	}
	other, err := openpgp.NewEntity("stranger", "", "stranger@example.test", nil)
	if err != nil {
		t.Fatalf("key: %v", err)
	}
	open := armoredAsItIs(t, other)
	if _, err := NewKeyRing(open, "any password at all"); err != nil {
		t.Errorf("a key that is not locked no longer opens: %v; SecretKeyLock may not be needed any more", err)
	}

	// Somebody's own open key with the account's locked subkey under it
	subkey := account.Subkeys[0]
	subkey.Primary = other
	subkey.Bindings = nil
	binding := *other.Subkeys[0].Bindings[0].Packet
	if err := binding.SignKey(subkey.PublicKey, other.PrivateKey, nil); err != nil {
		t.Fatalf("bind: %v", err)
	}
	subkey.Bindings = []*packet.VerifiableSignature{packet.NewVerifiableSig(&binding)}
	other.Subkeys = []openpgp.Subkey{subkey}
	mixed := armoredAsItIs(t, other)
	if _, err := NewKeyRing(mixed, "any password at all"); err == nil {
		t.Error("the locked part opened with a wrong password")
	}
	if _, err := NewKeyRing(mixed, testPassphrase); err != nil {
		t.Errorf("a key of which only a part is locked no longer opens: %v; SecretKeyLock may not be needed any more", err)
	}
}

// armoredAsItIs is the private key entity, locked or not.
func armoredAsItIs(t *testing.T, entity *openpgp.Entity) string {
	t.Helper()
	key, err := crypto.NewKeyFromEntity(entity)
	if err != nil {
		t.Fatalf("key: %v", err)
	}
	armored, err := key.Armor()
	if err != nil {
		t.Fatalf("armor: %v", err)
	}
	return armored
}
