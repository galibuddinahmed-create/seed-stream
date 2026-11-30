package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"time"
)

// A phone that has been paired. Only a hash of its token is kept.
type Device struct {
	Name      string    `json:"name"`
	TokenHash string    `json:"token_hash"`
	Added     time.Time `json:"added"`
	LastSeen  time.Time `json:"last_seen"`
}

type Config struct {
	ID          string   `json:"id"`
	Name        string   `json:"name"`
	Port        int      `json:"port"`
	DownloadDir string   `json:"download_dir"`
	AlwaysAwake bool     `json:"always_awake"`
	Devices     []Device `json:"devices"`
}

// Settings and paired phones, saved in config.json in the server's own folder.
type Settings struct {
	mu   sync.Mutex
	path string
	c    Config

	// Pairing: a 6-digit code shown on the PC, typed into the phone.
	code       string
	failures   []time.Time
	lockedTill time.Time
}

func homeDir() string {
	if dir := os.Getenv("SEEDSTREAM_HOME"); dir != "" {
		return dir
	}
	home, err := os.UserHomeDir()
	if err != nil {
		home = "."
	}
	if runtime.GOOS == "windows" {
		// Not AppData: files there can be invisible to Task Scheduler (see the repo's CLAUDE.md).
		return filepath.Join(home, "SeedStreamServer")
	}
	return filepath.Join(home, ".seed-stream-server")
}

func defaultDownloadDir(home string) string {
	if runtime.GOOS == "windows" {
		if user, err := os.UserHomeDir(); err == nil {
			return filepath.Join(user, "Videos", "Seed Stream")
		}
	}
	return filepath.Join(home, "downloads")
}

func loadSettings(home string) (*Settings, error) {
	s := &Settings{path: filepath.Join(home, "config.json")}
	if data, err := os.ReadFile(s.path); err == nil {
		if err := json.Unmarshal(data, &s.c); err != nil {
			return nil, fmt.Errorf("config.json is damaged: %w", err)
		}
	}
	if s.c.ID == "" {
		s.c.ID = randomHex(8)
	}
	if s.c.Name == "" {
		s.c.Name, _ = os.Hostname()
	}
	if s.c.Port == 0 {
		s.c.Port = 8710
	}
	if s.c.DownloadDir == "" {
		s.c.DownloadDir = defaultDownloadDir(home)
	}
	s.code = newCode()
	return s, s.saveLocked()
}

func (s *Settings) Get() Config {
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.c
	c.Devices = append([]Device(nil), s.c.Devices...)
	return c
}

func (s *Settings) Update(change func(*Config)) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	change(&s.c)
	return s.saveLocked()
}

func (s *Settings) saveLocked() error {
	if err := os.MkdirAll(filepath.Dir(s.path), 0o755); err != nil {
		return err
	}
	data, _ := json.MarshalIndent(s.c, "", "  ")
	temp := s.path + ".tmp"
	if err := os.WriteFile(temp, data, 0o600); err != nil {
		return err
	}
	return os.Rename(temp, s.path)
}

// ---------------------------------------------------------------- pairing

func (s *Settings) Code() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.code
}

var errLocked = fmt.Errorf("too many wrong codes")

// Pair checks the code shown on the PC and, if it's right, returns a new token for the phone.
func (s *Settings) Pair(code, device string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	if now.Before(s.lockedTill) {
		return "", errLocked
	}
	if subtle.ConstantTimeCompare([]byte(code), []byte(s.code)) != 1 {
		recent := s.failures[:0]
		for _, at := range s.failures {
			if now.Sub(at) < 10*time.Minute {
				recent = append(recent, at)
			}
		}
		s.failures = append(recent, now)
		if len(s.failures) >= 5 {
			// Six digits can't be guessed in five tries; a new code makes old guesses worthless too.
			s.lockedTill = now.Add(5 * time.Minute)
			s.failures = nil
			s.code = newCode()
			return "", errLocked
		}
		return "", fmt.Errorf("wrong code")
	}
	if device == "" {
		device = "Phone"
	}
	if len(device) > 60 {
		device = device[:60]
	}
	token := randomHex(32)
	s.c.Devices = append(s.c.Devices, Device{Name: device, TokenHash: hashToken(token), Added: now, LastSeen: now})
	s.code = newCode() // a code works once
	s.failures = nil
	return token, s.saveLocked()
}

// Allowed says whether a token belongs to a paired phone.
func (s *Settings) Allowed(token string) bool {
	if token == "" {
		return false
	}
	want := hashToken(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := range s.c.Devices {
		if subtle.ConstantTimeCompare([]byte(want), []byte(s.c.Devices[i].TokenHash)) == 1 {
			if time.Since(s.c.Devices[i].LastSeen) > time.Hour {
				s.c.Devices[i].LastSeen = time.Now()
				_ = s.saveLocked()
			}
			return true
		}
	}
	return false
}

func (s *Settings) Forget(index int) error {
	return s.Update(func(c *Config) {
		if index >= 0 && index < len(c.Devices) {
			c.Devices = append(c.Devices[:index], c.Devices[index+1:]...)
		}
	})
}

func hashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func randomHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b)
}

func newCode() string {
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		panic(err)
	}
	return fmt.Sprintf("%06d", n.Int64())
}
