// A contact card signed after this phone's clock (2.2.10, the second B-120 review, CLOCK-SKEW-LEAVE-OUT;
// KeyManager.checkCardSignature, ContactCardSignature.datedAheadOfClock, SignatureTimes).
//
// The bridge verifies a signature with go-crypto at the phone's clock and no margin (VerifyDetachedArmored, GopenPGP's
// default verify time): a signature created after that clock fails as expired, whoever made it. Proton's web checks a
// card with the server's clock, so a phone that runs behind saw a card Proton's web signed moments before as not
// verified, and an upload built on it left out pins Proton Mail verifies and uses. The app now reads the date the
// signature claims (SignatureTimes, in Kotlin, without a bridge change) and takes such a failure for no verdict, within two
// days: the upload waits. These tests pin what that rests on: a signature by a user key dated ahead fails at the phone's
// clock and verifies at a clock past its date (its date is all that failed), while a stranger's dated ahead fails at
// both, so a date is only ever a reason to wait. No bridge code changed for this. Made-up values only.
package bridge

import (
	"testing"
	"time"

	"github.com/ProtonMail/gopenpgp/v3/crypto"
)

// signedAt signs text as the app signs a card (a detached binary signature, KeyRing.SignDetachedArmored), or as Proton's
// web does (a text signature, utf8), dated unixTime.
func signedAt(t *testing.T, ring *KeyRing, text string, unixTime int64, utf8 bool) string {
	t.Helper()
	kr := ring.use()
	if kr == nil {
		t.Fatal("signing ring is closed")
	}
	defer ring.done()
	builder := crypto.PGP().Sign().SigningKeys(kr).Detached().SignTime(unixTime)
	if utf8 {
		builder = builder.Utf8()
	}
	handle, err := builder.New()
	if err != nil {
		t.Fatalf("sign handle: %v", err)
	}
	sig, err := handle.Sign([]byte(text), crypto.Armor)
	if err != nil {
		t.Fatalf("sign: %v", err)
	}
	return string(sig)
}

// verifiesAt reports whether ring verifies signature over text at the clock unixTime.
func verifiesAt(t *testing.T, ring *KeyRing, text, signature string, unixTime int64) bool {
	t.Helper()
	kr := ring.use()
	if kr == nil {
		t.Fatal("verifying ring is closed")
	}
	defer ring.done()
	handle, err := crypto.PGP().Verify().VerificationKeys(kr).VerifyTime(unixTime).New()
	if err != nil {
		t.Fatalf("verify handle: %v", err)
	}
	result, err := handle.VerifyDetached([]byte(text), []byte(signature), crypto.Armor)
	if err != nil {
		return false
	}
	return result.SignatureError() == nil
}

const clockCardText = "BEGIN:VCARD\nVERSION:4.0\nFN:Sample Person\nitem1.EMAIL;PREF=1:sample@example.test\nitem1.X-PM-ENCRYPT:true\nEND:VCARD"

func TestContactCardSignedAfterThePhonesClockFailsOnItsDateAlone(t *testing.T) {
	v4 := newTestKey(t, "classic")
	v6 := newPqcKey(t, "quantum")
	cards := cardCheckRing(t, v4, v6)
	defer cards.Close()

	for _, signer := range []struct {
		name  string
		armor string
	}{{"v4 user key", v4}, {"v6 user key (post-quantum)", v6}} {
		for _, utf8 := range []bool{false, true} {
			name := signer.name + ", binary signature (the app's)"
			if utf8 {
				name = signer.name + ", text signature (Proton's web)"
			}
			t.Run(name, func(t *testing.T) {
				writer := newTestRing(t, signer.armor)
				defer writer.Close()
				ahead := time.Now().Unix() + 3600

				sig := signedAt(t, writer, clockCardText, ahead, utf8)
				// At the phone's clock, an hour behind the signature: go-crypto takes it for expired.
				if cards.VerifyDetachedArmored(clockCardText, sig) {
					t.Fatal("a signature dated an hour after the phone's clock verified at that clock; the app need not wait for it")
				}
				// Its date is all that failed: at a clock past it, as Proton's web checks at the server's, it verifies.
				if !verifiesAt(t, cards, clockCardText, sig, ahead+60) {
					t.Fatal("a user key's signature did not verify at a clock past its date")
				}
				// And a signature dated now (the key was made moments before) verifies at the phone's clock, as ever.
				if !cards.VerifyDetachedArmored(clockCardText, signedAt(t, writer, clockCardText, time.Now().Unix(), utf8)) {
					t.Fatal("a signature dated now did not verify")
				}
			})
		}
	}

	// A stranger's signature dated ahead fails at a clock past its date too: the date proves nothing, and the app only
	// ever waits on it, for two days at most.
	stranger := newTestRing(t, newTestKey(t, "stranger"))
	defer stranger.Close()
	ahead := time.Now().Unix() + 3600
	foreign := signedAt(t, stranger, clockCardText, ahead, false)
	if cards.VerifyDetachedArmored(clockCardText, foreign) || verifiesAt(t, cards, clockCardText, foreign, ahead+60) {
		t.Error("a stranger's signature verified with the user keys")
	}
}
