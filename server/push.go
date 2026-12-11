package main

// Firebase Cloud Messaging (HTTP v1) with the standard library only: wakes a phone whose app is in the
// background or closed. Needs a Firebase service account (Firebase console > Project settings >
// Service accounts > Generate new private key) in FIREBASE_SERVICE_ACCOUNT (the JSON text).

import (
	"bytes"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

type Pusher struct {
	project  string
	email    string
	tokenURI string
	key      *rsa.PrivateKey
	fcmBase  string
	client   http.Client

	mu      sync.Mutex
	access  string
	expires time.Time

	// OnInvalid is told about device tokens FCM no longer accepts (app uninstalled, token rotated).
	OnInvalid func(token string)
}

func NewPusher(serviceAccountJSON string) (*Pusher, error) {
	var sa struct {
		ProjectID   string `json:"project_id"`
		ClientEmail string `json:"client_email"`
		PrivateKey  string `json:"private_key"`
		TokenURI    string `json:"token_uri"`
	}
	if err := json.Unmarshal([]byte(serviceAccountJSON), &sa); err != nil {
		return nil, fmt.Errorf("service account: %w", err)
	}
	if sa.ProjectID == "" || sa.ClientEmail == "" || sa.PrivateKey == "" {
		return nil, errors.New("service account: project_id, client_email and private_key are required")
	}
	if sa.TokenURI == "" {
		sa.TokenURI = "https://oauth2.googleapis.com/token"
	}
	blk, _ := pem.Decode([]byte(sa.PrivateKey))
	if blk == nil {
		return nil, errors.New("service account: bad private_key")
	}
	k, err := x509.ParsePKCS8PrivateKey(blk.Bytes)
	if err != nil {
		return nil, fmt.Errorf("service account key: %w", err)
	}
	rk, ok := k.(*rsa.PrivateKey)
	if !ok {
		return nil, errors.New("service account key is not RSA")
	}
	return &Pusher{project: sa.ProjectID, email: sa.ClientEmail, tokenURI: sa.TokenURI, key: rk,
		client: http.Client{Timeout: 10 * time.Second}, fcmBase: "https://fcm.googleapis.com"}, nil
}

// token returns a cached OAuth access token, minting a new one from a signed JWT when needed.
func (p *Pusher) token() (string, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.access != "" && time.Now().Before(p.expires) {
		return p.access, nil
	}
	enc := base64.RawURLEncoding
	now := time.Now().Unix()
	hdr := enc.EncodeToString([]byte(`{"alg":"RS256","typ":"JWT"}`))
	claims, _ := json.Marshal(map[string]any{
		"iss": p.email, "scope": "https://www.googleapis.com/auth/firebase.messaging",
		"aud": p.tokenURI, "iat": now, "exp": now + 3600,
	})
	unsigned := hdr + "." + enc.EncodeToString(claims)
	sum := sha256.Sum256([]byte(unsigned))
	sig, err := rsa.SignPKCS1v15(rand.Reader, p.key, crypto.SHA256, sum[:])
	if err != nil {
		return "", err
	}
	form := url.Values{"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"}, "assertion": {unsigned + "." + enc.EncodeToString(sig)}}
	res, err := p.client.PostForm(p.tokenURI, form)
	if err != nil {
		return "", err
	}
	defer res.Body.Close()
	var out struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int64  `json:"expires_in"`
	}
	if err := json.NewDecoder(res.Body).Decode(&out); err != nil || out.AccessToken == "" {
		return "", fmt.Errorf("oauth token: status %d", res.StatusCode)
	}
	p.access = out.AccessToken
	p.expires = time.Now().Add(time.Duration(out.ExpiresIn-120) * time.Second)
	return p.access, nil
}

// Send delivers a high-priority data message to each device token (in the background).
func (p *Pusher) Send(tokens []string, data map[string]string, ttl time.Duration) {
	if p == nil || len(tokens) == 0 {
		return
	}
	go func() {
		at, err := p.token()
		if err != nil {
			log.Printf("push: %v", err)
			return
		}
		for _, t := range tokens {
			body, _ := json.Marshal(map[string]any{"message": map[string]any{
				"token": t, "data": data,
				"android": map[string]any{"priority": "HIGH", "ttl": fmt.Sprintf("%ds", int(ttl.Seconds()))},
			}})
			req, _ := http.NewRequest("POST", p.fcmBase+"/v1/projects/"+p.project+"/messages:send", bytes.NewReader(body))
			req.Header.Set("Authorization", "Bearer "+at)
			req.Header.Set("Content-Type", "application/json")
			res, err := p.client.Do(req)
			if err != nil {
				log.Printf("push: %v", err)
				continue
			}
			msg, _ := io.ReadAll(io.LimitReader(res.Body, 2048))
			res.Body.Close()
			if res.StatusCode == 404 || (res.StatusCode == 400 && strings.Contains(string(msg), "registration token")) {
				if p.OnInvalid != nil {
					p.OnInvalid(t)
				}
			} else if res.StatusCode != 200 {
				log.Printf("push: status %d", res.StatusCode)
			}
		}
	}()
}
