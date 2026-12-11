package main

// Media relay, used when two phones can't reach each other directly (different networks, CGNAT, emulators).
//
// UDP (best, when the host allows it): clients bind with [0xF0][side:1][token:16 ascii]; the relay replies [0xF1].
// After that every other datagram from one side is forwarded unchanged to the other side.
//
// WebSocket (hosts without UDP, such as Render): GET /relay?t=token&s=side. Each binary message is one
// datagram, same format. A side may use either; the relay bridges UDP <-> WebSocket.
// A WebSocket that can't keep up drops packets like UDP would, so delay never builds up on the server.

import (
	"log"
	"net"
	"net/http"
	"strconv"
	"sync"
	"time"
)

const (
	relayBind  = 0xF0
	relayBound = 0xF1
	tokenLen   = 16
)

type wsSide struct {
	ws  *WSConn
	out chan []byte
}

func (w *wsSide) send(p []byte) {
	b := make([]byte, len(p))
	copy(b, p)
	select {
	case w.out <- b:
	default: // full: drop, like a congested UDP path
	}
}

type relaySession struct {
	addr     [2]*net.UDPAddr
	ws       [2]*wsSide
	lastSeen time.Time
}

type Relay struct {
	conn     *net.UDPConn // nil when UDP is off
	mu       sync.Mutex
	sessions map[string]*relaySession
	byAddr   map[string]*relayRoute
	Port     int // 0 when UDP is off
}

type relayRoute struct {
	s    *relaySession
	side int
}

// StartRelay starts the relay; port 0 means WebSocket only.
func StartRelay(port int) *Relay {
	r := &Relay{sessions: map[string]*relaySession{}, byAddr: map[string]*relayRoute{}}
	if port > 0 {
		c, err := net.ListenUDP("udp", &net.UDPAddr{Port: port})
		if err != nil {
			log.Fatalf("relay listen: %v", err)
		}
		c.SetReadBuffer(8 << 20)
		c.SetWriteBuffer(8 << 20)
		r.conn, r.Port = c, port
		go r.loop()
		log.Printf("UDP relay on :%d (WebSocket relay at /relay too)", port)
	} else {
		log.Printf("UDP relay off; calls that can't connect directly use the WebSocket relay at /relay")
	}
	go r.gc()
	return r
}

// Allocate reserves a session token for a call.
func (r *Relay) Allocate() string {
	tok := randHex(tokenLen / 2)
	r.mu.Lock()
	r.sessions[tok] = &relaySession{lastSeen: time.Now()}
	r.mu.Unlock()
	return tok
}

// forward sends p to the other side of s (caller does not hold r.mu).
func (r *Relay) forward(s *relaySession, fromSide int, p []byte) {
	r.mu.Lock()
	s.lastSeen = time.Now()
	dst, dws := s.addr[1-fromSide], s.ws[1-fromSide]
	r.mu.Unlock()
	if dws != nil {
		dws.send(p)
	} else if dst != nil && r.conn != nil {
		r.conn.WriteToUDP(p, dst)
	}
}

func (r *Relay) loop() {
	buf := make([]byte, 2048)
	for {
		n, src, err := r.conn.ReadFromUDP(buf)
		if err != nil {
			continue
		}
		if n >= 2+tokenLen && buf[0] == relayBind {
			side := int(buf[1] & 1)
			tok := string(buf[2 : 2+tokenLen])
			r.mu.Lock()
			s := r.sessions[tok]
			if s != nil {
				if old := s.addr[side]; old != nil && old.String() != src.String() {
					delete(r.byAddr, old.String())
				}
				s.addr[side] = src
				s.lastSeen = time.Now()
				r.byAddr[src.String()] = &relayRoute{s, side}
			}
			r.mu.Unlock()
			if s != nil {
				r.conn.WriteToUDP([]byte{relayBound}, src)
			}
			continue
		}
		r.mu.Lock()
		route := r.byAddr[src.String()]
		r.mu.Unlock()
		if route != nil {
			r.forward(route.s, route.side, buf[:n])
		}
	}
}

// ServeWS is the WebSocket side of the relay: GET /relay?t=token&s=side.
func (r *Relay) ServeWS(w http.ResponseWriter, req *http.Request) {
	tok := req.URL.Query().Get("t")
	side, err := strconv.Atoi(req.URL.Query().Get("s"))
	r.mu.Lock()
	s := r.sessions[tok]
	r.mu.Unlock()
	if s == nil || err != nil || side < 0 || side > 1 {
		http.Error(w, "unknown relay session", http.StatusNotFound)
		return
	}
	ws, err := Upgrade(w, req)
	if err != nil {
		return
	}
	me := &wsSide{ws: ws, out: make(chan []byte, 256)}
	r.mu.Lock()
	old := s.ws[side]
	s.ws[side] = me
	s.lastSeen = time.Now()
	r.mu.Unlock()
	if old != nil {
		old.ws.Close()
	}
	done := make(chan struct{})
	go func() { // writer: one goroutine per side, so a slow phone never blocks the other one
		for {
			select {
			case p := <-me.out:
				if ws.WriteBinary(p) != nil {
					ws.Close()
					return
				}
			case <-done:
				return
			}
		}
	}()
	defer func() {
		close(done)
		ws.Close()
		r.mu.Lock()
		if s.ws[side] == me {
			s.ws[side] = nil
		}
		r.mu.Unlock()
	}()
	for {
		p, err := ws.ReadMessage()
		if err != nil {
			return
		}
		if len(p) >= 1 && p[0] == relayBind {
			me.send([]byte{relayBound})
			r.mu.Lock()
			s.lastSeen = time.Now()
			r.mu.Unlock()
			continue
		}
		if len(p) > 0 {
			r.forward(s, side, p)
		}
	}
}

func (r *Relay) gc() {
	for range time.Tick(30 * time.Second) {
		r.mu.Lock()
		for tok, s := range r.sessions {
			if time.Since(s.lastSeen) > 2*time.Minute {
				for _, a := range s.addr {
					if a != nil {
						delete(r.byAddr, a.String())
					}
				}
				for _, w := range s.ws {
					if w != nil {
						w.ws.Close()
					}
				}
				delete(r.sessions, tok)
			}
		}
		r.mu.Unlock()
	}
}
