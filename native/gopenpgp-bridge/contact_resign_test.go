// The one-time re-sign of the encrypted contact cards versions up to 2.2.7 signed over another text (2.2.10, B-100, the
// owner's "Re-sign them once"; ContactCardResign, ContactCardResignPass, ContactDecryptor.resignPlan and resignedCards).
//
// Versions up to 2.2.7 encrypted a type 3 card's text with the primary user key (Encrypt, a binary literal) and signed it,
// with the same key, over the text with every line's end trimmed (Kotlin's lines() and trimEnd(), joined by LF; a binary
// detached signature, SignDetachedArmored). The app checks a type 3 card over its text as it decrypts, as Proton's web
// does, with the public halves of the account's user keys (KeyManager.checkCardSignature, the card check ring): such a
// card with a line ending in a space fails there. The re-sign takes a card only when its signature verifies over the
// trimmed text, then encrypts its decrypted text again and signs it over that text exactly. These tests make such cards
// through the bridge as those versions did, check them as the app checks them, and re-sign them as the app does. No
// bridge code changed for this. Made-up values only: the phone number is one of the ranges kept for fiction.
package bridge

import (
	"strings"
	"testing"
)

// legacySignedText is what versions up to 2.2.7 signed a type 3 card over (ContactCardResign.legacySignedText), for the
// ASCII spaces and tabs these tests use: each line, split at CRLF, LF or CR, without the whitespace at its end, the lines
// joined by LF.
func legacySignedText(text string) string {
	lines := strings.Split(strings.ReplaceAll(strings.ReplaceAll(text, "\r\n", "\n"), "\r", "\n"), "\n")
	for i, line := range lines {
		lines[i] = strings.TrimRight(line, " \t")
	}
	return strings.Join(lines, "\n")
}

// legacyCard is a type 3 card as versions up to 2.2.7 wrote it with [writer]: the text encrypted as it is, the signature
// over the trimmed text.
func legacyCard(t *testing.T, writer *KeyRing, text string) (armored string, signature string) {
	t.Helper()
	msg, err := writer.Encrypt(text)
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	if armored, err = msg.Armored(); err != nil {
		t.Fatalf("armor: %v", err)
	}
	if signature, err = writer.SignDetachedArmored(legacySignedText(text)); err != nil {
		t.Fatalf("sign: %v", err)
	}
	return armored, signature
}

// A type 3 card's text as the app split a contact through 2.2.7 (ContactDecryptor.stripType2Properties): LF line ends, a
// note ez-vcard folded after a space, no whitespace at its end.
const legacyCardText = "BEGIN:VCARD\nVERSION:4.0\nTEL;PREF=1:+12025550100\n" +
	"NOTE:A long note that ez-vcard folded after a \n space, as it does\nEND:VCARD"

func TestContactCardSignedAsUpTo227IsReSignedOverItsTextAsItDecrypts(t *testing.T) {
	v4 := newTestKey(t, "classic")
	v6 := newPqcKey(t, "quantum")
	cards := cardCheckRing(t, v4, v6)
	defer cards.Close()
	account := accountRing(t, v4, v6)
	defer account.Close()

	for _, signer := range []struct {
		name  string
		armor string
	}{{"v4 user key", v4}, {"v6 user key (post-quantum)", v6}} {
		t.Run(signer.name, func(t *testing.T) {
			writer := newTestRing(t, signer.armor)
			defer writer.Close()
			armored, oldSig := legacyCard(t, writer, legacyCardText)

			decrypted, err := account.DecryptArmored(armored)
			if err != nil {
				t.Fatalf("decrypt: %v", err)
			}
			if decrypted != legacyCardText {
				t.Fatalf("decrypted = %q, want the text as encrypted", decrypted)
			}
			// What Proton Mail flags: the signature fails over the text as it decrypts.
			if cards.VerifyDetachedArmored(decrypted, oldSig) {
				t.Fatal("a card signed the 2.2.7 way verified over its text as it decrypts; nothing to re-sign")
			}
			// The proof the user's key wrote it: the signature verifies over the text those versions signed.
			if !cards.VerifyDetachedArmored(legacySignedText(decrypted), oldSig) {
				t.Fatal("a card signed the 2.2.7 way did not verify over its trimmed text")
			}

			// The re-sign: its decrypted text encrypted again and signed over that text exactly, as an upload's type 3 card.
			msg, err := writer.Encrypt(decrypted)
			if err != nil {
				t.Fatalf("encrypt again: %v", err)
			}
			again, err := msg.Armored()
			if err != nil {
				t.Fatalf("armor again: %v", err)
			}
			newSig, err := writer.SignDetachedArmored(decrypted)
			if err != nil {
				t.Fatalf("sign again: %v", err)
			}
			redecrypted, err := account.DecryptArmored(again)
			if err != nil {
				t.Fatalf("decrypt the re-signed card: %v", err)
			}
			if redecrypted != legacyCardText {
				t.Fatalf("the re-signed card decrypts to %q, want its text byte for byte", redecrypted)
			}
			if !cards.VerifyDetachedArmored(redecrypted, newSig) {
				t.Error("the re-signed card does not verify over its text as it decrypts")
			}
		})
	}
}

func TestContactCardWithContentItsSignatureDoesNotCoverIsLeftAlone(t *testing.T) {
	v4 := newTestKey(t, "classic")
	cards := cardCheckRing(t, v4)
	defer cards.Close()
	writer := newTestRing(t, v4)
	defer writer.Close()
	_, oldSig := legacyCard(t, writer, legacyCardText)

	// A server holds the account's public key only: it can encrypt content of its own into the card and keep the old
	// signature, which covers none of it.
	public, err := writer.ArmoredPublicKey()
	if err != nil {
		t.Fatalf("public key: %v", err)
	}
	server, err := NewPublicKeyRing(public)
	if err != nil {
		t.Fatalf("public ring: %v", err)
	}
	defer server.Close()
	injected := strings.Replace(legacyCardText, "\nEND:VCARD", "\nURL:https://example.test/\nEND:VCARD", 1)
	msg, err := server.Encrypt(injected)
	if err != nil {
		t.Fatalf("encrypt to the public key: %v", err)
	}
	armored, err := msg.Armored()
	if err != nil {
		t.Fatalf("armor: %v", err)
	}
	account := newTestRing(t, v4)
	defer account.Close()
	decrypted, err := account.DecryptArmored(armored)
	if err != nil {
		t.Fatalf("decrypt: %v", err)
	}
	if cards.VerifyDetachedArmored(decrypted, oldSig) || cards.VerifyDetachedArmored(legacySignedText(decrypted), oldSig) {
		t.Error("content the signature does not cover verified over its text or its trimmed text; the re-sign would sign it")
	}

	// Signed by a key not of the account: verifies over neither either.
	stranger := newTestRing(t, newTestKey(t, "stranger"))
	defer stranger.Close()
	_, strangerSig := legacyCard(t, stranger, legacyCardText)
	if cards.VerifyDetachedArmored(legacyCardText, strangerSig) || cards.VerifyDetachedArmored(legacySignedText(legacyCardText), strangerSig) {
		t.Error("a card a stranger signed verified")
	}
}
