package localserve

import (
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"testing"
)

func TestLocalImgSecurityAndServing(t *testing.T) {
	root := t.TempDir()
	outside := t.TempDir()

	// Minimal valid PNG header
	pngBytes := []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 0}
	okImg := filepath.Join(root, "poster.png")
	if err := os.WriteFile(okImg, pngBytes, 0o600); err != nil {
		t.Fatal(err)
	}
	badExt := filepath.Join(root, "secret.txt")
	if err := os.WriteFile(badExt, []byte("secret"), 0o600); err != nil {
		t.Fatal(err)
	}
	outImg := filepath.Join(outside, "poster.png")
	if err := os.WriteFile(outImg, pngBytes, 0o600); err != nil {
		t.Fatal(err)
	}

	prev := LocalImageRoots
	LocalImageRoots = func() []string { return []string{root} }
	t.Cleanup(func() { LocalImageRoots = prev })

	srv, err := Start()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = srv.Close() })

	// 1. Valid request with query token succeeds
	resp, err := http.Get(srv.LocalImageURL(okImg))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 for valid local image, got %d", resp.StatusCode)
	}

	// 2. Missing token -> 401
	resp, err = http.Get(srv.BaseURL() + "/local-img?src=" + url.QueryEscape(okImg))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", resp.StatusCode)
	}

	// 3. Outside root -> 403
	resp, err = http.Get(srv.LocalImageURL(outImg))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for outside path, got %d", resp.StatusCode)
	}

	// 4. Non-image extension -> 403
	resp, err = http.Get(srv.LocalImageURL(badExt))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for non-image extension, got %d", resp.StatusCode)
	}
}
