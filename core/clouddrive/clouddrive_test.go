package clouddrive_test

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"image/png"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/bus"
	"linplayer/core/clouddrive"
	"linplayer/core/source"
)

func TestEncodeQRPNGBase64(t *testing.T) {
	urls := []string{
		"https://115.com/scan/dg-12345",
		"https://su.quark.cn/4_eMHBJ?token=abcdef1234567890&client_id=532&ssb=weblogin&uc_param_str=&uc_biz_str=S%3Acustom%7COPT%3ASAREA%400",
		"https://example.com/very-long-qr-url?" + string(bytes.Repeat([]byte("a=1&"), 60)),
	}
	for _, u := range urls {
		b64, err := clouddrive.EncodeQRPNGBase64(u, 4)
		if err != nil {
			t.Fatalf("EncodeQRPNGBase64(%q) error: %v", u, err)
		}
		raw, err := base64.StdEncoding.DecodeString(b64)
		if err != nil {
			t.Fatalf("invalid base64: %v", err)
		}
		img, err := png.Decode(bytes.NewReader(raw))
		if err != nil {
			t.Fatalf("invalid PNG: %v", err)
		}
		b := img.Bounds()
		if b.Dx() < 100 || b.Dx() != b.Dy() {
			t.Fatalf("unexpected QR dimensions: %dx%d", b.Dx(), b.Dy())
		}
	}
}

func TestSingleflightCredentialRotator(t *testing.T) {
	var persistCount atomic.Int32
	var lastSaved map[string]string
	var saveMu sync.Mutex

	cr := clouddrive.NewCredentialRotator(func(serverID string, updates map[string]string) error {
		persistCount.Add(1)
		saveMu.Lock()
		lastSaved = updates
		saveMu.Unlock()
		return nil
	})

	var upstreamCalls atomic.Int32
	var wg sync.WaitGroup
	const concurrency = 12
	results := make([]string, concurrency)

	for i := 0; i < concurrency; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			updates, err := cr.Refresh("aliyun://u1", func() (map[string]string, error) {
				upstreamCalls.Add(1)
				time.Sleep(40 * time.Millisecond)
				return map[string]string{
					"access_token":  "new-at-1",
					"refresh_token": "new-rt-1",
				}, nil
			})
			if err != nil {
				t.Errorf("Refresh error: %v", err)
				return
			}
			results[idx] = updates["refresh_token"]
		}(i)
	}
	wg.Wait()

	if got := upstreamCalls.Load(); got != 1 {
		t.Fatalf("expected singleflight refresh to call upstream once, got %d", got)
	}
	if got := persistCount.Load(); got != 1 {
		t.Fatalf("expected persist callback once, got %d", got)
	}
	for i, r := range results {
		if r != "new-rt-1" {
			t.Fatalf("goroutine %d got refresh_token=%q, want new-rt-1", i, r)
		}
	}
	saveMu.Lock()
	if lastSaved["access_token"] != "new-at-1" {
		t.Fatalf("unexpected persisted access_token: %v", lastSaved)
	}
	saveMu.Unlock()

	taken := cr.TakeRotatedCredentials("aliyun://u1")
	if taken["refresh_token"] != "new-rt-1" {
		t.Fatalf("TakeRotatedCredentials mismatch: %v", taken)
	}
	if again := cr.TakeRotatedCredentials("aliyun://u1"); again != nil {
		t.Fatalf("expected empty second TakeRotatedCredentials, got %v", again)
	}
}

func TestRateLimiterJitterAndCircuitBreaker(t *testing.T) {
	now := time.Date(2026, 12, 25, 10, 0, 0, 0, time.UTC)
	var mu sync.Mutex
	rl := clouddrive.NewRateLimiter(clouddrive.RateLimitConfig{
		MinDelay:         20 * time.Millisecond,
		MaxJitter:        10 * time.Millisecond,
		CircuitThreshold: 2,
		CircuitCooldown:  30 * time.Second,
	})
	rl.SetClock(func() time.Time {
		mu.Lock()
		defer mu.Unlock()
		return now
	})

	ctx := context.Background()
	if err := rl.Wait(ctx, "s1"); err != nil {
		t.Fatalf("first wait failed: %v", err)
	}
	// First 429 should not trip threshold=2 yet.
	if tripped := rl.RecordStatus("s1", http.StatusTooManyRequests); tripped {
		t.Fatalf("should not trip on first 429")
	}
	// Second 429 should trip circuit breaker.
	if tripped := rl.RecordStatus("s1", http.StatusTooManyRequests); !tripped {
		t.Fatalf("should trip on second 429")
	}
	if !rl.IsCircuitOpen("s1") {
		t.Fatalf("expected circuit open")
	}
	if err := rl.Wait(ctx, "s1"); !errors.Is(err, clouddrive.ErrCircuitOpen) {
		t.Fatalf("expected ErrCircuitOpen, got %v", err)
	}
	// Advance clock past cooldown.
	mu.Lock()
	now = now.Add(31 * time.Second)
	mu.Unlock()
	if rl.IsCircuitOpen("s1") {
		t.Fatalf("expected circuit closed after cooldown")
	}
	if err := rl.Wait(ctx, "s1"); err != nil {
		t.Fatalf("wait after cooldown failed: %v", err)
	}
}

func TestAuthProxyRefreshToken(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/alist/ali_open/token" {
			http.NotFound(w, r)
			return
		}
		var req map[string]string
		_ = json.NewDecoder(r.Body).Decode(&req)
		if req["refresh_token"] != "rt-old" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"access_token":  "at-new",
			"refresh_token": "rt-new",
			"expires_in":    7200,
		})
	}))
	defer srv.Close()

	proxy := clouddrive.NewAuthProxy(srv.URL)
	tok, err := proxy.RefreshToken(context.Background(), srv.Client(), "aliyun", "rt-old")
	if err != nil {
		t.Fatalf("RefreshToken error: %v", err)
	}
	if tok.AccessToken != "at-new" || tok.RefreshToken != "rt-new" {
		t.Fatalf("unexpected token: %+v", tok)
	}
}

type fakeQRDriver struct {
	step atomic.Int32
}

func (f *fakeQRDriver) Kind() string { return "fakeqr" }
func (f *fakeQRDriver) Meta() clouddrive.DriverMeta {
	return clouddrive.DriverMeta{Kind: "fakeqr", Name: "FakeQR", LoginModes: []string{clouddrive.LoginModeQR}}
}
func (f *fakeQRDriver) ProbeRoot(context.Context, *http.Client, *source.Server, string) error { return nil }
func (f *fakeQRDriver) ListDir(context.Context, *http.Client, *source.Server, string) ([]clouddrive.FileNode, error) {
	return nil, nil
}
func (f *fakeQRDriver) ResolvePlay(context.Context, *http.Client, *source.Server, clouddrive.FileNode, string) (*source.ResolvedPlay, error) {
	return nil, nil
}
func (f *fakeQRDriver) StartQR(context.Context, *http.Client, string) (*clouddrive.QRStartResult, error) {
	return &clouddrive.QRStartResult{
		QRURL:     "https://example.com/qr/123",
		ExpiresIn: 60,
		Tip:       "scan me",
		State:     map[string]string{"tok": "123"},
	}, nil
}
func (f *fakeQRDriver) PollQR(context.Context, *http.Client, map[string]string) (*clouddrive.QRPollResult, error) {
	n := f.step.Add(1)
	switch n {
	case 1:
		return &clouddrive.QRPollResult{Status: clouddrive.QRStatusWaiting}, nil
	case 2:
		return &clouddrive.QRPollResult{Status: clouddrive.QRStatusScanned}, nil
	default:
		return &clouddrive.QRPollResult{
			Status: clouddrive.QRStatusConfirmed,
			Login: &clouddrive.LoginResult{
				ServerID: "fakeqr://u1",
				Name:     "FakeQR User",
				UserName: "u1",
				Token:    "tok-1",
			},
		}, nil
	}
}

func TestQRSessionLifecycle(t *testing.T) {
	clouddrive.Register(&fakeQRDriver{})
	mgr := clouddrive.NewQRManager()
	defer mgr.Close()

	ctx := context.Background()
	startResp, err := mgr.Start(ctx, http.DefaultClient, "fakeqr", "")
	if err != nil {
		t.Fatalf("Start failed: %v", err)
	}
	if startResp.SessionID == "" || startResp.QRPNGBase64 == "" {
		t.Fatalf("missing session_id or qr_png_base64")
	}

	p1, _ := mgr.Poll(ctx, http.DefaultClient, startResp.SessionID)
	if p1.Status != clouddrive.QRStatusWaiting {
		t.Fatalf("step 1 want waiting, got %s", p1.Status)
	}
	p2, _ := mgr.Poll(ctx, http.DefaultClient, startResp.SessionID)
	if p2.Status != clouddrive.QRStatusScanned {
		t.Fatalf("step 2 want scanned, got %s", p2.Status)
	}
	p3, _ := mgr.Poll(ctx, http.DefaultClient, startResp.SessionID)
	if p3.Status != clouddrive.QRStatusConfirmed || p3.Account == nil || p3.Account.ServerID != "fakeqr://u1" {
		t.Fatalf("step 3 want confirmed with account, got %+v", p3)
	}
	// Session should be removed after confirmation.
	p4, _ := mgr.Poll(ctx, http.DefaultClient, startResp.SessionID)
	if p4.Status != clouddrive.QRStatusExpired {
		t.Fatalf("step 4 want expired after removal, got %s", p4.Status)
	}

	// Test cancel.
	s2, err := mgr.Start(ctx, http.DefaultClient, "fakeqr", "")
	if err != nil {
		t.Fatalf("Start 2 failed: %v", err)
	}
	mgr.Cancel(s2.SessionID)
	pc, _ := mgr.Poll(ctx, http.DefaultClient, s2.SessionID)
	if pc.Status != clouddrive.QRStatusExpired {
		t.Fatalf("want expired after cancel, got %s", pc.Status)
	}
}

func TestRegisterCommandsAndDrivers(t *testing.T) {
	clouddrive.RegisterCommands()

	wantKinds := []string{
		"openlist", "115", "quark", "uc", "aliyun", "baidu",
		"123pan", "cloud189", "cloud139", "thunder", "pikpak", "onedrive", "gdrive",
	}
	for _, k := range wantKinds {
		if _, ok := clouddrive.GetDriver(k); !ok {
			t.Errorf("driver %q not registered in clouddrive", k)
		}
		if _, ok := source.Get(source.Kind(k)); !ok {
			t.Errorf("driver %q not bridged to source.Register", k)
		}
	}

	out, err := bus.Invoke(context.Background(), "clouddrive.listDrivers", nil)
	if err != nil {
		t.Fatalf("clouddrive.listDrivers failed: %v", err)
	}
	m, ok := out.(map[string]any)
	if !ok {
		t.Fatalf("unexpected listDrivers result type: %T", out)
	}
	metas, ok := m["drivers"].([]clouddrive.DriverMeta)
	if !ok || len(metas) < len(wantKinds) {
		t.Fatalf("unexpected drivers count: %d", len(metas))
	}

	wantCmds := []string{
		"clouddrive.listDrivers", "clouddrive.startQR", "clouddrive.pollQR", "clouddrive.cancelQR",
		"clouddrive.loginPassword", "clouddrive.sendSMS", "clouddrive.loginSMS",
		"clouddrive.loginCookie", "clouddrive.loginToken", "clouddrive.listSpaces", "clouddrive.setSpace",
	}
	registered := map[string]bool{}
	for _, c := range bus.Commands() {
		registered[c] = true
	}
	for _, cmd := range wantCmds {
		if !registered[cmd] {
			t.Errorf("Bus command %q not registered", cmd)
		}
	}
}
