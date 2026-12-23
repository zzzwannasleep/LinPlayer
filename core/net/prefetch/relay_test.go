package prefetch

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"net/http/httptest"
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
