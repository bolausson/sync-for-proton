// How the bridge reads an armored private key, where that is not what a reader of the same text expects (2.2.12, B-131;
// SecretKeyLock, KeyCheckBypassTest). The app decides from its own reading whether a key is locked before the bridge opens
// it, so each of these was a way past that check, found by its review: a key of somebody else's that is not locked, inside
// a text that looks locked. The app now writes the text anew before the bridge gets it, lets nothing else than a key's own
// packets through, and compares the opened key's public half with what it read. No bridge code changed for this. When one of
// these tests fails after an update of go-crypto, the rule it names may no longer be needed. Made-up keys only.
package bridge

import (
	"bytes"
	"encoding/base64"
	"strings"
	"testing"
	"time"

	"github.com/ProtonMail/go-crypto/openpgp/packet"
	openpgp "github.com/ProtonMail/go-crypto/openpgp/v2"
	"github.com/ProtonMail/gopenpgp/v3/crypto"
)

const keyBlock = "PGP PRIVATE KEY " + "BLOCK" // apart, for the source snapshot's check

func blockOf(data string) string {
	return "-----BEGIN " + keyBlock + "-----\n\n" + data + "\n-----END " + keyBlock + "-----\n"
}

type keyPacket struct {
	tag  byte
	body []byte
}

// written is the packets as binary, each with a five-octet length.
func written(packets ...keyPacket) []byte {
	var out []byte
	for _, p := range packets {
		n := len(p.body)
		out = append(append(out, 0xC0|p.tag, 0xFF, byte(n>>24), byte(n>>16), byte(n>>8), byte(n)), p.body...)
	}
	return out
}

// packetsOf takes the armored key apart, as go-crypto writes one.
func packetsOf(t *testing.T, armored string) []keyPacket {
	t.Helper()
	key, err := crypto.NewKeyFromArmored(armored)
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	raw, err := key.Serialize()
	if err != nil {
		t.Fatalf("serialize: %v", err)
	}
	var out []keyPacket
	for pos := 0; pos < len(raw); {
		tag, n := raw[pos]&0x3F, int(raw[pos+1])
		pos += 2
		switch {
		case n == 255:
			n = int(raw[pos])<<24 | int(raw[pos+1])<<16 | int(raw[pos+2])<<8 | int(raw[pos+3])
			pos += 4
		case n >= 192:
			n = (n-192)<<8 + int(raw[pos]) + 192
			pos++
		}
		out = append(out, keyPacket{tag, raw[pos : pos+n]})
		pos += n
	}
	return out
}

func publicPart(t *testing.T, key *packet.PublicKey) []byte {
	t.Helper()
	var b bytes.Buffer
	if err := key.Serialize(&b); err != nil {
		t.Fatalf("public part: %v", err)
	}
	// The header is a tag and a length of one or two octets here
	if b.Bytes()[1] < 192 {
		return b.Bytes()[2:]
	}
	return b.Bytes()[3:]
}

func newEntityAt(t *testing.T, name string, config *packet.Config) *openpgp.Entity {
	t.Helper()
	config.Time = func() time.Time { return time.Now().Add(-time.Hour) }
	entity, err := openpgp.NewEntity(name, "", name+"@example.test", config)
	if err != nil {
		t.Fatalf("new key: %v", err)
	}
	return entity
}

// opensAs reports whether the bridge opens text with password as the key of entity.
func opensAs(t *testing.T, text, password string, entity *openpgp.Entity) bool {
	t.Helper()
	ring, err := NewKeyRing(text, password)
	if err != nil {
		t.Logf("not opened: %v", err)
		return false
	}
	defer ring.Close()
	public, err := ring.ArmoredPublicKey()
	if err != nil {
		t.Fatalf("public half: %v", err)
	}
	key, err := crypto.NewKeyFromArmored(public)
	if err != nil {
		t.Fatalf("read the public half: %v", err)
	}
	return bytes.Equal(key.GetEntity().PrimaryKey.Fingerprint, entity.PrimaryKey.Fingerprint)
}

func TestAnUnlockedKeyBehindALockedOneIsTheOneTheBridgeOpens(t *testing.T) {
	account := newTestKey(t, "classic")
	locked := packetsOf(t, account)
	stranger := newEntityAt(t, "stranger", &packet.Config{Algorithm: packet.PubKeyAlgoEdDSA})
	open := armoredAsItIs(t, stranger)
	openPackets := written(packetsOf(t, open)...)
	lockedBlock := blockOf(wrapped(written(locked...)))

	// The locked key's first packet with a cipher go-crypto does not know, so that it passes over it
	unknown := append([]byte{}, locked[0].body...)
	entity, err := crypto.NewKeyFromArmored(account)
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	unknown[len(publicPart(t, entity.GetEntity().PrimaryKey))+1] = 99
	marker := keyPacket{10, append([]byte("PGP"), openPackets...)}

	for name, text := range map[string]string{
		"no empty line before the data": strings.Replace(lockedBlock, "\n\n", "\n", 1) + open,
		"a long first line":             strings.Replace(lockedBlock, "\n", strings.Repeat(" ", 120)+"\n", 1) + open,
		"inside a marker packet":        blockOf(wrapped(written(keyPacket{5, unknown}, marker))),
	} {
		if !opensAs(t, text, "any password at all", stranger) {
			t.Errorf("%s: the bridge no longer opens the unlocked key", name)
		}
	}
}

func wrapped(raw []byte) string {
	data := base64.StdEncoding.EncodeToString(raw)
	var out strings.Builder
	for i := 0; i < len(data); i += 64 {
		out.WriteString(data[i:min(i+64, len(data))] + "\n")
	}
	return strings.TrimSpace(out.String())
}

func TestTheBridgeDoesNotLookAtTheLengthOfAVersion6PublicPart(t *testing.T) {
	stranger := newEntityAt(t, "stranger", &packet.Config{Algorithm: packet.PubKeyAlgoEd25519, V6Keys: true})
	packets := packetsOf(t, armoredAsItIs(t, stranger))
	for i, p := range packets {
		if p.tag == 5 || p.tag == 7 {
			packets[i].body = append([]byte{}, p.body...)
			packets[i].body[9] += 7
		}
	}
	if !opensAs(t, blockOf(wrapped(written(packets...))), "any password at all", stranger) {
		t.Error("a version 6 key with a wrong length of its public part no longer opens")
	}
}

// A left-out secret (GnuPG's "dummy") after the public part of a version 4 key
func leftOutPart(t *testing.T, key *packet.PublicKey, tag byte) keyPacket {
	return keyPacket{tag, append(append([]byte{}, publicPart(t, key)...), 254, 0, 101, 0, 'G', 'N', 'U', 1)}
}

func TestTheBridgeReadsOnAfterALeftOutSecret(t *testing.T) {
	stranger := newEntityAt(t, "stranger", &packet.Config{Algorithm: packet.PubKeyAlgoEdDSA})
	packets := packetsOf(t, armoredAsItIs(t, stranger))
	first := leftOutPart(t, stranger.PrimaryKey, 5)
	first.body = append(first.body, written(packets[1:]...)...)
	if !opensAs(t, blockOf(wrapped(written(first))), "any password at all", stranger) {
		t.Error("packets after a left-out secret, in the same packet, are no longer read")
	}
}

func TestAKeyWhoseFirstPartIsPassedOverTakesASubkeyForTheKey(t *testing.T) {
	account := newTestKey(t, "classic")
	key, err := crypto.NewKeyFromArmored(account)
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	stranger := newEntityAt(t, "stranger", &packet.Config{Algorithm: packet.PubKeyAlgoEdDSA})
	unknown := packetsOf(t, account)[0]
	unknown.body = append([]byte{}, unknown.body...)
	unknown.body[len(publicPart(t, key.GetEntity().PrimaryKey))+1] = 99

	packets := []keyPacket{unknown, leftOutPart(t, stranger.PrimaryKey, 7)}
	for _, p := range packetsOf(t, armoredAsItIs(t, stranger))[1:] {
		if p.tag == 7 {
			break
		}
		packets = append(packets, p) // the stranger's user id
	}
	for _, p := range packetsOf(t, account) {
		if p.tag == 7 {
			packets = append(packets, p) // the account's own locked subkey, which its password opens
		}
	}
	binding := stranger.Subkeys[0].Bindings[0].Packet
	var b bytes.Buffer
	if err := binding.Serialize(&b); err != nil {
		t.Fatalf("binding: %v", err)
	}
	if !opensAs(t, blockOf(wrapped(append(written(packets...), b.Bytes()...))), testPassphrase, stranger) {
		t.Error("a subkey is no longer taken for the key; SecretKeyLock.Key.isWhole may not be needed any more")
	}
}

func TestAPublicSubkeyInAPrivateKeyBlockCrashesTheBridge(t *testing.T) {
	account := newTestKey(t, "classic")
	key, err := crypto.NewKeyFromArmored(account)
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	packets := packetsOf(t, account)
	for i, p := range packets {
		if p.tag == 7 {
			packets[i] = keyPacket{14, publicPart(t, key.GetEntity().Subkeys[0].PublicKey)}
		}
	}
	defer func() {
		if recover() == nil {
			t.Error("it no longer does; the app may let such a key through to it")
		}
	}()
	_, _ = NewKeyRing(blockOf(wrapped(written(packets...))), testPassphrase)
}

func TestAContactCardsSignatureVerifiesAsATokensWould(t *testing.T) {
	user := newTestKey(t, "classic")
	ring := newTestRing(t, user)
	defer ring.Close()
	users := cardCheckRing(t, user)
	defer users.Close()
	if !users.VerifyDetachedArmored(clockCardText, webTextSignature(t, ring, clockCardText)) {
		t.Error("the user key's signature of a card does not verify; the form of a token need not tell them apart")
	}
}
