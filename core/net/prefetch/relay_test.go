package prefetch

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestStartStreamRelay(t *testing.T) {
	payload := bytes.Repeat([]byte("0123456789abcdef"), 4096) // 64KB
	var gotUA string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotUA = r.Header.Get("User-Agent")
		w.Header().Set("Content-Type", "video/mp4")
		http.ServeContent(w, r, "test.mp4", time.Time{}, bytes.NewReader(payload))
	}))
	defer up.Close()

	h, err := StartStreamRelay(context.Background(), up.URL)
	if err != nil {
		t.Fatalf("StartStreamRelay failed: %v", err)
	}
	defer h.Close()

	if h.Upstream() != up.URL {
		t.Fatalf("Upstream() = %q, want %q", h.Upstream(), up.URL)
	}
	if spans := h.CachedSpans(); spans != nil {
		t.Fatalf("CachedSpans() = %v, want nil", spans)
	}

	// Range 206 请求
	req, _ := http.NewRequest(http.MethodGet, h.URL, nil)
	req.Header.Set("Range", "bytes=100-199")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("range request failed: %v", err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusPartialContent {
		t.Fatalf("status = %d, want 206", resp.StatusCode)
	}
	if !bytes.Equal(body, payload[100:200]) {
		t.Fatalf("range body mismatch: len=%d", len(body))
	}
	if gotUA == "" {
		t.Fatalf("expected non-empty User-Agent forwarded to upstream")
	}

	// HEAD 请求
	hresp, err := http.Head(h.URL)
	if err != nil {
		t.Fatalf("HEAD failed: %v", err)
	}
	hresp.Body.Close()
	if hresp.StatusCode != http.StatusOK || hresp.ContentLength != int64(len(payload)) {
		t.Fatalf("HEAD status=%d cl=%d", hresp.StatusCode, hresp.ContentLength)
	}
}

func TestRedactRelayURL(t *testing.T) {
	got := redactRelayURL("https://secret.example.com/1111/emby/videos/640681/original.mkv?Static=true&MediaSourceId=ms1&api_key=SECRET_KEY&sign=SIG123")
	if strings.Contains(got, "secret.example.com") || strings.Contains(got, "SECRET_KEY") || strings.Contains(got, "SIG123") {
		t.Fatalf("redactRelayURL leaked sensitive info: %q", got)
	}
	want := "/1111/emby/videos/640681/original.mkv?MediaSourceId=ms1&Static=true&api_key=***&sign=***"
	if got != want {
		t.Fatalf("redactRelayURL = %q, want %q", got, want)
	}

	proxyGot := redactRelayURL("https://edge.example.com/https://origin.secret.net/emby/videos/1/stream.mkv?token=TOK")
	if strings.Contains(proxyGot, "edge.example.com") || strings.Contains(proxyGot, "origin.secret.net") || strings.Contains(proxyGot, "TOK") {
		t.Fatalf("redactRelayURL leaked embedded proxy host/token: %q", proxyGot)
	}
	wantProxy := "/https://<host>/emby/videos/1/stream.mkv?token=***"
	if proxyGot != wantProxy {
		t.Fatalf("redactRelayURL proxy = %q, want %q", proxyGot, wantProxy)
	}
}

func TestStartStreamRelay_LogsSanitized404AndDedup(t *testing.T) {
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNotFound)
	}))
	defer up.Close()

	var mu sync.Mutex
	var logs []string
	origLogf := relayLogf
	relayLogf = func(level, format string, a ...any) {
		mu.Lock()
		logs = append(logs, level+":"+fmt.Sprintf(format, a...))
		mu.Unlock()
	}
	defer func() { relayLogf = origLogf }()

	upstream := up.URL + "/1111/emby/videos/640681/original.mkv?Static=true&api_key=SUPER_SECRET_TOKEN"
	h, err := StartStreamRelay(context.Background(), upstream)
	if err != nil {
		t.Fatalf("StartStreamRelay failed: %v", err)
	}
	defer h.Close()

	// 连续请求两次，验证 404 透传 + 脱敏日志 + 限频去重
	for i := 0; i < 2; i++ {
		resp, err := http.Get(h.URL)
		if err != nil {
			t.Fatalf("request %d failed: %v", i, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusNotFound {
			t.Fatalf("request %d status = %d, want 404", i, resp.StatusCode)
		}
	}

	mu.Lock()
	defer mu.Unlock()
	if len(logs) != 1 {
		t.Fatalf("expected 1 deduped log, got %d: %v", len(logs), logs)
	}
	line := logs[0]
	if !strings.Contains(line, "HTTP 404") || !strings.Contains(line, "/1111/emby/videos/640681/original.mkv") || !strings.Contains(line, "api_key=***") {
		t.Fatalf("log missing expected diagnostics: %q", line)
	}
	if strings.Contains(line, "SUPER_SECRET_TOKEN") || strings.Contains(line, "127.0.0.1") {
		t.Fatalf("log leaked secret token or host: %q", line)
	}
}

func TestStartStreamRelay_LogsRedirected404(t *testing.T) {
	cdn := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNotFound)
	}))
	defer cdn.Close()

	embySrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, cdn.URL+"/cdn/file.mkv?sign=SECRET_CDN_SIGN", http.StatusFound)
	}))
	defer embySrv.Close()

	var mu sync.Mutex
	var logs []string
	origLogf := relayLogf
	relayLogf = func(level, format string, a ...any) {
		mu.Lock()
		logs = append(logs, level+":"+fmt.Sprintf(format, a...))
		mu.Unlock()
	}
	defer func() { relayLogf = origLogf }()

	h, err := StartStreamRelay(context.Background(), embySrv.URL+"/1111/videos/640681/original.mkv?api_key=EMBY_SECRET")
	if err != nil {
		t.Fatalf("StartStreamRelay failed: %v", err)
	}
	defer h.Close()

	resp, err := http.Get(h.URL)
	if err != nil {
		t.Fatalf("request failed: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("status = %d, want 404", resp.StatusCode)
	}

	mu.Lock()
	defer mu.Unlock()
	if len(logs) != 1 {
		t.Fatalf("expected 1 log, got %d: %v", len(logs), logs)
	}
	line := logs[0]
	if !strings.Contains(line, "HTTP 404") || !strings.Contains(line, "redirected=true") || !strings.Contains(line, "final=/cdn/file.mkv?sign=***") {
		t.Fatalf("redirect log missing expected fields: %q", line)
	}
	if strings.Contains(line, "SECRET_CDN_SIGN") || strings.Contains(line, "EMBY_SECRET") {
		t.Fatalf("redirect log leaked secret: %q", line)
	}
}

func TestStartStreamRelay_LogsUpstreamErrorSanitized(t *testing.T) {
	// 启动后立刻关闭以触发连接拒绝错误
	dead := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	deadURL := dead.URL
	dead.Close()

	var mu sync.Mutex
	var logs []string
	origLogf := relayLogf
	relayLogf = func(level, format string, a ...any) {
		mu.Lock()
		logs = append(logs, level+":"+fmt.Sprintf(format, a...))
		mu.Unlock()
	}
	defer func() { relayLogf = origLogf }()

	h, err := StartStreamRelay(context.Background(), deadURL+"/1111/videos/1/original.mkv?api_key=TOP_SECRET")
	if err != nil {
		t.Fatalf("StartStreamRelay failed: %v", err)
	}
	defer h.Close()

	resp, err := http.Get(h.URL)
	if err != nil {
		t.Fatalf("request failed: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadGateway {
		t.Fatalf("status = %d, want 502", resp.StatusCode)
	}

	mu.Lock()
	defer mu.Unlock()
	if len(logs) != 1 {
		t.Fatalf("expected 1 error log, got %d: %v", len(logs), logs)
	}
	line := logs[0]
	if !strings.Contains(line, "流式透传上游请求失败") || !strings.Contains(line, "/1111/videos/1/original.mkv?api_key=***") {
		t.Fatalf("error log missing expected fields: %q", line)
	}
	if strings.Contains(line, "TOP_SECRET") {
		t.Fatalf("error log leaked api_key: %q", line)
	}
}
