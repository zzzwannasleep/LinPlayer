package emby

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestLogin_PostRedirectPreservesBodyAndUpdatesServer(t *testing.T) {
	for _, code := range []int{http.StatusMovedPermanently, http.StatusFound, http.StatusTemporaryRedirect, http.StatusPermanentRedirect} {
		var sawMethod, sawAuth, sawCT string
		var sawUser, sawPw string
		up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch r.URL.Path {
			case "/Users/AuthenticateByName":
				w.Header().Set("Location", "/emby/Users/AuthenticateByName")
				w.WriteHeader(code)
			case "/emby/Users/AuthenticateByName":
				sawMethod = r.Method
				sawAuth = r.Header.Get("X-Emby-Authorization")
				sawCT = r.Header.Get("Content-Type")
				var body struct{ Username, Pw string }
				_ = json.NewDecoder(r.Body).Decode(&body)
				sawUser, sawPw = body.Username, body.Pw
				_, _ = w.Write([]byte(`{"AccessToken":"tok-redir","User":{"Id":"u1","Name":"alice"}}`))
			default:
				w.WriteHeader(http.StatusNotFound)
			}
		}))
		defer up.Close()

		c := NewClient("test")
		s, lr, err := c.Login(context.Background(), up.URL, "alice", "secret", "dev-1")
		if err != nil {
			t.Fatalf("code %d login failed: %v", code, err)
		}
		if sawMethod != http.MethodPost {
			t.Fatalf("code %d: redirect downgraded method to %s", code, sawMethod)
		}
		if sawUser != "alice" || sawPw != "secret" {
			t.Fatalf("code %d: redirect lost body got %q/%q", code, sawUser, sawPw)
		}
		if sawAuth == "" || sawCT != "application/json" {
			t.Fatalf("code %d: redirect lost headers auth=%q ct=%q", code, sawAuth, sawCT)
		}
		wantServer := up.URL + "/emby"
		if s.Server != wantServer || lr.Server != wantServer {
			t.Fatalf("code %d: expected updated server %q, got s=%q lr=%q", code, wantServer, s.Server, lr.Server)
		}
	}
}

func TestLogin_RejectsCrossHostRedirect(t *testing.T) {
	evil := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Error("credentials must not be POSTed to third-party host")
		w.WriteHeader(http.StatusOK)
	}))
	defer evil.Close()

	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Location", evil.URL+"/Users/AuthenticateByName")
		w.WriteHeader(http.StatusFound)
	}))
	defer up.Close()

	c := NewClient("test")
	if _, _, err := c.Login(context.Background(), up.URL, "alice", "secret", "dev-1"); err == nil {
		t.Fatal("cross-host redirect should be rejected")
	}
}

func TestLogin_AllowsHTTPSCrossHostProxyRedirect(t *testing.T) {
	edge := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/LM-NODE/https://origin.example/Users/AuthenticateByName" {
			t.Errorf("unexpected edge path: %s", r.URL.Path)
			w.WriteHeader(http.StatusNotFound)
			return
		}
		if r.Method != http.MethodPost {
			t.Errorf("expected POST, got %s", r.Method)
		}
		var body struct{ Username, Pw string }
		_ = json.NewDecoder(r.Body).Decode(&body)
		if body.Username != "alice" || body.Pw != "secret" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		_, _ = w.Write([]byte(`{"AccessToken":"tok-edge","User":{"Id":"u1","Name":"alice"}}`))
	}))
	defer edge.Close()

	entry := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Location", edge.URL+"/LM-NODE"+r.URL.Path)
		w.WriteHeader(http.StatusPermanentRedirect)
	}))
	defer entry.Close()

	c := NewClient("test")
	c.HTTP = entry.Client()
	// 让测试 TLS 客户端同时信任 edge 的自签名证书
	c.HTTP.Transport = edge.Client().Transport
	if tr, ok := c.HTTP.Transport.(*http.Transport); ok {
		tr2 := tr.Clone()
		tr2.TLSClientConfig.InsecureSkipVerify = true
		c.HTTP.Transport = tr2
	}

	s, lr, err := c.Login(context.Background(), entry.URL+"/https://origin.example", "alice", "secret", "dev-1")
	if err != nil {
		t.Fatalf("HTTPS cross-host proxy redirect should succeed, got: %v", err)
	}
	wantServer := edge.URL + "/LM-NODE/https://origin.example"
	if s.Server != wantServer || lr.Server != wantServer {
		t.Fatalf("expected updated server %q, got s=%q lr=%q", wantServer, s.Server, lr.Server)
	}
}

func TestLogin_GenericProxy404FallbacksToEmby(t *testing.T) {
	var hits []string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits = append(hits, r.URL.Path)
		if r.URL.Path == "/https://origin.example/emby/Users/AuthenticateByName" {
			_, _ = w.Write([]byte(`{"AccessToken":"tok-proxy-emby","User":{"Id":"u3","Name":"alice"}}`))
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer up.Close()

	c := NewClient("test")
	s, lr, err := c.Login(context.Background(), up.URL+"/https://origin.example", "alice", "pw", "dev-1")
	if err != nil {
		t.Fatalf("expected generic proxy /emby fallback to succeed, got %v", err)
	}
	want := up.URL + "/https://origin.example/emby"
	if s.Server != want || lr.Server != want {
		t.Fatalf("expected %q, got s=%q lr=%q", want, s.Server, lr.Server)
	}
	if len(hits) != 2 {
		t.Fatalf("expected 2 hits, got %v", hits)
	}
}

func TestLogin_Root404FallbacksToEmby(t *testing.T) {
	var hits []string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits = append(hits, r.URL.Path)
		if r.URL.Path == "/emby/Users/AuthenticateByName" {
			var body struct{ Username, Pw string }
			_ = json.NewDecoder(r.Body).Decode(&body)
			if body.Username == "alice" && body.Pw == "pw" {
				_, _ = w.Write([]byte(`{"AccessToken":"tok-emby","User":{"Id":"u2","Name":"alice"}}`))
				return
			}
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer up.Close()

	c := NewClient("test")
	s, lr, err := c.Login(context.Background(), up.URL, "alice", "pw", "dev-1")
	if err != nil {
		t.Fatalf("expected /emby fallback to succeed, got %v", err)
	}
	want := up.URL + "/emby"
	if s.Server != want || lr.Server != want {
		t.Fatalf("expected %q, got s=%q lr=%q", want, s.Server, lr.Server)
	}
	if len(hits) != 2 || hits[0] != "/Users/AuthenticateByName" || hits[1] != "/emby/Users/AuthenticateByName" {
		t.Fatalf("unexpected hit sequence: %v", hits)
	}
}

func TestLogin_Subpath404DoesNotRetryEmby(t *testing.T) {
	var hits []string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits = append(hits, r.URL.Path)
		w.WriteHeader(http.StatusNotFound)
	}))
	defer up.Close()

	c := NewClient("test")
	_, _, err := c.Login(context.Background(), up.URL+"/media", "alice", "pw", "dev-1")
	if StatusOf(err) != http.StatusNotFound {
		t.Fatalf("expected 404, got %v", err)
	}
	if len(hits) != 1 {
		t.Fatalf("subpath 404 must not retry /emby, hits=%v", hits)
	}
}

func TestExtDomains_CaseInsensitiveAndCustomSubpath(t *testing.T) {
	for _, tc := range []struct {
		serverPath string
		wantReq    string
	}{
		{"/EMBY", "/emby/System/Ext/ServerDomains"},
		{"/xxx/emby", "/xxx/emby/System/Ext/ServerDomains"},
		{"/xxx/Emby", "/xxx/emby/System/Ext/ServerDomains"},
	} {
		var gotPath string
		up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			gotPath = r.URL.Path
			_, _ = w.Write([]byte(`{"ok":true,"data":[{"name":"备线","url":"https://alt.example.com"}]}`))
		}))
		defer up.Close()

		c := NewClient("test")
		s := &Session{Server: up.URL + tc.serverPath, Token: "t", UserID: "u", DeviceID: "d"}
		ds, err := c.ExtDomains(context.Background(), s)
		if err != nil {
			t.Fatalf("%s: %v", tc.serverPath, err)
		}
		if gotPath != tc.wantReq {
			t.Errorf("%s: got path %q, want %q", tc.serverPath, gotPath, tc.wantReq)
		}
		if len(ds) != 1 || !strings.HasPrefix(ds[0].URL, "https://alt.example.com") {
			t.Errorf("%s: unexpected domains %+v", tc.serverPath, ds)
		}
	}
}
