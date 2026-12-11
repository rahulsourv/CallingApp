package main

import (
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func TestPusherSendsDataMessage(t *testing.T) {
	key, _ := rsa.GenerateKey(rand.Reader, 2048)
	der, _ := x509.MarshalPKCS8PrivateKey(key)
	pemKey := string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))

	got := make(chan map[string]any, 4)
	var invalid string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/token":
			b, _ := io.ReadAll(r.Body)
			v, _ := url.ParseQuery(string(b))
			if parts := strings.Split(v.Get("assertion"), "."); len(parts) != 3 {
				t.Errorf("assertion is not a JWT")
			}
			w.Write([]byte(`{"access_token":"at1","expires_in":3600}`))
		case r.URL.Path == "/v1/projects/proj/messages:send":
			if r.Header.Get("Authorization") != "Bearer at1" {
				t.Errorf("auth header %q", r.Header.Get("Authorization"))
			}
			var body map[string]any
			json.NewDecoder(r.Body).Decode(&body)
			msg := body["message"].(map[string]any)
			if msg["token"] == "dead" {
				w.WriteHeader(404)
				got <- nil
				return
			}
			got <- msg
		}
	}))
	defer srv.Close()

	sa, _ := json.Marshal(map[string]string{"project_id": "proj", "client_email": "x@proj.iam", "private_key": pemKey, "token_uri": srv.URL + "/token"})
	p, err := NewPusher(string(sa))
	if err != nil {
		t.Fatal(err)
	}
	p.fcmBase = srv.URL
	p.OnInvalid = func(tok string) { invalid = tok }
	p.Send([]string{"dev1", "dead"}, map[string]string{"t": "msg", "body": "hi"}, time.Minute)

	m := <-got
	if m["data"].(map[string]any)["body"] != "hi" || m["android"].(map[string]any)["priority"] != "HIGH" {
		t.Fatalf("message %v", m)
	}
	<-got
	time.Sleep(50 * time.Millisecond)
	if invalid != "dead" {
		t.Fatalf("invalid token not reported: %q", invalid)
	}
}
