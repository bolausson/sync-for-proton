// Closing a ring while operations run on it (2.2.10, B-113, review finding CRY-1).
//
// KeyManager closes rings a sync may be using: at account removal (on the main thread, while a sync thread can be inside
// a decryption, which Android's sync cancel does not stop), at a backup import that replaces an account, and when a
// calendar's encryption key is replaced. The wipe zeroes key memory in place, and run under an operation it crashed the
// app on a post-quantum key (a nil pointer in circl's ML-KEM key; gomobile does not recover a Go panic) or handed back
// a signature made with half-zeroed keys as a valid one, on v4 keys as well. KeyRing now counts its running operations
// and leaves the wipe of a ring closed meanwhile to the last of them; these tests hold it to that.
package bridge

import (
	"errors"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"go/types"
	"sort"
	"testing"
	"time"

	"github.com/ProtonMail/go-crypto/openpgp/ecdh"
	"github.com/ProtonMail/gopenpgp/v3/crypto"
	"github.com/ProtonMail/gopenpgp/v3/profile"
)

const ringClosedMessage = "key ring is closed"

// newQuickPqcKey is newPqcKey locked with the default profile's quick S2K, for the race rounds that open a ring each.
func newQuickPqcKey(t *testing.T, name string) string {
	t.Helper()
	key, err := crypto.PGPWithProfile(profile.PQC()).KeyGeneration().AddUserId(name, name+"@example.test").New().GenerateKey()
	if err != nil {
		t.Fatalf("generate PQC key: %v", err)
	}
	locked, err := crypto.PGP().LockKey(key, []byte(testPassphrase))
	if err != nil {
		t.Fatalf("lock PQC key: %v", err)
	}
	armored, err := locked.Armor()
	if err != nil {
		t.Fatalf("armor PQC key: %v", err)
	}
	return armored
}

// v4EncryptionSecret is the ECDH secret of a v4 test key's encryption subkey, the memory gopenpgp's wipe zeroes.
func v4EncryptionSecret(t *testing.T, ring *KeyRing, index int) []byte {
	t.Helper()
	entity := ring.kr.GetKeys()[index].GetEntity()
	encryption, ok := entity.Subkeys[0].PrivateKey.PrivateKey.(*ecdh.PrivateKey)
	if !ok {
		t.Fatalf("v4 subkey is %T, want ECDH", entity.Subkeys[0].PrivateKey.PrivateKey)
	}
	return encryption.D
}

// TestEveryMethodReachesTheKeysThroughTheCount reads bridge.go itself. The ring's keys (the field kr) may be touched only
// by the helpers that hold mu (use, isOpen, wipe, add), and every function that starts an operation with use ends it
// with a deferred done on the same ring. A method that took k.kr directly, or forgot done, would run outside the count:
// Close could wipe the keys under it again, or never wipe them.
func TestEveryMethodReachesTheKeysThroughTheCount(t *testing.T) {
	file, err := parser.ParseFile(token.NewFileSet(), "bridge.go", nil, 0)
	if err != nil {
		t.Fatalf("parse bridge.go: %v", err)
	}
	guards := map[string]bool{"use": true, "isOpen": true, "wipe": true, "add": true}
	operations := 0
	for _, decl := range file.Decls {
		fn, ok := decl.(*ast.FuncDecl)
		if !ok || fn.Body == nil {
			continue
		}
		var used, ended []string
		ast.Inspect(fn.Body, func(node ast.Node) bool {
			switch n := node.(type) {
			case *ast.SelectorExpr:
				if n.Sel.Name == "kr" && !guards[fn.Name.Name] {
					t.Errorf("%s reaches the keys directly (%s); take them from use and end with done", fn.Name.Name, types.ExprString(n))
				}
			case *ast.CallExpr:
				if sel, ok := n.Fun.(*ast.SelectorExpr); ok && sel.Sel.Name == "use" && len(n.Args) == 0 {
					used = append(used, types.ExprString(sel.X))
				}
			case *ast.DeferStmt:
				if sel, ok := n.Call.Fun.(*ast.SelectorExpr); ok && sel.Sel.Name == "done" {
					ended = append(ended, types.ExprString(sel.X))
				}
			}
			return true
		})
		sort.Strings(used)
		sort.Strings(ended)
		if fmt.Sprint(used) != fmt.Sprint(ended) {
			t.Errorf("%s starts operations on %v but defers done on %v", fn.Name.Name, used, ended)
		}
		operations += len(used)
	}
	if operations < 11 {
		t.Errorf("only %d operations go through use: did the ring's methods move out of bridge.go?", operations)
	}
}

// TestCloseDuringAnOperationWaitsForIt: Close with an operation running only marks the ring closed. Calls that start
// afterwards are refused, the running one keeps its keys to the end (it decrypts, and what it signs verifies), and the
// keys are wiped as it ends.
func TestCloseDuringAnOperationWaitsForIt(t *testing.T) {
	for _, keyVersion := range []string{"v4", "v6"} {
		t.Run(keyVersion, func(t *testing.T) {
			armored := newTestKey(t, "running")
			if keyVersion == "v6" {
				armored = newPqcKey(t, "running")
			}
			ring := newTestRing(t, armored)
			verifier := newTestRing(t, armored)
			defer verifier.Close()
			const plaintext = "BEGIN:VCARD\r\nFN:Close test\r\nEND:VCARD"
			msg, err := ring.Encrypt(plaintext)
			if err != nil {
				t.Fatalf("encrypt: %v", err)
			}
			combined := append(append([]byte{}, msg.KeyPacket()...), msg.DataPacket()...)
			var v4Secret []byte
			var v6Secrets pqcSecrets
			if keyVersion == "v6" {
				v6Secrets = secretsOf(t, ring.kr.GetKeys()[0].GetEntity())
			} else {
				v4Secret = v4EncryptionSecret(t, ring, 0)
			}
			running := ring.use() // what DecryptBinary or signDetached holds while it runs
			if running == nil {
				t.Fatal("use refused an open ring")
			}

			ring.Close()

			if _, err := ring.DecryptBinary(combined); err == nil || err.Error() != ringClosedMessage {
				t.Errorf("a decryption started after Close: %v, want %q", err, ringClosedMessage)
			}
			if _, err := ring.SignDetachedArmored(plaintext); err == nil || err.Error() != ringClosedMessage {
				t.Errorf("a signature started after Close: %v, want %q", err, ringClosedMessage)
			}
			if got := ring.CountKeys(); got != 0 {
				t.Errorf("CountKeys after Close = %d, want 0", got)
			}
			if keyVersion == "v6" {
				v6Secrets.check(t, false)
			} else if allZero(v4Secret) {
				t.Error("the v4 secret was wiped under the running operation")
			}
			decryption, err := crypto.PGP().Decryption().DecryptionKeys(running).New()
			if err != nil {
				t.Fatalf("decryption handle: %v", err)
			}
			result, err := decryption.Decrypt(combined, crypto.Bytes)
			if err != nil || string(result.Bytes()) != plaintext {
				t.Errorf("the running operation no longer decrypts: %v", err)
			}
			signing, err := crypto.PGP().Sign().SigningKeys(running).Detached().New()
			if err != nil {
				t.Fatalf("signing handle: %v", err)
			}
			signature, err := signing.Sign([]byte(plaintext), crypto.Armor)
			if err != nil || !verifier.VerifyDetachedArmored(plaintext, string(signature)) {
				t.Errorf("the running operation's signature does not verify: %v", err)
			}

			ring.done()

			if ring.kr != nil {
				t.Error("the ring still holds its keys after its last operation ended")
			}
			if keyVersion == "v6" {
				v6Secrets.check(t, true)
			} else if !allZero(v4Secret) {
				t.Error("the v4 secret survived the end of the last operation")
			}
		})
	}
}

// TestCloseRacingOperationsNeverPanicsNorSignsWrong is the race as account removal meets a running sync: two goroutines
// decrypt and sign on a ring while it is closed at a varying moment. Every call either does its work correctly or is
// refused as closed: no panic, no failed decryption, no invalid signature handed back as a valid one. Before the count,
// a v6 ring panicked in most rounds and both key versions handed back invalid signatures.
func TestCloseRacingOperationsNeverPanicsNorSignsWrong(t *testing.T) {
	for _, keyVersion := range []string{"v4", "v6"} {
		t.Run(keyVersion, func(t *testing.T) {
			armored := newTestKey(t, "race")
			if keyVersion == "v6" {
				armored = newQuickPqcKey(t, "race")
			}
			verifier := newTestRing(t, armored)
			defer verifier.Close()
			const plaintext = "BEGIN:VEVENT\r\nSUMMARY:race\r\nEND:VEVENT"
			for round := range 100 {
				ring := newTestRing(t, armored)
				msg, err := ring.Encrypt(plaintext)
				if err != nil {
					t.Fatalf("encrypt: %v", err)
				}
				keyPacket, dataPacket := msg.KeyPacket(), msg.DataPacket()
				work := []func() error{
					func() error {
						got, err := ring.DecryptSplit(keyPacket, dataPacket)
						if err == nil && got != plaintext {
							return errors.New("decrypted to something else")
						}
						return err
					},
					func() error {
						signature, err := ring.SignDetachedArmored(plaintext)
						if err == nil && !verifier.VerifyDetachedArmored(plaintext, signature) {
							return errors.New("an invalid signature came back as a valid one")
						}
						return err
					},
				}
				start := make(chan struct{})
				results := make(chan string, len(work))
				for _, operation := range work {
					go func() {
						defer func() {
							if r := recover(); r != nil {
								results <- fmt.Sprint("panic: ", r)
							}
						}()
						<-start
						for range 30 {
							if err := operation(); err != nil {
								results <- err.Error()
								return
							}
						}
						results <- "finished"
					}()
				}
				close(start)
				time.Sleep(time.Duration(round%20) * 30 * time.Microsecond)
				ring.Close()
				for range work {
					if result := <-results; result != "finished" && result != ringClosedMessage {
						t.Fatalf("round %d: %s", round, result)
					}
				}
			}
		})
	}
}

// TestAddKeyLeavesTheListARunningOperationReadsAlone: AddKey runs while syncs use the ring (a calendar key goes into the
// account ring while the contacts sync decrypts with it). gopenpgp appends to its key list in place, so the bridge
// grows a copy instead; the running operation keeps the list it started with, and Close still wipes every key.
func TestAddKeyLeavesTheListARunningOperationReadsAlone(t *testing.T) {
	ring := newTestRing(t, newTestKey(t, "first"))
	first := v4EncryptionSecret(t, ring, 0)
	running := ring.use()
	if running == nil {
		t.Fatal("use refused an open ring")
	}

	if err := ring.AddKey(newTestKey(t, "second"), testPassphrase); err != nil {
		t.Fatalf("AddKey: %v", err)
	}

	if got := running.CountEntities(); got != 1 {
		t.Errorf("the running operation's key list changed under it: %d keys, want 1", got)
	}
	if got := ring.CountKeys(); got != 2 {
		t.Errorf("CountKeys = %d after AddKey, want 2", got)
	}
	second := v4EncryptionSecret(t, ring, 1)
	ring.done()

	ring.Close()

	if !allZero(first) || !allZero(second) {
		t.Errorf("Close left a key unwiped: first zero %v, second zero %v", allZero(first), allZero(second))
	}
	if err := ring.AddKey(newTestKey(t, "third"), testPassphrase); err == nil || err.Error() != ringClosedMessage {
		t.Errorf("AddKey on a closed ring: %v, want %q", err, ringClosedMessage)
	}
	if err := ring.AddPublicKey(newTestKey(t, "fourth")); err == nil || err.Error() != ringClosedMessage {
		t.Errorf("AddPublicKey on a closed ring: %v, want %q", err, ringClosedMessage)
	}
}

// TestAKeyOpenedWhileTheRingClosedIsWipedAndRefused: a sign-out that comes while AddKey unlocks its key (which takes a
// while, so it runs outside the lock) must not leave that key in a dead ring nor on the heap.
func TestAKeyOpenedWhileTheRingClosedIsWipedAndRefused(t *testing.T) {
	ring := newTestRing(t, newTestKey(t, "first"))
	var late pqcSecrets
	err := ring.add(func() (*crypto.Key, error) {
		key, err := crypto.NewPrivateKeyFromArmored(newPqcKey(t, "late"), []byte(testPassphrase))
		if err != nil {
			return nil, err
		}
		late = secretsOf(t, key.GetEntity())
		late.check(t, false)
		ring.Close() // the sign-out, while the key unlocked
		return key, nil
	})
	if err == nil || err.Error() != ringClosedMessage {
		t.Fatalf("add after Close: %v, want %q", err, ringClosedMessage)
	}
	late.check(t, true)
}

// TestRingsWithoutKeysFailCleanly: a nil signing ring, a ring Java made with the bound no-argument constructor (no
// keys, never opened) and a ring closed twice all fail like a closed ring instead of panicking.
func TestRingsWithoutKeysFailCleanly(t *testing.T) {
	ring := newTestRing(t, newTestKey(t, "owner"))
	defer ring.Close()
	if _, err := ring.EncryptAndSign("text", nil); err == nil {
		t.Error("EncryptAndSign with a nil signing ring should error")
	}
	sessionKey, err := GenerateSessionKey()
	if err != nil {
		t.Fatalf("session key: %v", err)
	}
	if _, err := EncryptDataWithSessionKeyAndSign(sessionKey, "text", nil); err == nil {
		t.Error("EncryptDataWithSessionKeyAndSign with a nil signing ring should error")
	}

	unopened := &KeyRing{}
	if _, err := unopened.DecryptArmored("whatever"); err == nil || err.Error() != ringClosedMessage {
		t.Errorf("DecryptArmored on a ring without keys: %v", err)
	}
	if err := unopened.AddKey(newTestKey(t, "added"), testPassphrase); err == nil || err.Error() != ringClosedMessage {
		t.Errorf("AddKey on a ring without keys: %v", err)
	}
	if _, err := ring.EncryptAndSign("text", unopened); err == nil {
		t.Error("EncryptAndSign with a signing ring without keys should error")
	}
	unopened.Close()

	closed := newTestRing(t, newTestKey(t, "closed"))
	closed.Close()
	closed.Close()
	if _, err := closed.EncryptSessionKey(sessionKey); err == nil || err.Error() != ringClosedMessage {
		t.Errorf("EncryptSessionKey on a closed ring: %v", err)
	}
	if _, err := closed.ArmoredPublicKey(); err == nil || err.Error() != ringClosedMessage {
		t.Errorf("ArmoredPublicKey on a closed ring: %v", err)
	}
	if _, err := ring.EncryptAndSign("text", closed); err == nil {
		t.Error("EncryptAndSign with a closed signing ring should error")
	}
	if _, err := EncryptDataWithSessionKeyAndSign(sessionKey, "text", closed); err == nil {
		t.Error("EncryptDataWithSessionKeyAndSign with a closed signing ring should error")
	}
}
