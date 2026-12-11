package main

// Email + password accounts: the second sign-in option next to phone numbers.
// The account's username is the lower-cased email; passwords are PBKDF2-SHA256 hashed (store.go).

import (
	"regexp"
	"strings"
	"sync"
	"time"
)

var emailRe = regexp.MustCompile(`^[^\s@]{1,64}@[^\s@]+\.[^\s@]{2,}$`)

func normEmail(s string) string { return strings.ToLower(strings.TrimSpace(s)) }

// loginGuard locks an email for 15 minutes after 8 wrong passwords, to stop password guessing.
type loginGuard struct {
	mu sync.Mutex
	m  map[string]*guardEntry
}

type guardEntry struct {
	fails int
	until time.Time
}

func newLoginGuard() *loginGuard { return &loginGuard{m: map[string]*guardEntry{}} }

func (g *loginGuard) blocked(key string) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	e := g.m[key]
	return e != nil && time.Now().Before(e.until)
}

func (g *loginGuard) fail(key string) {
	g.mu.Lock()
	defer g.mu.Unlock()
	e := g.m[key]
	if e == nil || (!e.until.IsZero() && time.Now().After(e.until)) {
		e = &guardEntry{}
		g.m[key] = e
	}
	e.fails++
	if e.fails >= 8 {
		e.until = time.Now().Add(15 * time.Minute)
		e.fails = 0
	}
}

func (g *loginGuard) ok(key string) {
	g.mu.Lock()
	delete(g.m, key)
	g.mu.Unlock()
}
