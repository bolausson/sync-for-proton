// Session keys of v6 key packets, and the sender's own copy on a post-quantum address (2.2.10, B-113).
//
// These pin, through the bridge's existing API, the behaviour KeyManager relies on:
//   - A v6 key packet (RFC 9580, followed by an AEAD-protected SEIPDv2 data packet) carries no cipher, so the session
//     key DecryptSessionKey returns for it has no AlgorithmID. Rebuilt from its bytes it writes SEIPDv1, which that
//     key packet cannot open. Kept as the handle DecryptSessionKey returned, it writes SEIPDv2 and wraps v6 key
//     packets, which is what an update of such an event needs (KeyManager.EventSessionKey).
//   - The app's own messages keep v3 key packets and SEIPDv1 under AES-256, also when the sender's own copy goes to a
//     post-quantum v6 key: the shape Proton's web sends there, and the "aes256" the invitation hands Proton for outside
//     guests stays true.
package bridge

import (
	"crypto/rand"
	"testing"
	"time"

	"github.com/ProtonMail/gopenpgp/v3/constants"
	"github.com/ProtonMail/gopenpgp/v3/crypto"
	"github.com/ProtonMail/gopenpgp/v3/profile"
)

// packetVersion reads one OpenPGP packet's tag and the version octet its body starts with.
func packetVersion(t *testing.T, packet []byte) (tag int, version int) {
	t.Helper()
	tag, body := packetBody(t, packet)
	version = int(packet[body])
	return tag, version
}

// pkeskV3Algorithm reads the public-key algorithm a v3 PKESK names: after its version octet and the 8-octet key ID.
func pkeskV3Algorithm(t *testing.T, packet []byte) int {
	t.Helper()
	_, body := packetBody(t, packet)
	if len(packet) <= body+9 {
		t.Fatalf("key packet too short: %d bytes", len(packet))
	}
	return int(packet[body+9])
}

// packetBody reads one OpenPGP packet header: the packet's tag and where its body starts.
func packetBody(t *testing.T, packet []byte) (tag int, body int) {
	t.Helper()
	if len(packet) < 2 || packet[0]&0x80 == 0 {
		t.Fatalf("not an OpenPGP packet: % x", packet[:min(len(packet), 4)])
	}
	header := packet[0]
	if header&0x40 != 0 { // new format
		tag = int(header & 0x3f)
		switch first := packet[1]; {
		case first < 192:
			body = 2
		case first < 224:
			body = 3
		case first == 255:
			body = 6
		default: // a partial body length: the first chunk starts right after it
			body = 2
		}
	} else { // old format
		tag = int(header>>2) & 0x0f
		body = 1 + map[byte]int{0: 1, 1: 2, 2: 4, 3: 0}[header&0x03]
	}
	if len(packet) <= body {
		t.Fatalf("packet too short: %d bytes", len(packet))
	}
	return tag, body
}

const (
	tagPKESK  = 1
	tagSEIPD  = 18
	eventText = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nSUMMARY:Made on the web\r\nEND:VEVENT\r\nEND:VCALENDAR"
	editText  = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nSUMMARY:Edited on the phone\r\nEND:VEVENT\r\nEND:VCALENDAR"
)

// TestSessionKeyOfAV6KeyPacketWritesSeipdV2 is B-113's fourth case: an event whose key packet Proton wrapped as v6.
func TestSessionKeyOfAV6KeyPacketWritesSeipdV2(t *testing.T) {
	calendar := newTestRing(t, newTestKey(t, "calendar")) // Proton's calendar keys are classic v4 keys
	defer calendar.Close()
	guestArmored := newTestKey(t, "guest")
	guest := newTestRing(t, guestArmored)
	defer guest.Close()
	guestPublic, err := guest.ArmoredPublicKey()
	if err != nil {
		t.Fatalf("guest public key: %v", err)
	}

	// The event as an RFC 9580 writer stores it: a v6 key packet to the calendar key and a SEIPDv2 data packet.
	token := make([]byte, 32)
	if _, err := rand.Read(token); err != nil {
		t.Fatal(err)
	}
	written := crypto.NewSessionKeyFromTokenWithAead(token, constants.AES256, true)
	toCalendar, err := crypto.PGP().Encryption().Recipients(calendar.kr).New()
	if err != nil {
		t.Fatalf("encryption handle: %v", err)
	}
	keyPacket, err := toCalendar.EncryptSessionKey(written)
	if err != nil {
		t.Fatalf("v6 key packet: %v", err)
	}
	if tag, version := packetVersion(t, keyPacket); tag != tagPKESK || version != 6 {
		t.Fatalf("key packet is tag %d version %d, want a v6 PKESK", tag, version)
	}
	underKey, err := crypto.PGP().Encryption().SessionKey(written).New()
	if err != nil {
		t.Fatalf("encryption handle: %v", err)
	}
	message, err := underKey.Encrypt([]byte(eventText))
	if err != nil {
		t.Fatalf("SEIPDv2 data packet: %v", err)
	}
	if tag, version := packetVersion(t, message.BinaryDataPacket()); tag != tagSEIPD || version != 2 {
		t.Fatalf("data packet is tag %d version %d, want SEIPDv2", tag, version)
	}
	if got, err := calendar.DecryptSplit(keyPacket, message.BinaryDataPacket()); err != nil || got != eventText {
		t.Fatalf("the calendar ring does not read the event: %q, %v", got, err)
	}

	// What KeyManager.recoverSessionKey gets: the key, without a cipher (before 2.2.10 the edit stayed dirty here).
	recovered, err := calendar.DecryptSessionKey(keyPacket)
	if err != nil {
		t.Fatalf("DecryptSessionKey: %v", err)
	}
	if _, err := recovered.AlgorithmID(); err == nil {
		t.Fatal("a v6 key packet's session key reported a cipher; KeyManager's AEAD branch assumes it does not")
	}
	if got := len(recovered.Bytes()); got != 32 {
		t.Fatalf("session key is %d bytes, want 32", got)
	}

	// The update: the same handle writes SEIPDv2, which the event's unchanged key packet opens.
	updated, err := EncryptDataWithSessionKey(recovered, editText)
	if err != nil {
		t.Fatalf("encrypt the edit under the recovered key: %v", err)
	}
	if tag, version := packetVersion(t, updated); tag != tagSEIPD || version != 2 {
		t.Fatalf("the edit's data packet is tag %d version %d, want SEIPDv2", tag, version)
	}
	if got, err := calendar.DecryptSplit(keyPacket, updated); err != nil || got != editText {
		t.Fatalf("the event's key packet does not open the edit: %q, %v", got, err)
	}

	// A Proton guest the update adds gets a v6 key packet for the same key, and reads the edit with it.
	guestRing, err := NewPublicKeyRing(guestPublic)
	if err != nil {
		t.Fatalf("guest public ring: %v", err)
	}
	guestPacket, err := guestRing.EncryptSessionKey(recovered)
	if err != nil {
		t.Fatalf("wrap the key for the guest: %v", err)
	}
	if tag, version := packetVersion(t, guestPacket); tag != tagPKESK || version != 6 {
		t.Fatalf("the guest's key packet is tag %d version %d, want a v6 PKESK", tag, version)
	}
	if got, err := guest.DecryptSplit(guestPacket, updated); err != nil || got != editText {
		t.Fatalf("the guest does not read the edit: %q, %v", got, err)
	}

	// Rebuilt from its bytes, as the app did before 2.2.10, the key writes SEIPDv1: not what a v6 key packet may carry.
	rebuilt, err := NewSessionKeyFromBytes(recovered.Bytes(), 9)
	if err != nil {
		t.Fatalf("NewSessionKeyFromBytes: %v", err)
	}
	v1, err := EncryptDataWithSessionKey(rebuilt, editText)
	if err != nil {
		t.Fatalf("encrypt with the rebuilt key: %v", err)
	}
	if tag, version := packetVersion(t, v1); tag != tagSEIPD || version != 1 {
		t.Fatalf("the rebuilt key wrote tag %d version %d, want SEIPDv1", tag, version)
	}
}

// TestSessionKeyOfAV3KeyPacketKeepsItsCipher: every key packet Proton writes today, and every one the app writes, is v3;
// its session key names AES-256 and KeyManager rebuilds it from its bytes as before.
func TestSessionKeyOfAV3KeyPacketKeepsItsCipher(t *testing.T) {
	calendar := newTestRing(t, newTestKey(t, "calendar"))
	defer calendar.Close()
	message, err := calendar.Encrypt(eventText)
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	if tag, version := packetVersion(t, message.KeyPacket()); tag != tagPKESK || version != 3 {
		t.Fatalf("key packet is tag %d version %d, want a v3 PKESK", tag, version)
	}
	recovered, err := calendar.DecryptSessionKey(message.KeyPacket())
	if err != nil {
		t.Fatalf("DecryptSessionKey: %v", err)
	}
	if algorithm, err := recovered.AlgorithmID(); err != nil || algorithm != 9 {
		t.Fatalf("AlgorithmID = %d, %v; want 9 (AES-256)", algorithm, err)
	}
}

// TestOwnCopyToAV6KeyKeepsTheShapeProtonIsSent is B-113's third case: the sender's own copy of an invitation goes to
// the address's v6 key now, as Proton's web encrypts it. The session key is the app's own AES-256 one, so the key
// packet stays v3 (an ML-KEM one) and the data SEIPDv1, and the key the invitation hands Proton for outside guests is
// the AES-256 key it says it is.
func TestOwnCopyToAV6KeyKeepsTheShapeProtonIsSent(t *testing.T) {
	address := newTestRing(t, newPqcKey(t, "address"))
	defer address.Close()

	sessionKey, err := GenerateSessionKey()
	if err != nil {
		t.Fatalf("GenerateSessionKey: %v", err)
	}
	if algorithm, err := sessionKey.AlgorithmID(); err != nil || algorithm != 9 || len(sessionKey.Bytes()) != 32 {
		t.Fatalf("session key: algorithm %d (%v), %d bytes; want AES-256", algorithm, err, len(sessionKey.Bytes()))
	}
	ownCopy, err := address.EncryptSessionKey(sessionKey)
	if err != nil {
		t.Fatalf("wrap the key to the v6 address key: %v", err)
	}
	if tag, version := packetVersion(t, ownCopy); tag != tagPKESK || version != 3 {
		t.Fatalf("own key packet is tag %d version %d, want a v3 PKESK", tag, version)
	}
	if got := pkeskV3Algorithm(t, ownCopy); got != 35 {
		t.Fatalf("own key packet is to algorithm %d, want 35 (ML-KEM-768+X25519, the v6 key's subkey)", got)
	}
	data, err := EncryptDataWithSessionKey(sessionKey, eventText)
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	if tag, version := packetVersion(t, data); tag != tagSEIPD || version != 1 {
		t.Fatalf("data packet is tag %d version %d, want SEIPDv1", tag, version)
	}
	if got, err := address.DecryptSplit(ownCopy, data); err != nil || got != eventText {
		t.Fatalf("the v6 address key does not read its own copy: %q, %v", got, err)
	}
	// Signed by the v4 key, as the web signs invitations: the body an outside guest's package carries.
	signer := newTestRing(t, newTestKey(t, "signer"))
	defer signer.Close()
	signed, err := EncryptDataWithSessionKeyAndSign(sessionKey, eventText, signer)
	if err != nil {
		t.Fatalf("sign and encrypt: %v", err)
	}
	if tag, version := packetVersion(t, signed); tag != tagSEIPD || version != 1 {
		t.Fatalf("signed data packet is tag %d version %d, want SEIPDv1", tag, version)
	}
}

// TestOwnCopyToAV6KeyMadeAheadOfThePhoneClockIsRefused is why KeyManager.toOwnCopy falls back to the signing key: a key
// whose creation time is ahead of the phone's clock (an opt-in made minutes ago, a phone a few minutes slow) is no
// encryption target for go-crypto, while an older v4 key still is.
func TestOwnCopyToAV6KeyMadeAheadOfThePhoneClockIsRefused(t *testing.T) {
	pgp := crypto.PGPWithProfile(profile.PQC())
	ahead := time.Now().Add(10 * time.Minute).Unix()
	key, err := pgp.KeyGeneration().AddUserId("ahead", "ahead@example.test").GenerationTime(ahead).New().GenerateKey()
	if err != nil {
		t.Fatalf("generate: %v", err)
	}
	locked, err := pgp.LockKey(key, []byte(testPassphrase))
	if err != nil {
		t.Fatalf("lock: %v", err)
	}
	armored, err := locked.Armor()
	if err != nil {
		t.Fatalf("armor: %v", err)
	}
	address := newTestRing(t, armored)
	defer address.Close()
	sessionKey, err := GenerateSessionKey()
	if err != nil {
		t.Fatalf("GenerateSessionKey: %v", err)
	}
	if _, err := address.EncryptSessionKey(sessionKey); err == nil {
		t.Fatal("a key made ten minutes from now was taken as an encryption target; the fallback's reason is gone")
	}
	classic := newTestRing(t, newTestKey(t, "classic"))
	defer classic.Close()
	if _, err := classic.EncryptSessionKey(sessionKey); err != nil {
		t.Fatalf("the v4 key refused too: %v", err)
	}
}
