package main

// In-memory store. Everything is served from memory; changes are saved every second either to a JSON
// snapshot (local development) or to MongoDB (hosting, e.g. Render, whose disk is wiped on every deploy).

import (
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log"
	"os"
	"sort"
	"strings"
	"sync"
	"time"
)

type User struct {
	ID          int64    `json:"id" bson:"_id"`
	Username    string   `json:"username"`
	DisplayName string   `json:"displayName"`
	Phone       string   `json:"phone,omitempty" bson:",omitempty"`
	Salt        string   `json:"salt,omitempty"`
	Hash        string   `json:"hash,omitempty"`
	Created     int64    `json:"created"`
	Push        []string `json:"push,omitempty" bson:"push,omitempty"` // FCM device tokens
}

type PublicUser struct {
	ID          int64  `json:"id"`
	Username    string `json:"username"`
	DisplayName string `json:"displayName"`
	Phone       string `json:"phone,omitempty"`
}

func (u *User) Public() PublicUser {
	name := u.DisplayName
	if name == "" {
		name = u.Username
	}
	return PublicUser{u.ID, u.Username, name, u.Phone}
}

type Conv struct {
	ID        int64   `json:"id" bson:"_id"`
	Kind      string  `json:"kind"` // "dm" | "group"
	Name      string  `json:"name"`
	Members   []int64 `json:"members"`
	CreatedBy int64   `json:"createdBy"`
	Created   int64   `json:"created"`
}

type Message struct {
	ID       int64  `json:"id"`
	Conv     int64  `json:"conv"`
	From     int64  `json:"from"`
	ClientID string `json:"clientId"`
	Kind     string `json:"kind"`
	Text     string `json:"text"`
	TS       int64  `json:"ts"`
}

type Receipt struct {
	Conv  int64  `json:"conv"`
	User  int64  `json:"user"`
	UpTo  int64  `json:"upTo"`
	State string `json:"state"` // "delivered" | "read"
}

// Event is the unit of sync: every client keeps the last event id it has seen.
type Event struct {
	ID      int64    `json:"id" bson:"_id"`
	Kind    string   `json:"kind"` // "msg" | "receipt" | "conv"
	To      []int64  `json:"to"`
	TS      int64    `json:"ts"`
	Msg     *Message `json:"msg,omitempty" bson:",omitempty"`
	Receipt *Receipt `json:"receipt,omitempty" bson:",omitempty"`
	Conv    *Conv    `json:"conv,omitempty" bson:",omitempty"`
}

type snapshot struct {
	NextID int64            `json:"nextId"`
	Users  []*User          `json:"users"`
	Convs  []*Conv          `json:"convs"`
	Events []*Event         `json:"events"`
	Tokens map[string]int64 `json:"tokens,omitempty"`      // old files: raw tokens
	Hashes map[string]int64 `json:"tokenHashes,omitempty"` // sha256(token) -> user id
}

// Only a hash of each session token is kept, so a leaked database or file can't be used to sign in.
func tokenHash(tok string) string {
	h := sha256.Sum256([]byte(tok))
	return hex.EncodeToString(h[:])
}

// changes since the last save (what MongoDB needs to write).
type delta struct {
	NextID int64
	Users  []User
	Convs  []Conv
	Events []*Event
	Tokens map[string]int64
}

func (d *delta) empty() bool {
	return len(d.Users) == 0 && len(d.Convs) == 0 && len(d.Events) == 0 && len(d.Tokens) == 0
}

type Store struct {
	mu       sync.Mutex
	path     string
	nextID   int64
	users    map[int64]*User
	byName   map[string]*User
	byPhone  map[string]*User
	convs    map[int64]*Conv
	events   []*Event
	tokens   map[string]int64 // tokenHash -> user id
	clientID map[string]int64 // "user:clientId" -> message id (dedupe resends)
	dirty    bool

	db         *MongoStore
	dirtyUsers map[int64]bool
	dirtyConvs map[int64]bool
	newTokens  map[string]int64
	savedEvent int // events[:savedEvent] are in the database
}

// NewStore loads from MongoDB when db is set, otherwise from the JSON file at path.
func NewStore(path string, db *MongoStore) *Store {
	s := &Store{path: path, nextID: 1, users: map[int64]*User{}, byName: map[string]*User{}, byPhone: map[string]*User{},
		convs: map[int64]*Conv{}, tokens: map[string]int64{}, clientID: map[string]int64{},
		db: db, dirtyUsers: map[int64]bool{}, dirtyConvs: map[int64]bool{}, newTokens: map[string]int64{}}
	var snap *snapshot
	imported := false
	if db != nil {
		var err error
		if snap, err = db.Load(); err != nil {
			log.Fatalf("MongoDB load: %v", err)
		}
		// First run on an empty database: bring over the local JSON data once.
		if len(snap.Users) == 0 {
			if b, err := os.ReadFile(path); err == nil {
				var fs snapshot
				if json.Unmarshal(b, &fs) == nil && len(fs.Users) > 0 {
					snap, imported = &fs, true
				}
			}
		}
	} else if b, err := os.ReadFile(path); err == nil {
		snap = &snapshot{}
		if err := json.Unmarshal(b, snap); err != nil {
			log.Fatalf("corrupt %s: %v", path, err)
		}
	}
	if snap != nil {
		if snap.NextID > 0 {
			s.nextID = snap.NextID
		}
		for _, u := range snap.Users {
			s.users[u.ID] = u
			s.byName[strings.ToLower(u.Username)] = u
			if u.Phone != "" {
				s.byPhone[u.Phone] = u
			}
		}
		for _, c := range snap.Convs {
			s.convs[c.ID] = c
		}
		s.events = snap.Events
		for _, e := range s.events {
			if e.Msg != nil {
				s.clientID[key(e.Msg.From, e.Msg.ClientID)] = e.Msg.ID
			}
		}
		for tok, id := range snap.Tokens {
			s.tokens[tokenHash(tok)] = id
			s.dirty = true // rewrite the file without raw tokens
		}
		for h, id := range snap.Hashes {
			s.tokens[h] = id
		}
		s.savedEvent = len(s.events)
		if imported {
			s.savedEvent = 0
			for id := range s.users {
				s.dirtyUsers[id] = true
			}
			for id := range s.convs {
				s.dirtyConvs[id] = true
			}
			for h, id := range s.tokens {
				s.newTokens[h] = id
			}
			s.dirty = true
			log.Printf("MongoDB was empty: importing %s", path)
		}
		log.Printf("loaded %d users, %d conversations, %d events", len(s.users), len(s.convs), len(s.events))
	}
	go s.flushLoop()
	return s
}

func key(user int64, clientID string) string { return itoa(user) + ":" + clientID }

func (s *Store) flushLoop() {
	for range time.Tick(time.Second) {
		if s.db != nil {
			s.flushDB()
			continue
		}
		s.mu.Lock()
		if !s.dirty {
			s.mu.Unlock()
			continue
		}
		snap := snapshot{NextID: s.nextID, Events: s.events, Hashes: s.tokens}
		for _, u := range s.users {
			snap.Users = append(snap.Users, u)
		}
		for _, c := range s.convs {
			snap.Convs = append(snap.Convs, c)
		}
		b, err := json.Marshal(snap)
		s.dirty = false
		s.mu.Unlock()
		if err == nil {
			tmp := s.path + ".tmp"
			if os.WriteFile(tmp, b, 0o600) == nil {
				os.Rename(tmp, s.path)
			}
		}
	}
}

// flushDB hands what changed to MongoDB. The MongoStore keeps anything it fails to write and retries.
func (s *Store) flushDB() {
	s.mu.Lock()
	d := &delta{NextID: s.nextID, Tokens: s.newTokens}
	for id := range s.dirtyUsers {
		d.Users = append(d.Users, *s.users[id])
	}
	for id := range s.dirtyConvs {
		d.Convs = append(d.Convs, *s.convs[id])
	}
	d.Events = append(d.Events, s.events[s.savedEvent:]...)
	s.savedEvent = len(s.events)
	s.dirtyUsers = map[int64]bool{}
	s.dirtyConvs = map[int64]bool{}
	s.newTokens = map[string]int64{}
	s.dirty = false
	s.mu.Unlock()
	s.db.Save(d)
}

// setToken records a new session (caller holds s.mu).
func (s *Store) setToken(tok string, id int64) {
	h := tokenHash(tok)
	s.tokens[h] = id
	s.newTokens[h] = id
	s.dirty = true
}

func (s *Store) touchUser(u *User) { s.dirtyUsers[u.ID] = true; s.dirty = true }
func (s *Store) touchConv(c *Conv) { s.dirtyConvs[c.ID] = true; s.dirty = true }

func (s *Store) newID() int64 { id := s.nextID; s.nextID++; return id }

func randHex(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return hex.EncodeToString(b)
}

func hashPassword(pw, saltHex string) string {
	salt, _ := hex.DecodeString(saltHex)
	k, _ := pbkdf2.Key(sha256.New, pw, salt, 210_000, 32)
	return hex.EncodeToString(k)
}

var ErrTaken = errors.New("username taken")
var ErrBadLogin = errors.New("wrong username or password")

func (s *Store) Register(username, display, password string) (*User, string, error) {
	salt := randHex(16)
	hash := hashPassword(password, salt)
	s.mu.Lock()
	defer s.mu.Unlock()
	lname := strings.ToLower(username)
	if _, ok := s.byName[lname]; ok {
		return nil, "", ErrTaken
	}
	u := &User{ID: s.newID(), Username: username, DisplayName: display, Salt: salt, Hash: hash, Created: now()}
	s.users[u.ID] = u
	s.byName[lname] = u
	s.touchUser(u)
	tok := randHex(24)
	s.setToken(tok, u.ID)
	return u, tok, nil
}

func (s *Store) Login(username, password string) (*User, string, error) {
	s.mu.Lock()
	u := s.byName[strings.ToLower(username)]
	s.mu.Unlock()
	if u == nil || u.Hash == "" {
		hashPassword(password, "00") // same work either way, so timing doesn't reveal which accounts exist
		return nil, "", ErrBadLogin
	}
	if subtle.ConstantTimeCompare([]byte(hashPassword(password, u.Salt)), []byte(u.Hash)) != 1 {
		return nil, "", ErrBadLogin
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tok := randHex(24)
	s.setToken(tok, u.ID)
	return u, tok, nil
}

func (s *Store) UserByToken(tok string) *User {
	s.mu.Lock()
	defer s.mu.Unlock()
	if tok == "" {
		return nil
	}
	if id, ok := s.tokens[tokenHash(tok)]; ok {
		return s.users[id]
	}
	return nil
}

// SetPushToken ties an FCM device token to a user (a phone belongs to one account at a time).
func (s *Store) SetPushToken(id int64, token string) {
	if token == "" || len(token) > 4096 {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	u := s.users[id]
	if u == nil {
		return
	}
	for _, o := range s.users {
		if o.ID == id {
			continue
		}
		if i := indexOf(o.Push, token); i >= 0 {
			o.Push = append(o.Push[:i:i], o.Push[i+1:]...)
			s.touchUser(o)
		}
	}
	if indexOf(u.Push, token) >= 0 {
		return
	}
	u.Push = append(u.Push, token)
	if len(u.Push) > 5 {
		u.Push = u.Push[len(u.Push)-5:]
	}
	s.touchUser(u)
}

func (s *Store) DropPushToken(token string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, u := range s.users {
		if i := indexOf(u.Push, token); i >= 0 {
			u.Push = append(u.Push[:i:i], u.Push[i+1:]...)
			s.touchUser(u)
		}
	}
}

func (s *Store) PushTokens(id int64) []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	if u := s.users[id]; u != nil {
		return append([]string(nil), u.Push...)
	}
	return nil
}

func indexOf(list []string, v string) int {
	for i, x := range list {
		if x == v {
			return i
		}
	}
	return -1
}

func (s *Store) User(id int64) *User {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.users[id]
}

func (s *Store) Search(q string, exclude int64) []PublicUser {
	q = strings.ToLower(strings.TrimSpace(q))
	qd := digits(q)
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []PublicUser{}
	for _, u := range s.users {
		if u.ID == exclude {
			continue
		}
		if q == "" || strings.Contains(strings.ToLower(u.Username), q) || strings.Contains(strings.ToLower(u.DisplayName), q) ||
			(len(qd) >= 6 && u.Phone != "" && strings.HasSuffix(digits(u.Phone), qd)) {
			out = append(out, u.Public())
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Username < out[j].Username })
	if len(out) > 50 {
		out = out[:50]
	}
	return out
}

func isMember(c *Conv, u int64) bool {
	for _, m := range c.Members {
		if m == u {
			return true
		}
	}
	return false
}

func (s *Store) Conv(id int64) *Conv {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.convs[id]
}

func (s *Store) addEvent(e *Event) *Event {
	e.ID = s.newID()
	e.TS = now()
	s.events = append(s.events, e)
	s.dirty = true
	return e
}

// FindOrCreateDM returns the 1:1 conversation between a and b, and the event if it was created.
func (s *Store) FindOrCreateDM(a, b int64) (*Conv, *Event) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, c := range s.convs {
		if c.Kind == "dm" && isMember(c, a) && isMember(c, b) {
			return c, nil
		}
	}
	c := &Conv{ID: s.newID(), Kind: "dm", Members: []int64{a, b}, CreatedBy: a, Created: now()}
	s.convs[c.ID] = c
	s.touchConv(c)
	return c, s.addEvent(&Event{Kind: "conv", To: c.Members, Conv: c})
}

func (s *Store) CreateGroup(creator int64, name string, members []int64) (*Conv, *Event) {
	s.mu.Lock()
	defer s.mu.Unlock()
	set := map[int64]bool{creator: true}
	list := []int64{creator}
	for _, m := range members {
		if _, ok := s.users[m]; ok && !set[m] {
			set[m] = true
			list = append(list, m)
		}
	}
	c := &Conv{ID: s.newID(), Kind: "group", Name: name, Members: list, CreatedBy: creator, Created: now()}
	s.convs[c.ID] = c
	s.touchConv(c)
	return c, s.addEvent(&Event{Kind: "conv", To: c.Members, Conv: c})
}

// AddMessage stores a message. dup=true when this clientId was already stored (client resend).
func (s *Store) AddMessage(from, convID int64, clientID, kind, text string) (ev *Event, msgID int64, dup bool, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.convs[convID]
	if c == nil || !isMember(c, from) {
		return nil, 0, false, errors.New("not a member")
	}
	if id, ok := s.clientID[key(from, clientID)]; ok && clientID != "" {
		return nil, id, true, nil
	}
	e := s.addEvent(&Event{Kind: "msg", To: c.Members})
	e.Msg = &Message{ID: e.ID, Conv: convID, From: from, ClientID: clientID, Kind: kind, Text: text, TS: e.TS}
	s.clientID[key(from, clientID)] = e.ID
	return e, e.ID, false, nil
}

func (s *Store) AddReceipt(user, convID, upTo int64, state string) (*Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.convs[convID]
	if c == nil || !isMember(c, user) {
		return nil, errors.New("not a member")
	}
	return s.addEvent(&Event{Kind: "receipt", To: c.Members, Receipt: &Receipt{Conv: convID, User: user, UpTo: upTo, State: state}}), nil
}

// EventsFor returns events visible to user with id > after (bounded).
func (s *Store) EventsFor(user, after int64, limit int) []*Event {
	s.mu.Lock()
	defer s.mu.Unlock()
	i := sort.Search(len(s.events), func(i int) bool { return s.events[i].ID > after })
	out := []*Event{}
	for ; i < len(s.events) && len(out) < limit; i++ {
		e := s.events[i]
		for _, t := range e.To {
			if t == user {
				out = append(out, e)
				break
			}
		}
	}
	return out
}

// Contacts: everyone who shares a conversation with user (including user).
func (s *Store) Contacts(user int64) []PublicUser {
	s.mu.Lock()
	defer s.mu.Unlock()
	seen := map[int64]bool{}
	out := []PublicUser{}
	for _, c := range s.convs {
		if !isMember(c, user) {
			continue
		}
		for _, m := range c.Members {
			if !seen[m] {
				seen[m] = true
				if u := s.users[m]; u != nil {
					out = append(out, u.Public())
				}
			}
		}
	}
	return out
}

func now() int64 { return time.Now().UnixMilli() }

func digits(s string) string {
	b := make([]byte, 0, len(s))
	for i := 0; i < len(s); i++ {
		if s[i] >= '0' && s[i] <= '9' {
			b = append(b, s[i])
		}
	}
	return string(b)
}

// PhoneLogin signs in the account for a verified phone number (E.164), creating it on first use.
func (s *Store) PhoneLogin(phone string) (u *User, tok string, isNew bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	u = s.byPhone[phone]
	if u == nil {
		isNew = true
		u = &User{ID: s.newID(), Username: phone, Phone: phone, Created: now()}
		s.users[u.ID] = u
		s.byPhone[phone] = u
		s.byName[strings.ToLower(phone)] = u
		s.touchUser(u)
	}
	tok = randHex(24)
	s.setToken(tok, u.ID)
	return u, tok, isNew || u.DisplayName == ""
}

func (s *Store) SetName(id int64, name string) *User {
	s.mu.Lock()
	defer s.mu.Unlock()
	u := s.users[id]
	if u != nil {
		u.DisplayName = name
		s.touchUser(u)
	}
	return u
}
