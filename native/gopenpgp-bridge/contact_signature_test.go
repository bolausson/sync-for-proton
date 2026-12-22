// Contact card signatures, made as Proton's web makes them and checked as the app checks them (2.2.10, B-120).
//
// Proton's web signs a contact's cards with the primary user key (WebClients contacts/encrypt.ts prepareCardsFromVCard):
// the signed card (type 2) with signMessage({ textData, stripTrailingSpaces: true, detached: true }), a text signature
// over the card's text without the spaces, tabs and carriage returns at its lines' ends, its line ends canonicalised to
// CRLF; the encrypted card (type 3) with encryptMessage({ textData, signingKeys, detached: true }), a text signature over
// the text as it is encrypted, which goes into the message as text, its line ends canonicalised to CRLF too. On a
// post-quantum account the web writes them with the v6 user key. The app (ContactDecryptor, ContactCardSignature.coveredText,
// KeyManager.checkCardSignature) checks the type 2 card over its Data without trailing spaces and tabs, its lines joined
// by LF, and the type 3 card over its text as it decrypts, with the public halves of the account's user keys in one ring
// (the B-120 review, F8: the user keys only, as the web): a v4 and a v6 user key on a post-quantum account. These tests
// sign as the web does, with gopenpgp's text signatures and text encryption, which canonicalise line ends as OpenPGP.js
// does, and check through the bridge as the app does. The app's own uploads (binary signatures over
// ContactDecryptor.cardTexts) are checked the same way. No bridge code changed for this. Made-up values only: the phone
// number is one of the ranges kept for fiction (the public source snapshot's gate refuses any other).
package bridge

import (
	"strings"
	"testing"

	"github.com/ProtonMail/gopenpgp/v3/crypto"
)

// withoutTrailingSpaces is ContactDecryptor.withoutTrailingSpaces and OpenPGP.js removeTrailingSpaces: each line without
// its trailing spaces, tabs and carriage returns, the lines joined by LF.
func withoutTrailingSpaces(text string) string {
	lines := strings.Split(text, "\n")
	for i, line := range lines {
		lines[i] = strings.TrimRight(line, " \t\r")
	}
	return strings.Join(lines, "\n")
}

// webTextSignature signs text as Proton's web signs textData: a detached text signature (type 0x01), the line ends
// canonicalised to CRLF before hashing.
func webTextSignature(t *testing.T, ring *KeyRing, text string) string {
	t.Helper()
	kr := ring.use()
	if kr == nil {
		t.Fatal("signing ring is closed")
	}
	defer ring.done()
	handle, err := crypto.PGP().Sign().SigningKeys(kr).Detached().Utf8().New()
	if err != nil {
		t.Fatalf("sign handle: %v", err)
	}
	sig, err := handle.Sign([]byte(text), crypto.Armor)
	if err != nil {
		t.Fatalf("text signature: %v", err)
	}
	return string(sig)
}

// webEncryptedCard encrypts text to ring as Proton's web encrypts a type 3 card's textData: as text, line ends
// canonicalised to CRLF, unsigned (its signature is detached).
func webEncryptedCard(t *testing.T, ring *KeyRing, text string) string {
	t.Helper()
	kr := ring.use()
	if kr == nil {
		t.Fatal("encryption ring is closed")
	}
	defer ring.done()
	handle, err := crypto.PGP().Encryption().Recipients(kr).Utf8().New()
	if err != nil {
		t.Fatalf("encryption handle: %v", err)
	}
	msg, err := handle.Encrypt([]byte(text))
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	armored, err := msg.Armor()
	if err != nil {
		t.Fatalf("armor: %v", err)
	}
	return armored
}

// accountRing is a post-quantum account's ring as KeyManager holds it: its v4 and v6 user keys in one ring.
func accountRing(t *testing.T, v4, v6 string) *KeyRing {
	t.Helper()
	ring := newTestRing(t, v4)
	if err := ring.AddKey(v6, testPassphrase); err != nil {
		t.Fatalf("add the v6 user key: %v", err)
	}
	return ring
}

func TestContactCardsSignedAsProtonsWebSignsThemVerifyAsTheAppChecksThem(t *testing.T) {
	v4 := newTestKey(t, "classic")
	v6 := newPqcKey(t, "quantum")
	account := accountRing(t, v4, v6)
	defer account.Close()

	// The signed card as Proton stores it: CRLF line ends, a value ending in a space, a line folded after a space.
	signed := "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Sample Person \r\nUID:proton-web-0123\r\n" +
		"item1.EMAIL;PREF=1:someone@example.test\r\nFN;PREF=2:A display name long enough to be folded after a \r\n" +
		" space\r\nEND:VCARD"
	// The encrypted card's text, with a line ending in a space too and bare line feeds, which the web's text
	// encryption canonicalises to CRLF in the message, as its signature does.
	encrypted := "BEGIN:VCARD\nVERSION:4.0\nTEL;PREF=1:+12025550100\nNOTE:ends in a space \n continued\nEND:VCARD"

	for _, signer := range []struct {
		name  string
		armor string
	}{{"v4 user key", v4}, {"v6 user key (post-quantum)", v6}} {
		t.Run(signer.name, func(t *testing.T) {
			key := newTestRing(t, signer.armor)
			defer key.Close()

			// Type 2: signed over the text without trailing spaces, checked over the same.
			signedSig := webTextSignature(t, key, withoutTrailingSpaces(signed))
			if !account.VerifyDetachedArmored(withoutTrailingSpaces(signed), signedSig) {
				t.Error("the signed card does not verify over its text without trailing spaces, as the app checks it")
			}
			// Up to 2.2.9 the app checked it over Data as stored: a card with a trailing space never verified.
			if account.VerifyDetachedArmored(signed, signedSig) {
				t.Error("the signed card verified over its text with the trailing spaces, which its signature does not cover")
			}

			// Type 3: encrypted as text, signed over the text as it is; checked over the text as it decrypts.
			encryptedSig := webTextSignature(t, key, encrypted)
			decrypted, err := account.DecryptArmored(webEncryptedCard(t, key, encrypted))
			if err != nil {
				t.Fatalf("decrypt the encrypted card: %v", err)
			}
			if decrypted == encrypted {
				t.Fatal("the text encryption kept the bare line feeds; this test would not show their canonicalisation")
			}
			if !account.VerifyDetachedArmored(decrypted, encryptedSig) {
				t.Error("the encrypted card does not verify over its text as it decrypts, as the app checks it")
			}
		})
	}
}

func TestContactCardsTheAppUploadsVerifyAsTheAppChecksThem(t *testing.T) {
	v4 := newTestKey(t, "classic")
	v6 := newPqcKey(t, "quantum")
	account := accountRing(t, v4, v6)
	defer account.Close()

	// ContactDecryptor.cardTexts: LF line ends; the signed card signed without trailing spaces, the encrypted one as is.
	signed := "BEGIN:VCARD\nFN:Sample Person \nUID:urn:uuid:00000000-0000-0000-0000-000000000000\nEND:VCARD\n"
	encrypted := "VERSION:4.0\nNOTE:a long note folded \n next to a space"

	// Contact cards are written with the primary user key: the v6 one on a post-quantum account (B-113).
	writer := newTestRing(t, v6)
	defer writer.Close()
	signedSig, err := writer.SignDetachedArmored(withoutTrailingSpaces(signed))
	if err != nil {
		t.Fatalf("sign the signed card: %v", err)
	}
	encryptedSig, err := writer.SignDetachedArmored(encrypted)
	if err != nil {
		t.Fatalf("sign the encrypted card: %v", err)
	}
	msg, err := writer.Encrypt(encrypted)
	if err != nil {
		t.Fatalf("encrypt the encrypted card: %v", err)
	}
	armored, err := msg.Armored()
	if err != nil {
		t.Fatalf("armor: %v", err)
	}

	if !account.VerifyDetachedArmored(withoutTrailingSpaces(signed), signedSig) {
		t.Error("an uploaded signed card does not verify as the app checks it")
	}
	decrypted, err := account.DecryptArmored(armored)
	if err != nil {
		t.Fatalf("decrypt: %v", err)
	}
	if decrypted != encrypted {
		t.Fatalf("decrypted = %q, want the text as encrypted", decrypted)
	}
	if !account.VerifyDetachedArmored(decrypted, encryptedSig) {
		t.Error("an uploaded encrypted card does not verify as the app checks it")
	}
}

func TestContactCardSignedByAnotherKeyIsNotVerifiedAndAClosedRingChecksNothing(t *testing.T) {
	account := newTestRing(t, newTestKey(t, "account"))
	stranger := newTestRing(t, newTestKey(t, "stranger"))
	defer stranger.Close()

	const card = "BEGIN:VCARD\nVERSION:4.0\nFN:Sample Person\nEND:VCARD"
	sig := webTextSignature(t, stranger, card)
	// KeyManager.checkSignature: false, a mismatch, while the ring holds keys.
	if account.VerifyDetachedArmored(card, sig) {
		t.Error("a card signed by a key not of the account verified")
	}
	if account.CountKeys() == 0 {
		t.Fatal("the account ring holds no key")
	}
	// A ring a sign-out closed verifies nothing and holds no keys: KeyManager.checkSignature answers null, not checked.
	account.Close()
	if account.VerifyDetachedArmored(card, webTextSignature(t, stranger, card)) {
		t.Error("a closed ring verified a signature")
	}
	if got := account.CountKeys(); got != 0 {
		t.Errorf("a closed ring counts %d keys, want 0", got)
	}
}

// cardCheckRing is the ring KeyManager checks contact cards with (addCardCheckKey, the B-120 review F8): the public half
// of each user key, taken from a ring of that key (ArmoredPublicKey), in one public-key ring.
func cardCheckRing(t *testing.T, userKeys ...string) *KeyRing {
	t.Helper()
	var ring *KeyRing
	for _, armored := range userKeys {
		single := newTestRing(t, armored)
		public, err := single.ArmoredPublicKey()
		single.Close()
		if err != nil {
			t.Fatalf("public half of a user key: %v", err)
		}
		if ring == nil {
			if ring, err = NewPublicKeyRing(public); err != nil {
				t.Fatalf("card check ring: %v", err)
			}
		} else if err := ring.AddPublicKey(public); err != nil {
			t.Fatalf("add a public half: %v", err)
		}
	}
	return ring
}

func TestContactCardCheckRingVerifiesEveryUserKeyAndNoCalendarKey(t *testing.T) {
	v4 := newTestKey(t, "classic")
	v6 := newPqcKey(t, "quantum")
	calendar := newTestKey(t, "shared-calendar")
	cards := cardCheckRing(t, v4, v6)
	defer cards.Close()
	if got := cards.CountKeys(); got != 2 {
		t.Fatalf("the card check ring holds %d keys, want 2", got)
	}
	// The account ring as KeyManager holds it: the user keys and, among the others, the key of a calendar shared with the
	// account, which its other members hold too.
	account := accountRing(t, v4, v6)
	defer account.Close()
	if err := account.AddKey(calendar, testPassphrase); err != nil {
		t.Fatalf("add the calendar key: %v", err)
	}

	const card = "BEGIN:VCARD\nVERSION:4.0\nFN:Sample Person\nEND:VCARD"
	for _, signer := range []struct {
		name  string
		armor string
	}{{"v4 user key", v4}, {"v6 user key (post-quantum)", v6}} {
		key := newTestRing(t, signer.armor)
		if !cards.VerifyDetachedArmored(card, webTextSignature(t, key, card)) {
			t.Errorf("a card the %s signed does not verify with the card check ring", signer.name)
		}
		key.Close()
	}
	// A card signed with the calendar key: the account ring takes it, the card check ring does not, as Proton's web.
	other := newTestRing(t, calendar)
	defer other.Close()
	sig := webTextSignature(t, other, card)
	if !account.VerifyDetachedArmored(card, sig) {
		t.Fatal("the account ring does not verify a card its calendar key signed; this test would show nothing")
	}
	if cards.VerifyDetachedArmored(card, sig) {
		t.Error("the card check ring verified a card a calendar key signed")
	}
	// A ring of public keys holds no secret: closing it still makes it check nothing (KeyManager answers null then).
	cards.Close()
	if cards.VerifyDetachedArmored(card, webTextSignature(t, newTestRing(t, v4), card)) {
		t.Error("a closed card check ring verified a signature")
	}
}
