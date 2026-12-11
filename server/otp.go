package main

// Development-only OTP: codes are printed in the server log instead of sent by SMS.
// Enabled with -dev-otp, for emulator testing before Firebase is configured.

import (
	"crypto/rand"
	"crypto/subtle"
	"fmt"
	"log"
	"math/big"
	"regexp"
	"sync"
	"time"
)

var phoneRe = regexp.MustCompile(`^\+[1-9][0-9]{6,14}$`)

type otpEntry struct {
	code     string
	expires  time.Time
	sent     time.Time
	attempts int
}

type DevOTP struct {
	mu sync.Mutex
	m  map[string]*otpEntry
}

func NewDevOTP() *DevOTP { return &DevOTP{m: map[string]*otpEntry{}} }

func (d *DevOTP) Start(phone string) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	if e := d.m[phone]; e != nil && time.Since(e.sent) < 30*time.Second {
		return fmt.Errorf("wait %ds before asking for a new code", 30-int(time.Since(e.sent).Seconds()))
	}
	n, _ := rand.Int(rand.Reader, big.NewInt(1_000_000))
	code := fmt.Sprintf("%06d", n.Int64())
	d.m[phone] = &otpEntry{code: code, expires: time.Now().Add(5 * time.Minute), sent: time.Now()}
	log.Printf("DEV OTP for %s: %s", phone, code)
	return nil
}

func (d *DevOTP) Verify(phone, code string) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	e := d.m[phone]
	if e == nil || time.Now().After(e.expires) || e.attempts >= 5 {
		return false
	}
	e.attempts++
	if subtle.ConstantTimeCompare([]byte(e.code), []byte(code)) != 1 {
		return false
	}
	delete(d.m, phone)
	return true
}
