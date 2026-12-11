package main

// Real-time gateway: one WebSocket per device, JSON messages with a "t" (type) field.

import (
	"encoding/json"
	"log"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

type Client struct {
	user *User
	ws   *WSConn
	send chan []byte
	fg   bool // the app is on screen (guarded by Hub.mu)
}

// A call to someone whose phone is asleep: their phone is woken by push and gets the invite when it connects.
type pendingCall struct {
	id      string
	from    int64
	invite  []byte
	expires time.Time
}

type Hub struct {
	store    *Store
	relay    *Relay
	mu       sync.Mutex
	clients  map[int64]map[*Client]bool
	lastSeen map[int64]int64
	pending  map[int64]*pendingCall
	pusher   *Pusher
}

func NewHub(s *Store, r *Relay, p *Pusher) *Hub {
	return &Hub{store: s, relay: r, pusher: p, clients: map[int64]map[*Client]bool{}, lastSeen: map[int64]int64{}, pending: map[int64]*pendingCall{}}
}

// awake: one of the user's devices has the app on screen (no push needed).
func (h *Hub) awake(id int64) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	for c := range h.clients[id] {
		if c.fg {
			return true
		}
	}
	return false
}

func clip(s string, n int) string {
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n-1]) + "…"
}

// pushMessage wakes members whose app isn't on screen.
func (h *Hub) pushMessage(e *Event) {
	if h.pusher == nil || e.Kind != "msg" || e.Msg == nil {
		return
	}
	from := h.store.User(e.Msg.From)
	conv := h.store.Conv(e.Msg.Conv)
	if from == nil || conv == nil {
		return
	}
	title := from.DisplayName
	if conv.Kind == "group" {
		title = from.DisplayName + " @ " + conv.Name
	}
	body := clip(e.Msg.Text, 300)
	if e.Msg.Kind == "call" {
		body = "Call"
	}
	data := map[string]string{"t": "msg", "conv": itoa(conv.ID), "id": itoa(e.Msg.ID), "from": itoa(from.ID), "title": title, "body": body}
	for _, u := range e.To {
		if u != e.Msg.From && !h.awake(u) {
			h.pusher.Send(h.store.PushTokens(u), data, 24*time.Hour)
		}
	}
}

func itoa(v int64) string { return strconv.FormatInt(v, 10) }

func mustJSON(v any) []byte {
	b, _ := json.Marshal(v)
	return b
}

func (c *Client) push(b []byte) {
	select {
	case c.send <- b:
	default: // slow client: drop; it will resync on reconnect
		log.Printf("drop message for user %d (slow client)", c.user.ID)
	}
}

func (h *Hub) toUser(id int64, b []byte) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	cs := h.clients[id]
	for c := range cs {
		c.push(b)
	}
	return len(cs) > 0
}

func (h *Hub) online(id int64) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.clients[id]) > 0
}

func (h *Hub) broadcastEvent(e *Event) {
	if e == nil {
		return
	}
	if e.Conv != nil { // members may not know each other yet: send profiles first
		users := []PublicUser{}
		for _, m := range e.Conv.Members {
			if u := h.store.User(m); u != nil {
				users = append(users, u.Public())
			}
		}
		ub := mustJSON(map[string]any{"t": "users", "users": users})
		for _, m := range e.Conv.Members {
			h.toUser(m, ub)
		}
	}
	b := mustJSON(map[string]any{"t": "event", "event": e})
	for _, u := range e.To {
		h.toUser(u, b)
	}
	h.pushMessage(e)
}

func (h *Hub) presence(user int64, online bool) {
	h.mu.Lock()
	if !online {
		h.lastSeen[user] = now()
	}
	ls := h.lastSeen[user]
	h.mu.Unlock()
	b := mustJSON(map[string]any{"t": "presence", "user": user, "online": online, "lastSeen": ls})
	for _, u := range h.store.Contacts(user) {
		if u.ID != user {
			h.toUser(u.ID, b)
		}
	}
}

func (h *Hub) ServeWS(w http.ResponseWriter, r *http.Request) {
	u := h.store.UserByToken(r.URL.Query().Get("token"))
	if u == nil {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	ws, err := Upgrade(w, r)
	if err != nil {
		return
	}
	c := &Client{user: u, ws: ws, send: make(chan []byte, 1024)}
	h.mu.Lock()
	if h.clients[u.ID] == nil {
		h.clients[u.ID] = map[*Client]bool{}
	}
	first := len(h.clients[u.ID]) == 0
	h.clients[u.ID][c] = true
	var ring []byte
	if p := h.pending[u.ID]; p != nil {
		if time.Now().Before(p.expires) {
			ring = p.invite
		}
		delete(h.pending, u.ID)
	}
	h.mu.Unlock()
	if ring != nil {
		c.push(ring)
	}
	log.Printf("user %d (%s) connected from %s", u.ID, u.Username, r.RemoteAddr)
	if first {
		h.presence(u.ID, true)
	}

	done := make(chan struct{})
	go func() { // writer
		ping := time.NewTicker(25 * time.Second)
		defer ping.Stop()
		for {
			select {
			case b := <-c.send:
				if ws.WriteText(b) != nil {
					ws.Close()
					return
				}
			case <-ping.C:
				if ws.Ping() != nil {
					ws.Close()
					return
				}
			case <-done:
				return
			}
		}
	}()

	for {
		msg, err := ws.ReadMessage()
		if err != nil {
			break
		}
		h.handle(c, msg)
	}
	close(done)
	ws.Close()
	h.mu.Lock()
	delete(h.clients[u.ID], c)
	last := len(h.clients[u.ID]) == 0
	h.mu.Unlock()
	log.Printf("user %d disconnected", u.ID)
	if last {
		h.presence(u.ID, false)
	}
}

type inMsg struct {
	T        string          `json:"t"`
	Req      string          `json:"req"`
	After    int64           `json:"after"`
	Conv     int64           `json:"conv"`
	ClientID string          `json:"clientId"`
	Kind     string          `json:"kind"`
	Text     string          `json:"text"`
	UpTo     int64           `json:"upTo"`
	State    string          `json:"state"`
	User     int64           `json:"user"`
	Name     string          `json:"name"`
	Members  []int64         `json:"members"`
	Sub      string          `json:"sub"`
	CallID   string          `json:"callId"`
	To       int64           `json:"to"`
	Data     json.RawMessage `json:"data"`
	Token    string          `json:"token"`
	On       bool            `json:"on"`
}

func (h *Hub) handle(c *Client, raw []byte) {
	var m inMsg
	if err := json.Unmarshal(raw, &m); err != nil {
		return
	}
	me := c.user.ID
	reply := func(v map[string]any) {
		if m.Req != "" {
			v["req"] = m.Req
		}
		c.push(mustJSON(v))
	}
	switch m.T {
	case "sync":
		c.push(mustJSON(map[string]any{"t": "users", "users": h.store.Contacts(me)}))
		h.mu.Lock()
		pres := map[string]any{}
		for _, u := range h.store.Contacts(me) {
			pres[itoa(u.ID)] = map[string]any{"online": len(h.clients[u.ID]) > 0, "lastSeen": h.lastSeen[u.ID]}
		}
		h.mu.Unlock()
		after := m.After
		for {
			evs := h.store.EventsFor(me, after, 500)
			if len(evs) == 0 {
				break
			}
			c.push(mustJSON(map[string]any{"t": "events", "events": evs}))
			after = evs[len(evs)-1].ID
		}
		c.push(mustJSON(map[string]any{"t": "synced", "presence": pres}))

	case "send":
		if m.Text == "" || len(m.Text) > 16000 {
			return
		}
		kind := m.Kind
		if kind == "" {
			kind = "text"
		}
		ev, id, dup, err := h.store.AddMessage(me, m.Conv, m.ClientID, kind, m.Text)
		if err != nil {
			reply(map[string]any{"t": "error", "error": err.Error()})
			return
		}
		reply(map[string]any{"t": "ack", "clientId": m.ClientID, "id": id, "conv": m.Conv})
		if !dup {
			h.broadcastEvent(ev)
		}

	case "receipt":
		if m.State != "delivered" && m.State != "read" {
			return
		}
		ev, err := h.store.AddReceipt(me, m.Conv, m.UpTo, m.State)
		if err == nil {
			h.broadcastEvent(ev)
		}

	case "typing":
		conv := h.store.Conv(m.Conv)
		if conv == nil || !isMember(conv, me) {
			return
		}
		b := mustJSON(map[string]any{"t": "typing", "conv": m.Conv, "user": me})
		for _, u := range conv.Members {
			if u != me {
				h.toUser(u, b)
			}
		}

	case "dm":
		if h.store.User(m.User) == nil || m.User == me {
			reply(map[string]any{"t": "error", "error": "no such user"})
			return
		}
		conv, ev := h.store.FindOrCreateDM(me, m.User)
		if ev != nil {
			h.broadcastEvent(ev)
		}
		reply(map[string]any{"t": "conv_ok", "conv": conv})

	case "group":
		if m.Name == "" || len(m.Members) == 0 {
			reply(map[string]any{"t": "error", "error": "name and members required"})
			return
		}
		conv, ev := h.store.CreateGroup(me, m.Name, m.Members)
		h.broadcastEvent(ev)
		reply(map[string]any{"t": "conv_ok", "conv": conv})

	case "call":
		h.handleCall(c, &m)

	case "push": // this device's FCM token
		h.store.SetPushToken(me, m.Token)

	case "unpush": // signed out on that phone
		h.store.DropPushToken(m.Token)

	case "fg": // app came on screen / went to the background
		h.mu.Lock()
		c.fg = m.On
		h.mu.Unlock()
	}
}

// Call signalling is forwarded peer-to-peer through the server; the server adds a relay allocation on invite.
func (h *Hub) handleCall(c *Client, m *inMsg) {
	me := c.user.ID
	out := map[string]any{"t": "call", "sub": m.Sub, "callId": m.CallID, "from": me, "data": m.Data}
	switch m.Sub {
	case "invite":
		tokens := []string(nil)
		if h.pusher != nil && !h.awake(m.To) {
			tokens = h.store.PushTokens(m.To)
		}
		online := h.online(m.To)
		if !online && len(tokens) == 0 {
			c.push(mustJSON(map[string]any{"t": "call", "sub": "unavailable", "callId": m.CallID, "from": m.To}))
			return
		}
		tok := h.relay.Allocate()
		out["relayPort"] = h.relay.Port
		out["relayToken"] = tok
		out["relayWs"] = true
		out["fromName"] = c.user.DisplayName
		c.push(mustJSON(map[string]any{"t": "call", "sub": "relay", "callId": m.CallID, "relayPort": h.relay.Port, "relayToken": tok, "relayWs": true}))
		inv := mustJSON(out)
		if online {
			h.toUser(m.To, inv)
		} else { // asleep: ring as soon as the woken phone connects
			h.mu.Lock()
			h.pending[m.To] = &pendingCall{id: m.CallID, from: me, invite: inv, expires: time.Now().Add(40 * time.Second)}
			h.mu.Unlock()
		}
		if len(tokens) > 0 {
			video := "0"
			if strings.Contains(string(m.Data), `"video":true`) {
				video = "1"
			}
			h.pusher.Send(tokens, map[string]string{"t": "call", "callId": m.CallID, "from": itoa(me), "name": c.user.DisplayName, "video": video}, 40*time.Second)
		}
	case "ringing", "accept", "reject", "busy", "end", "update":
		if m.Sub == "end" {
			h.mu.Lock()
			if p := h.pending[m.To]; p != nil && p.id == m.CallID {
				delete(h.pending, m.To)
			}
			h.mu.Unlock()
		}
		h.toUser(m.To, mustJSON(out))
		if m.Sub == "accept" { // other devices of the callee stop ringing
			h.mu.Lock()
			for oc := range h.clients[me] {
				if oc != c {
					oc.push(mustJSON(map[string]any{"t": "call", "sub": "answered_elsewhere", "callId": m.CallID}))
				}
			}
			h.mu.Unlock()
		}
	}
}
