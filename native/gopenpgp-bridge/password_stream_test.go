// The local backup archives (2.3.2, B-047): encrypted and decrypted as a stream, and the same files as before. Made-up
// data and passphrases only.
package bridge

import (
	"archive/zip"
	"bytes"
	"errors"
	"io"
	"math/rand"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/ProtonMail/go-crypto/openpgp/packet"
	"github.com/ProtonMail/gopenpgp/v3/crypto"
)

const madeUpPassphrase = "backup passphrase"

// bufferSink is the Java side of a PasswordWriter; it fails from failAt bytes on, when that is set.
type bufferSink struct {
	bytes.Buffer
	calls, failAt int
}

func (s *bufferSink) Write(data []byte) error {
	s.calls++
	if s.failAt > 0 && s.Len()+len(data) > s.failAt {
		return errors.New("no space left")
	}
	s.Buffer.Write(data)
	return nil
}

// bytesSource is the Java side of a PasswordReader; it fails after failAt bytes, when that is set.
type bytesSource struct {
	data   []byte
	at     int
	most   int
	failAt int
}

func (s *bytesSource) Read(max int) ([]byte, error) {
	if s.failAt > 0 && s.at >= s.failAt {
		return nil, errors.New("the document is gone")
	}
	if s.most > 0 && s.most < max {
		max = s.most
	}
	end := min(s.at+max, len(s.data))
	part := s.data[s.at:end]
	s.at = end
	return part, nil
}

// encryptStream and decryptStream go through the bound functions, a chunk at a time, as the app does.
func encryptStream(t *testing.T, data []byte, password string, chunk int) []byte {
	t.Helper()
	sink := &bufferSink{}
	w, err := NewPasswordWriter(sink, password)
	if err != nil {
		t.Fatalf("start: %v", err)
	}
	for at := 0; at < len(data); at += chunk {
		if err := w.Write(data[at:min(at+chunk, len(data))]); err != nil {
			t.Fatalf("write: %v", err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatalf("close: %v", err)
	}
	if most := sink.Len()/passwordChunk + 1; sink.calls > most {
		t.Errorf("%d bytes crossed in %d calls, expected at most %d", sink.Len(), sink.calls, most)
	}
	return sink.Bytes()
}

func decryptStream(source ByteSource, password string, chunk int) ([]byte, error) {
	r, err := NewPasswordReader(source, password)
	if err != nil {
		return nil, err
	}
	var out []byte
	for {
		part, err := r.Read(chunk)
		if err != nil {
			if _, again := r.Read(chunk); again == nil {
				return nil, errors.New("a message that failed went on as if it were whole")
			}
			return nil, err
		}
		if len(part) == 0 {
			return out, nil
		}
		out = append(out, part...)
	}
}

// encryptAsBefore and decryptAsBefore are the bridge's functions of 1.9.0 to 2.3.1, word for word.
func encryptAsBefore(data []byte, password string) (string, error) {
	handle, err := crypto.PGP().Encryption().Password([]byte(password)).New()
	if err != nil {
		return "", err
	}
	msg, err := handle.Encrypt(data)
	if err != nil {
		return "", err
	}
	return msg.Armor()
}

func decryptAsBefore(data []byte, password string) ([]byte, error) {
	handle, err := crypto.PGP().Decryption().Password([]byte(password)).New()
	if err != nil {
		return nil, err
	}
	if result, err := handle.Decrypt(data, crypto.Armor); err == nil {
		return result.Bytes(), nil
	}
	result, err := handle.Decrypt(data, crypto.Bytes)
	if err != nil {
		return nil, err
	}
	return result.Bytes(), nil
}

func madeUp(size int) []byte {
	data := make([]byte, size)
	rand.New(rand.NewSource(int64(size))).Read(data)
	return data
}

func binaryOf(t *testing.T, armored []byte) []byte {
	t.Helper()
	msg, err := crypto.NewPGPMessageFromArmored(string(armored))
	if err != nil {
		t.Fatalf("unarmor: %v", err)
	}
	return msg.Bytes()
}

var archiveSizes = []int{0, 1, 7, 511, 512, 513, passwordChunk - 1, passwordChunk, passwordChunk + 1, 3*passwordChunk + 17, 1_500_000}

func TestArchivesOfThisAndOfEarlierVersionsOpenInBoth(t *testing.T) {
	for _, size := range archiveSizes {
		want := madeUp(size)
		for _, chunk := range []int{1000, passwordChunk, 200_000} {
			now := encryptStream(t, want, madeUpPassphrase, chunk)
			if got, err := decryptAsBefore(now, madeUpPassphrase); err != nil || !bytes.Equal(got, want) {
				t.Fatalf("%d bytes in chunks of %d: an earlier version does not read it: %v", size, chunk, err)
			}
			if got, err := decryptStream(&bytesSource{data: now, most: chunk}, madeUpPassphrase, chunk); err != nil || !bytes.Equal(got, want) {
				t.Fatalf("%d bytes in chunks of %d: round trip: %v", size, chunk, err)
			}
		}
		before, err := encryptAsBefore(want, madeUpPassphrase)
		if err != nil {
			t.Fatal(err)
		}
		for name, file := range map[string][]byte{
			"armored": []byte(before), "with CRLF": []byte(strings.ReplaceAll(before, "\n", "\r\n")), "binary": binaryOf(t, []byte(before)),
			"in a mail":            []byte(strings.Repeat("Received: from mail.example.test by mx.example.test\n", 40) + "\n" + before),
			"in a very long mail":  []byte(strings.Repeat("Made-up text before the archive.\n", 5000) + "\n" + before + "\nAnd after it.\n"),
			"in a mail of accents": []byte(strings.Repeat("\u00c4rger mit dem Archiv\n", 40) + before),
		} {
			if got, err := decryptStream(&bytesSource{data: file}, madeUpPassphrase, 5000); err != nil || !bytes.Equal(got, want) {
				t.Fatalf("%d bytes, %s: an earlier version's archive does not open: %v", size, name, err)
			}
		}
		// The same armor head, and as long but for the lengths of the parts the data packet is written in.
		now := string(encryptStream(t, want, madeUpPassphrase, passwordChunk))
		first := func(s string) string { return s[:strings.Index(s, "\n\n")+2] }
		if first(now) != first(before) || len(now) > len(before)+len(before)/1000+4 || len(now) < len(before)-len(before)/1000-4 {
			t.Errorf("%d bytes: %d long with the head %q, before %d with %q", size, len(now), first(now), len(before), first(before))
		}
	}
}

// An archive 1.5.8 wrote, by its own code over BouncyCastle, with made-up files in it.
func TestAnArchiveOfVersion158Opens(t *testing.T) {
	file, err := os.ReadFile("testdata/archive-1.5.8.txt")
	if err != nil {
		t.Fatal(err)
	}
	got, err := decryptStream(&bytesSource{data: file}, madeUpPassphrase, 1000)
	if err != nil {
		t.Fatal(err)
	}
	files, err := zip.NewReader(bytes.NewReader(got), int64(len(got)))
	if err != nil || len(files.File) != 2 || files.File[1].Name != "user@example.test/contacts.vcf" {
		t.Fatalf("%v, %v", files, err)
	}
	if _, err := decryptStream(&bytesSource{data: file}, "wrong", 1000); err == nil {
		t.Error("decrypted with the wrong passphrase")
	}
}

// The passphrase costs a guess all that OpenPGP can ask for; the first packet says so.
func TestThePassphraseIsHashedAsOftenAsOpenPGPAllows(t *testing.T) {
	file := binaryOf(t, encryptStream(t, madeUp(10), madeUpPassphrase, 10))
	// A packet of type 3 and its length: version 4, AES-256, S2K iterated and salted, SHA-256, eight bytes of salt, the count.
	if file[0] != 0xC3 || !bytes.Equal(file[2:6], []byte{4, 9, 3, 8}) || file[14] != 0xFF {
		t.Errorf("the message begins %x", file[:15])
	}
	began := time.Now()
	if _, err := decryptStream(&bytesSource{data: file}, madeUpPassphrase, 10); err != nil {
		t.Fatal(err)
	}
	t.Logf("the key took %v", time.Since(began))
}

// What was never encrypted opens with no passphrase, not with any. Up to 2.3.1 it did.
func TestAMessageThatWasNeverEncryptedIsRefused(t *testing.T) {
	var stored bytes.Buffer
	w, err := packet.SerializeLiteral(nopCloser{&stored}, true, "backup.zip", 0)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write(madeUp(5000)); err != nil {
		t.Fatal(err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	if got, err := decryptAsBefore(stored.Bytes(), "any"); err != nil || !bytes.Equal(got, madeUp(5000)) {
		t.Fatalf("this is no message the old function read: %v", err)
	}
	if _, err := decryptStream(&bytesSource{data: stored.Bytes()}, "any", 1000); err == nil {
		t.Error("opened without a passphrase")
	}
}

type nopCloser struct{ io.Writer }

func (nopCloser) Close() error { return nil }

func TestNothingIsAddedToAnArchiveThatEnded(t *testing.T) {
	sink := &bufferSink{}
	w, err := NewPasswordWriter(sink, madeUpPassphrase)
	if err != nil {
		t.Fatal(err)
	}
	if err := w.Write(madeUp(100)); err != nil {
		t.Fatal(err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	whole := bytes.Clone(sink.Bytes())
	if w.Write(madeUp(100)) == nil || w.Close() == nil || !bytes.Equal(whole, sink.Bytes()) {
		t.Error("written to after its end")
	}
}

func TestAWrongPassphraseIsRefused(t *testing.T) {
	file := encryptStream(t, madeUp(100_000), madeUpPassphrase, 1000)
	if _, err := decryptStream(&bytesSource{data: file}, "wrong", 1000); err == nil {
		t.Error("decrypted with the wrong passphrase")
	}
}

// Whatever of the message is missing or altered, the reader never ends as if it were whole.
func TestACutOrAlteredArchiveNeverEndsWhole(t *testing.T) {
	for _, size := range []int{300, 40_000, 3 * passwordChunk} {
		// By the old function, whose key takes a thousandth of the time; the packets are the same.
		before, err := encryptAsBefore(madeUp(size), madeUpPassphrase)
		if err != nil {
			t.Fatal(err)
		}
		file := binaryOf(t, []byte(before))
		step := max(1, len(file)/200)
		for cut := 0; cut < len(file); cut += step {
			if _, err := decryptStream(&bytesSource{data: file[:cut]}, madeUpPassphrase, 1000); err == nil {
				t.Fatalf("%d of %d bytes passed for the whole", cut, len(file))
			}
		}
		now := binaryOf(t, encryptStream(t, madeUp(size), madeUpPassphrase, 1000))
		if _, err := decryptStream(&bytesSource{data: now[:len(now)-1]}, madeUpPassphrase, 1000); err == nil {
			t.Fatal("one byte short passed for the whole")
		}
		for _, cut := range []int{1, 2, 19, 20, 21, 22, 23} {
			if _, err := decryptStream(&bytesSource{data: file[:len(file)-cut]}, madeUpPassphrase, 1000); err == nil {
				t.Fatalf("%d bytes short passed for the whole", cut)
			}
		}
		// From 30 on: behind the salt and the packet heads, into the ciphertext and its end.
		for at := 30; at < len(file); at += step {
			altered := bytes.Clone(file)
			altered[at] ^= 0x01
			if got, err := decryptStream(&bytesSource{data: altered}, madeUpPassphrase, 1000); err == nil && !bytes.Equal(got, madeUp(size)) {
				t.Fatalf("byte %d of %d altered, and other data passed for whole", at, len(file))
			}
		}
	}
}

func TestAFailureOfEitherSideIsSaid(t *testing.T) {
	w, err := NewPasswordWriter(&bufferSink{failAt: 100_000}, madeUpPassphrase)
	for i := 0; err == nil && i < 100; i++ {
		err = w.Write(madeUp(10_000))
	}
	if err == nil {
		t.Error("a full disk went unsaid")
	}
	w, err = NewPasswordWriter(&bufferSink{failAt: 10}, madeUpPassphrase)
	if err == nil {
		if err = w.Write(madeUp(100)); err == nil {
			err = w.Close()
		}
	}
	if err == nil {
		t.Error("a full disk went unsaid at the end")
	}
	file := encryptStream(t, madeUp(500_000), madeUpPassphrase, 1000)
	if _, err := decryptStream(&bytesSource{data: file, failAt: 200_000}, madeUpPassphrase, 1000); err == nil {
		t.Error("a file that could not be read on passed for whole")
	}
}

// Constant memory: 64 MB encrypted, and never more than a few MB of it held.
type countingSink struct {
	n    int
	peak uint64
}

func (s *countingSink) Write(data []byte) error {
	s.n += len(data)
	var m runtime.MemStats
	runtime.ReadMemStats(&m)
	s.peak = max(s.peak, m.HeapAlloc)
	return nil
}

func TestAnArchiveOfAnySizeTakesTheSameMemory(t *testing.T) {
	const size = 64 << 20
	runtime.GC()
	var start runtime.MemStats
	runtime.ReadMemStats(&start)
	sink := &countingSink{}
	w, err := NewPasswordWriter(sink, madeUpPassphrase)
	if err != nil {
		t.Fatal(err)
	}
	chunk := madeUp(passwordChunk)
	for i := 0; i < size/len(chunk); i++ {
		if err := w.Write(chunk); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	if held := int64(sink.peak) - int64(start.HeapAlloc); sink.n < size || held > 16<<20 {
		t.Errorf("%d bytes written, up to %d held", sink.n, held)
	}
}

// Both ways with the gpg of this machine, where it has one.
func TestGpgReadsOursAndWeReadGpgs(t *testing.T) {
	gpg, err := exec.LookPath("gpg")
	if err != nil {
		t.Skip("no gpg here")
	}
	home := t.TempDir()
	run := func(in []byte, args ...string) []byte {
		t.Helper()
		cmd := exec.Command(gpg, append([]string{"--homedir", home, "--batch", "--quiet", "--pinentry-mode", "loopback", "--passphrase", madeUpPassphrase}, args...)...)
		cmd.Stdin = bytes.NewReader(in)
		var out, errs bytes.Buffer
		cmd.Stdout, cmd.Stderr = &out, &errs
		if err := cmd.Run(); err != nil {
			t.Fatalf("gpg %v: %v\n%s", args, err, errs.String())
		}
		return out.Bytes()
	}
	if _, err := decryptStream(&bytesSource{data: run(madeUp(1000), "--store")}, madeUpPassphrase, 1000); err == nil {
		t.Error("opened what gpg only stored")
	}
	for _, size := range []int{0, 513, passwordChunk + 1, 1_500_000} {
		want := madeUp(size)
		if got := run(encryptStream(t, want, madeUpPassphrase, 10_000), "--decrypt"); !bytes.Equal(got, want) {
			t.Errorf("gpg reads something else from our %d bytes", size)
		}
		for _, args := range [][]string{
			{"--symmetric"}, {"--symmetric", "--armor"}, {"--symmetric", "--armor", "--compress-algo", "none"},
			{"--symmetric", "--cipher-algo", "AES256", "--s2k-digest-algo", "SHA256", "--s2k-mode", "3"},
		} {
			theirs := run(want, args...)
			if got, err := decryptStream(&bytesSource{data: theirs}, madeUpPassphrase, 10_000); err != nil || !bytes.Equal(got, want) {
				t.Errorf("gpg %v, %d bytes: %v", args, size, err)
			}
			// Compressed or not, one whose integrity packet is cut off or altered is refused.
			if theirs[0]&0x80 != 0 {
				for _, cut := range []int{1, 10, 20, 22, 30} {
					if _, err := decryptStream(&bytesSource{data: theirs[:len(theirs)-cut]}, madeUpPassphrase, 10_000); err == nil {
						t.Errorf("gpg %v, %d bytes: passed for whole without its last %d", args, size, cut)
					}
				}
				theirs[len(theirs)-3] ^= 1
				if _, err := decryptStream(&bytesSource{data: theirs}, madeUpPassphrase, 10_000); err == nil {
					t.Errorf("gpg %v, %d bytes: passed for whole with another checksum", args, size)
				}
			}
		}
	}
}
