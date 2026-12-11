package main

// Minimal RFC 6455 WebSocket server implementation (no third-party libraries).

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

const wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
const maxMessage = 1 << 20

const (
	opCont  = 0x0
	opText  = 0x1
	opBin   = 0x2
	opClose = 0x8
	opPing  = 0x9
	opPong  = 0xA
)

type WSConn struct {
	conn net.Conn
	br   *bufio.Reader
	wmu  sync.Mutex
}

func headerHas(h http.Header, key, token string) bool {
	for _, v := range h.Values(key) {
		for _, part := range strings.Split(v, ",") {
			if strings.EqualFold(strings.TrimSpace(part), token) {
				return true
			}
		}
	}
	return false
}

// Upgrade performs the opening handshake and hijacks the HTTP connection.
func Upgrade(w http.ResponseWriter, r *http.Request) (*WSConn, error) {
	if r.Method != http.MethodGet || !headerHas(r.Header, "Connection", "upgrade") ||
		!headerHas(r.Header, "Upgrade", "websocket") || r.Header.Get("Sec-WebSocket-Version") != "13" {
		http.Error(w, "websocket upgrade required", http.StatusBadRequest)
		return nil, errors.New("not a websocket request")
	}
	key := r.Header.Get("Sec-WebSocket-Key")
	if key == "" {
		http.Error(w, "missing key", http.StatusBadRequest)
		return nil, errors.New("missing key")
	}
	h := sha1.Sum([]byte(key + wsGUID))
	accept := base64.StdEncoding.EncodeToString(h[:])
	hj, ok := w.(http.Hijacker)
	if !ok {
		return nil, errors.New("hijack unsupported")
	}
	c, rw, err := hj.Hijack()
	if err != nil {
		return nil, err
	}
	resp := "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n"
	if _, err := c.Write([]byte(resp)); err != nil {
		c.Close()
		return nil, err
	}
	if tc, ok := c.(*net.TCPConn); ok {
		tc.SetNoDelay(true)
	}
	return &WSConn{conn: c, br: rw.Reader}, nil
}

func (ws *WSConn) readFrame() (fin bool, op byte, payload []byte, err error) {
	var h [2]byte
	if _, err = io.ReadFull(ws.br, h[:]); err != nil {
		return
	}
	fin = h[0]&0x80 != 0
	op = h[0] & 0x0F
	masked := h[1]&0x80 != 0
	n := uint64(h[1] & 0x7F)
	switch n {
	case 126:
		var b [2]byte
		if _, err = io.ReadFull(ws.br, b[:]); err != nil {
			return
		}
		n = uint64(binary.BigEndian.Uint16(b[:]))
	case 127:
		var b [8]byte
		if _, err = io.ReadFull(ws.br, b[:]); err != nil {
			return
		}
		n = binary.BigEndian.Uint64(b[:])
	}
	if n > maxMessage {
		err = errors.New("frame too large")
		return
	}
	if !masked {
		err = errors.New("client frames must be masked")
		return
	}
	var mask [4]byte
	if _, err = io.ReadFull(ws.br, mask[:]); err != nil {
		return
	}
	payload = make([]byte, n)
	if _, err = io.ReadFull(ws.br, payload); err != nil {
		return
	}
	for i := range payload {
		payload[i] ^= mask[i%4]
	}
	return
}

// ReadMessage returns the next complete text/binary message, answering pings itself.
func (ws *WSConn) ReadMessage() ([]byte, error) {
	var msg []byte
	var started bool
	for {
		ws.conn.SetReadDeadline(time.Now().Add(75 * time.Second))
		fin, op, p, err := ws.readFrame()
		if err != nil {
			return nil, err
		}
		switch op {
		case opPing:
			ws.writeFrame(opPong, p)
			continue
		case opPong:
			continue
		case opClose:
			ws.writeFrame(opClose, nil)
			return nil, io.EOF
		case opText, opBin:
			msg = p
			started = true
		case opCont:
			if !started {
				return nil, errors.New("unexpected continuation")
			}
			if len(msg)+len(p) > maxMessage {
				return nil, errors.New("message too large")
			}
			msg = append(msg, p...)
		default:
			return nil, errors.New("bad opcode")
		}
		if fin {
			return msg, nil
		}
	}
}

func (ws *WSConn) writeFrame(op byte, p []byte) error {
	ws.wmu.Lock()
	defer ws.wmu.Unlock()
	hdr := make([]byte, 0, 10)
	hdr = append(hdr, 0x80|op)
	switch n := len(p); {
	case n < 126:
		hdr = append(hdr, byte(n))
	case n <= 0xFFFF:
		hdr = append(hdr, 126, byte(n>>8), byte(n))
	default:
		hdr = append(hdr, 127)
		hdr = binary.BigEndian.AppendUint64(hdr, uint64(n))
	}
	ws.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	if _, err := ws.conn.Write(hdr); err != nil {
		return err
	}
	_, err := ws.conn.Write(p)
	return err
}

func (ws *WSConn) WriteText(p []byte) error   { return ws.writeFrame(opText, p) }
func (ws *WSConn) WriteBinary(p []byte) error { return ws.writeFrame(opBin, p) }
func (ws *WSConn) Ping() error                { return ws.writeFrame(opPing, nil) }
func (ws *WSConn) Close() error               { return ws.conn.Close() }
