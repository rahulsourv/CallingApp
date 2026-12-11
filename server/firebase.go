package main

// Verifies Firebase Authentication ID tokens (RS256 JWTs signed by Google) with the standard
// library only: fetch Google's signing certificates, check signature, audience, issuer and expiry.

import (
	"crypto"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

const firebaseCertsURL = "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com"

type FirebaseVerifier struct {
	project string
	mu      sync.Mutex
	keys    map[string]*rsa.PublicKey
	expires time.Time
}

func NewFirebaseVerifier(project string) *FirebaseVerifier {
	return &FirebaseVerifier{project: project}
}

func (f *FirebaseVerifier) key(kid string) (*rsa.PublicKey, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.keys == nil || time.Now().After(f.expires) || f.keys[kid] == nil {
		if err := f.refresh(); err != nil {
			return nil, err
		}
	}
	if k := f.keys[kid]; k != nil {
		return k, nil
	}
	return nil, errors.New("unknown signing key")
}

func (f *FirebaseVerifier) refresh() error {
	c := http.Client{Timeout: 10 * time.Second}
	res, err := c.Get(firebaseCertsURL)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	var certs map[string]string
	if err := json.NewDecoder(res.Body).Decode(&certs); err != nil {
		return err
	}
	keys := map[string]*rsa.PublicKey{}
	for kid, p := range certs {
		blk, _ := pem.Decode([]byte(p))
		if blk == nil {
			continue
		}
		cert, err := x509.ParseCertificate(blk.Bytes)
		if err != nil {
			continue
		}
		if k, ok := cert.PublicKey.(*rsa.PublicKey); ok {
			keys[kid] = k
		}
	}
	maxAge := time.Hour
	for _, part := range strings.Split(res.Header.Get("Cache-Control"), ",") {
		if v, ok := strings.CutPrefix(strings.TrimSpace(part), "max-age="); ok {
			if n, err := strconv.Atoi(v); err == nil {
				maxAge = time.Duration(n) * time.Second
			}
		}
	}
	f.keys, f.expires = keys, time.Now().Add(maxAge)
	return nil
}

// VerifyPhone returns the verified phone number (E.164) inside a Firebase ID token.
func (f *FirebaseVerifier) VerifyPhone(token string) (string, error) {
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return "", errors.New("malformed token")
	}
	var hdr struct{ Alg, Kid string }
	if err := decodeSeg(parts[0], &hdr); err != nil || hdr.Alg != "RS256" {
		return "", errors.New("bad token header")
	}
	key, err := f.key(hdr.Kid)
	if err != nil {
		return "", err
	}
	sig, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return "", errors.New("bad signature encoding")
	}
	sum := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if rsa.VerifyPKCS1v15(key, crypto.SHA256, sum[:], sig) != nil {
		return "", errors.New("bad signature")
	}
	var cl struct {
		Aud      string `json:"aud"`
		Iss      string `json:"iss"`
		Sub      string `json:"sub"`
		Exp      int64  `json:"exp"`
		Iat      int64  `json:"iat"`
		AuthTime int64  `json:"auth_time"`
		Phone    string `json:"phone_number"`
	}
	if err := decodeSeg(parts[1], &cl); err != nil {
		return "", errors.New("bad claims")
	}
	now := time.Now().Unix()
	const skew = 300
	switch {
	case cl.Aud != f.project:
		return "", errors.New("token is for another Firebase project")
	case cl.Iss != "https://securetoken.google.com/"+f.project:
		return "", errors.New("bad issuer")
	case cl.Sub == "":
		return "", errors.New("no subject")
	case cl.Exp < now-skew, cl.Iat > now+skew, cl.AuthTime > now+skew:
		return "", errors.New("token expired or not yet valid")
	case !phoneRe.MatchString(cl.Phone):
		return "", errors.New("token has no phone number")
	}
	return cl.Phone, nil
}

func decodeSeg(seg string, v any) error {
	b, err := base64.RawURLEncoding.DecodeString(seg)
	if err != nil {
		return err
	}
	return json.Unmarshal(b, v)
}
