package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// tiny WebSocket client for tests
type testWS struct {
	c  net.Conn
	br *bufio.Reader
}

func dialWS(t *testing.T, srv *httptest.Server, path string) *testWS {
	t.Helper()
	c, err := net.Dial("tcp", strings.TrimPrefix(srv.URL, "http://"))
	if err != nil {
		t.Fatal(err)
	}
	key := make([]byte, 16)
	rand.Read(key)
	req := "GET " + path + " HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " +
		base64.StdEncoding.EncodeToString(key) + "\r\nSec-WebSocket-Version: 13\r\n\r\n"
	c.Write([]byte(req))
	br := bufio.NewReader(c)
	status, _ := br.ReadString('\n')
	if !strings.Contains(status, "101") {
		t.Fatalf("handshake: %q", status)
	}
	for {
		l, _ := br.ReadString('\n')
		if l == "\r\n" {
			break
		}
	}
	return &testWS{c, br}
}

func (w *testWS) send(p []byte) {
	mask := []byte{1, 2, 3, 4}
	hdr := []byte{0x82}
	if len(p) < 126 {
		hdr = append(hdr, 0x80|byte(len(p)))
	} else {
		hdr = append(hdr, 0x80|126, byte(len(p)>>8), byte(len(p)))
	}
	hdr = append(hdr, mask...)
	m := make([]byte, len(p))
	for i := range p {
		m[i] = p[i] ^ mask[i%4]
	}
	w.c.Write(append(hdr, m...))
}

func (w *testWS) recv(t *testing.T) []byte {
	t.Helper()
	w.c.SetReadDeadline(time.Now().Add(3 * time.Second))
	h := make([]byte, 2)
	if _, err := w.br.Read(h[:1]); err != nil {
		t.Fatal(err)
	}
	w.br.Read(h[1:])
	n := int(h[1] & 0x7f)
	if n == 126 {
		b := make([]byte, 2)
		w.br.Read(b[:1])
		w.br.Read(b[1:])
		n = int(b[0])<<8 | int(b[1])
	}
	p := make([]byte, n)
	for off := 0; off < n; {
		k, err := w.br.Read(p[off:])
		if err != nil {
			t.Fatal(err)
		}
		off += k
	}
	return p
}

func TestRelayWebSocketAndUDP(t *testing.T) {
	r := StartRelay(0)
	l, _ := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	r.conn = l
	go r.loop()
	mux := http.NewServeMux()
	mux.HandleFunc("GET /relay", r.ServeWS)
	srv := httptest.NewServer(mux)
	defer srv.Close()

	// unknown token is refused
	resp, _ := http.Get(srv.URL + "/relay?t=nope&s=0")
	if resp.StatusCode != 404 {
		t.Fatalf("unknown token: %d", resp.StatusCode)
	}

	tok := r.Allocate()
	a := dialWS(t, srv, "/relay?t="+tok+"&s=0")
	b := dialWS(t, srv, "/relay?t="+tok+"&s=1")
	a.send([]byte{relayBind, 0})
	if p := a.recv(t); !bytes.Equal(p, []byte{relayBound}) {
		t.Fatalf("bind reply %v", p)
	}
	time.Sleep(50 * time.Millisecond)
	big := bytes.Repeat([]byte{7}, 1200)
	a.send(big)
	if p := b.recv(t); !bytes.Equal(p, big) {
		t.Fatalf("a->b got %d bytes", len(p))
	}
	b.send([]byte("pong"))
	if p := a.recv(t); string(p) != "pong" {
		t.Fatalf("b->a got %q", p)
	}

	// side 1 switches to UDP: the relay bridges UDP <-> WebSocket
	u, _ := net.DialUDP("udp", nil, l.LocalAddr().(*net.UDPAddr))
	u.Write(append([]byte{relayBind, 1}, tok...))
	buf := make([]byte, 2048)
	u.SetReadDeadline(time.Now().Add(3 * time.Second))
	if n, _ := u.Read(buf); n != 1 || buf[0] != relayBound {
		t.Fatalf("udp bind reply %v", buf[:n])
	}
	b.c.Close()
	time.Sleep(100 * time.Millisecond)
	u.Write([]byte("from-udp"))
	if p := a.recv(t); string(p) != "from-udp" {
		t.Fatalf("udp->ws got %q", p)
	}
	a.send([]byte("to-udp"))
	n, _ := u.Read(buf)
	if string(buf[:n]) != "to-udp" {
		t.Fatalf("ws->udp got %q", buf[:n])
	}
}

func TestStoreMigratesRawTokensAndHashes(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "data.json")
	old := `{"nextId":3,"users":[{"id":1,"username":"amy","displayName":"Amy","created":1}],"convs":[],"events":[],"tokens":{"rawtok":1}}`
	os.WriteFile(path, []byte(old), 0o600)
	s := NewStore(path, nil)
	if u := s.UserByToken("rawtok"); u == nil || u.ID != 1 {
		t.Fatal("old raw token no longer signs in")
	}
	if s.UserByToken("") != nil || s.UserByToken(tokenHash("rawtok")) != nil {
		t.Fatal("hash itself must not work as a token")
	}
	time.Sleep(1500 * time.Millisecond) // flush
	b, _ := os.ReadFile(path)
	if bytes.Contains(b, []byte("rawtok")) {
		t.Fatal("raw token still written to disk")
	}
	var snap snapshot
	json.Unmarshal(b, &snap)
	s2 := NewStore(path, nil)
	if u := s2.UserByToken("rawtok"); u == nil {
		t.Fatal("token lost after reload")
	}
	_, tok, _ := s2.Login("nobody", "x")
	_ = tok
}

func TestMergeKeepsNewest(t *testing.T) {
	a := &delta{NextID: 5, Users: []User{{ID: 1, DisplayName: "old"}}, Events: []*Event{{ID: 2}}, Tokens: map[string]int64{"h1": 1}}
	b := &delta{NextID: 7, Users: []User{{ID: 1, DisplayName: "new"}}, Events: []*Event{{ID: 3}}, Tokens: map[string]int64{"h2": 1}}
	m := merge(a, b)
	if m.NextID != 7 || len(m.Users) != 1 || m.Users[0].DisplayName != "new" || len(m.Events) != 2 || len(m.Tokens) != 2 {
		t.Fatalf("bad merge %+v", m)
	}
}
