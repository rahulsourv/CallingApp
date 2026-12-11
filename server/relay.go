package main

// UDP media relay. Used when two phones can't reach each other directly (different networks, CGNAT, emulators).
// Clients bind with: [0xF0][side:1][token:16 ascii]; the relay replies [0xF1].
// After that every other datagram from one side is forwarded unchanged to the other side.

import (
	"log"
	"net"
	"sync"
	"time"
)

const (
	relayBind  = 0xF0
	relayBound = 0xF1
	tokenLen   = 16
)

type relaySession struct {
	addr     [2]*net.UDPAddr
	lastSeen time.Time
}

type Relay struct {
	conn     *net.UDPConn
	mu       sync.Mutex
	sessions map[string]*relaySession
	byAddr   map[string]*relayRoute
	Port     int
}

type relayRoute struct {
	s    *relaySession
	side int
}

func StartRelay(port int) *Relay {
	c, err := net.ListenUDP("udp", &net.UDPAddr{Port: port})
	if err != nil {
		log.Fatalf("relay listen: %v", err)
	}
	c.SetReadBuffer(8 << 20)
	c.SetWriteBuffer(8 << 20)
	r := &Relay{conn: c, sessions: map[string]*relaySession{}, byAddr: map[string]*relayRoute{}, Port: port}
	go r.loop()
	go r.gc()
	log.Printf("UDP relay on :%d", port)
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
		var dst *net.UDPAddr
		if route != nil {
			route.s.lastSeen = time.Now()
			dst = route.s.addr[1-route.side]
		}
		r.mu.Unlock()
		if dst != nil {
			r.conn.WriteToUDP(buf[:n], dst)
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
				delete(r.sessions, tok)
			}
		}
		r.mu.Unlock()
	}
}
