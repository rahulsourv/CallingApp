package main

import (
	"encoding/json"
	"flag"
	"log"
	"net"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
)

var usernameRe = regexp.MustCompile(`^[a-zA-Z0-9_.]{3,24}$`)

func main() {
	// Hosts like Render pass settings as environment variables; flags win when both are given.
	defAddr := ":8080"
	if p := os.Getenv("PORT"); p != "" {
		defAddr = ":" + p
	}
	defRelay := 7001
	if v, err := strconv.Atoi(os.Getenv("RELAY_UDP_PORT")); err == nil {
		defRelay = v
	}
	addr := flag.String("addr", defAddr, "HTTP/WebSocket listen address (env PORT)")
	relayPort := flag.Int("relay", defRelay, "UDP relay port, 0 = WebSocket relay only (env RELAY_UDP_PORT)")
	data := flag.String("data", "data.json", "data file, used when no MongoDB is set")
	mongoURI := flag.String("mongo", os.Getenv("MONGODB_URI"), "MongoDB connection string (env MONGODB_URI)")
	mongoDB := flag.String("mongo-db", envOr("MONGODB_DB", "callingapp"), "MongoDB database name (env MONGODB_DB)")
	fbProject := flag.String("firebase-project", os.Getenv("FIREBASE_PROJECT"), "Firebase project ID for phone sign-in (env FIREBASE_PROJECT)")
	devOTP := flag.Bool("dev-otp", false, "allow log-printed OTP codes (development only)")
	flag.Parse()

	var db *MongoStore
	if *mongoURI != "" {
		var err error
		if db, err = OpenMongo(*mongoURI, *mongoDB); err != nil {
			log.Fatalf("MongoDB: %v", err)
		}
		log.Printf("storing data in MongoDB database %q", *mongoDB)
	} else {
		log.Printf("storing data in %s (set MONGODB_URI to use MongoDB)", *data)
	}
	store := NewStore(*data, db)
	relay := StartRelay(*relayPort)
	var pusher *Pusher
	if sa := os.Getenv("FIREBASE_SERVICE_ACCOUNT"); sa != "" {
		var err error
		if pusher, err = NewPusher(sa); err != nil {
			log.Printf("push notifications off: %v", err)
			pusher = nil
		} else {
			pusher.OnInvalid = store.DropPushToken
			log.Printf("push notifications on (Firebase project %s)", pusher.project)
		}
	} else {
		log.Printf("push notifications off (set FIREBASE_SERVICE_ACCOUNT)")
	}
	hub := NewHub(store, relay, pusher)

	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("ok")) })
	mux.HandleFunc("POST /api/register", func(w http.ResponseWriter, r *http.Request) {
		var in struct{ Username, DisplayName, Password string }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&in) != nil {
			jsonErr(w, 400, "bad request")
			return
		}
		in.Username = strings.TrimSpace(in.Username)
		in.DisplayName = strings.TrimSpace(in.DisplayName)
		if !usernameRe.MatchString(in.Username) {
			jsonErr(w, 400, "username: 3-24 letters, digits, _ or .")
			return
		}
		if len(in.Password) < 6 {
			jsonErr(w, 400, "password must be at least 6 characters")
			return
		}
		if in.DisplayName == "" {
			in.DisplayName = in.Username
		}
		u, tok, err := store.Register(in.Username, in.DisplayName, in.Password)
		if err != nil {
			jsonErr(w, 409, err.Error())
			return
		}
		writeJSON(w, map[string]any{"token": tok, "user": u.Public()})
	})
	mux.HandleFunc("POST /api/login", func(w http.ResponseWriter, r *http.Request) {
		var in struct{ Username, Password string }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&in) != nil {
			jsonErr(w, 400, "bad request")
			return
		}
		u, tok, err := store.Login(strings.TrimSpace(in.Username), in.Password)
		if err != nil {
			jsonErr(w, 401, err.Error())
			return
		}
		writeJSON(w, map[string]any{"token": tok, "user": u.Public()})
	})
	mux.HandleFunc("GET /api/users", func(w http.ResponseWriter, r *http.Request) {
		u := store.UserByToken(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "))
		if u == nil {
			jsonErr(w, 401, "unauthorized")
			return
		}
		writeJSON(w, map[string]any{"users": store.Search(r.URL.Query().Get("q"), u.ID)})
	})
	mux.HandleFunc("GET /ws", hub.ServeWS)
	mux.HandleFunc("GET /relay", relay.ServeWS)

	var fb *FirebaseVerifier
	if *fbProject != "" {
		fb = NewFirebaseVerifier(*fbProject)
		log.Printf("Firebase phone sign-in enabled for project %s", *fbProject)
	}
	var otp *DevOTP
	if *devOTP {
		otp = NewDevOTP()
		log.Printf("WARNING: dev OTP enabled, codes are printed here, do not use in production")
	}
	phoneSession := func(w http.ResponseWriter, phone string) {
		u, tok, isNew := store.PhoneLogin(phone)
		writeJSON(w, map[string]any{"token": tok, "user": u.Public(), "isNew": isNew})
	}
	mux.HandleFunc("GET /api/auth/config", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, map[string]any{"firebase": fb != nil, "devOtp": otp != nil, "email": true, "push": pusher != nil})
	})
	guard := newLoginGuard()
	mux.HandleFunc("POST /api/auth/email/register", func(w http.ResponseWriter, r *http.Request) {
		var in struct{ Email, Password string }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&in) != nil {
			jsonErr(w, 400, "bad request")
			return
		}
		email := normEmail(in.Email)
		if !emailRe.MatchString(email) || len(email) > 254 {
			jsonErr(w, 400, "enter a valid email address")
			return
		}
		if len(in.Password) < 8 || len(in.Password) > 128 {
			jsonErr(w, 400, "password must be 8-128 characters")
			return
		}
		u, tok, err := store.Register(email, "", in.Password)
		if err != nil {
			jsonErr(w, 409, "an account with this email already exists, sign in instead")
			return
		}
		writeJSON(w, map[string]any{"token": tok, "user": u.Public(), "isNew": true})
	})
	mux.HandleFunc("POST /api/auth/email/login", func(w http.ResponseWriter, r *http.Request) {
		var in struct{ Email, Password string }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&in) != nil {
			jsonErr(w, 400, "bad request")
			return
		}
		email := normEmail(in.Email)
		if guard.blocked(email) {
			jsonErr(w, 429, "too many wrong passwords, try again in 15 minutes")
			return
		}
		u, tok, err := store.Login(email, in.Password)
		if err != nil || !strings.Contains(u.Username, "@") {
			guard.fail(email)
			jsonErr(w, 401, "wrong email or password")
			return
		}
		guard.ok(email)
		writeJSON(w, map[string]any{"token": tok, "user": u.Public(), "isNew": u.DisplayName == ""})
	})
	mux.HandleFunc("POST /api/auth/firebase", func(w http.ResponseWriter, r *http.Request) {
		if fb == nil {
			jsonErr(w, 503, "phone sign-in with Firebase is not set up on this server")
			return
		}
		var in struct{ IDToken string }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&in) != nil {
			jsonErr(w, 400, "bad request")
			return
		}
		phone, err := fb.VerifyPhone(in.IDToken)
		if err != nil {
			jsonErr(w, 401, "phone verification failed: "+err.Error())
			return
		}
		phoneSession(w, phone)
	})
	mux.HandleFunc("POST /api/auth/otp/start", func(w http.ResponseWriter, r *http.Request) {
		var in struct{ Phone string }
		if otp == nil || json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&in) != nil {
			jsonErr(w, 404, "not available")
			return
		}
		if !phoneRe.MatchString(in.Phone) {
			jsonErr(w, 400, "enter a valid phone number")
			return
		}
		if err := otp.Start(in.Phone); err != nil {
			jsonErr(w, 429, err.Error())
			return
		}
		writeJSON(w, map[string]any{"ok": true})
	})
	mux.HandleFunc("POST /api/auth/otp/verify", func(w http.ResponseWriter, r *http.Request) {
		var in struct{ Phone, Code string }
		if otp == nil || json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&in) != nil {
			jsonErr(w, 404, "not available")
			return
		}
		if !otp.Verify(in.Phone, strings.TrimSpace(in.Code)) {
			jsonErr(w, 401, "wrong or expired code")
			return
		}
		phoneSession(w, in.Phone)
	})
	mux.HandleFunc("POST /api/profile", func(w http.ResponseWriter, r *http.Request) {
		u := store.UserByToken(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "))
		if u == nil {
			jsonErr(w, 401, "unauthorized")
			return
		}
		var in struct{ DisplayName string }
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&in) != nil {
			jsonErr(w, 400, "bad request")
			return
		}
		name := strings.TrimSpace(in.DisplayName)
		if name == "" || len([]rune(name)) > 40 {
			jsonErr(w, 400, "name must be 1-40 characters")
			return
		}
		writeJSON(w, map[string]any{"user": store.SetName(u.ID, name).Public()})
	})

	for _, a := range localIPs() {
		log.Printf("reachable at http://%s%s", a, *addr)
	}
	log.Fatal(http.ListenAndServe(*addr, mux))
}

func envOr(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(v)
}

func jsonErr(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(map[string]string{"error": msg})
}

func localIPs() []string {
	var out []string
	addrs, _ := net.InterfaceAddrs()
	for _, a := range addrs {
		if ip, ok := a.(*net.IPNet); ok && ip.IP.To4() != nil && !ip.IP.IsLoopback() {
			out = append(out, ip.IP.String())
		}
	}
	return out
}
