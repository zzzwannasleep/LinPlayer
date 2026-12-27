package drv

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"

	"linplayer/core/httpx"
	"linplayer/core/source"
)

// ClientOrDefault returns c if non-nil, otherwise httpx.Client().
func ClientOrDefault(c *http.Client) *http.Client {
	if c != nil {
		return c
	}
	return httpx.Client()
}

// DoJSON sends a JSON HTTP request and returns the raw response bytes and status code.
func DoJSON(ctx context.Context, c *http.Client, method, endpoint string, payload any, headers map[string]string) ([]byte, int, http.Header, error) {
	c = ClientOrDefault(c)
	var body io.Reader
	if payload != nil {
		b, err := json.Marshal(payload)
		if err != nil {
			return nil, 0, nil, err
		}
		body = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, endpoint, body)
	if err != nil {
		return nil, 0, nil, err
	}
	if payload != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set("Accept", "application/json")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := c.Do(req)
	if err != nil {
		return nil, 0, nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	return raw, resp.StatusCode, resp.Header, err
}

// DoForm sends an application/x-www-form-urlencoded POST request.
func DoForm(ctx context.Context, c *http.Client, endpoint string, form url.Values, headers map[string]string) ([]byte, int, http.Header, error) {
	c = ClientOrDefault(c)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, 0, nil, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "application/json")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := c.Do(req)
	if err != nil {
		return nil, 0, nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	return raw, resp.StatusCode, resp.Header, err
}

// ExtraGet returns a trimmed value from s.Extra, or "".
func ExtraGet(s *source.Server, key string) string {
	if s == nil || s.Extra == nil {
		return ""
	}
	return strings.TrimSpace(s.Extra[key])
}

// JoinRelPath joins parent relative path and child name with '/'.
func JoinRelPath(parent, name string) string {
	p := strings.Trim(parent, "/")
	n := strings.Trim(name, "/")
	if p == "" {
		return n
	}
	if n == "" {
		return p
	}
	return p + "/" + n
}

// ExtractCookieKey extracts a named key from a raw Cookie header string.
func ExtractCookieKey(cookie, key string) string {
	for _, part := range strings.Split(cookie, ";") {
		part = strings.TrimSpace(part)
		k, v, ok := strings.Cut(part, "=")
		if ok && strings.EqualFold(strings.TrimSpace(k), key) {
			return strings.TrimSpace(v)
		}
	}
	return ""
}

// MergeSetCookies merges Set-Cookie response headers into a single Cookie header string.
func MergeSetCookies(existing string, setCookies []string) string {
	jar := map[string]string{}
	order := []string{}
	add := func(k, v string) {
		k = strings.TrimSpace(k)
		v = strings.TrimSpace(v)
		if k == "" {
			return
		}
		if _, exists := jar[k]; !exists {
			order = append(order, k)
		}
		jar[k] = v
	}
	for _, part := range strings.Split(existing, ";") {
		if k, v, ok := strings.Cut(strings.TrimSpace(part), "="); ok {
			add(k, v)
		}
	}
	for _, sc := range setCookies {
		first, _, _ := strings.Cut(sc, ";")
		if k, v, ok := strings.Cut(strings.TrimSpace(first), "="); ok {
			add(k, v)
		}
	}
	var parts []string
	for _, k := range order {
		parts = append(parts, fmt.Sprintf("%s=%s", k, jar[k]))
	}
	return strings.Join(parts, "; ")
}

// CheckStatus maps common HTTP status codes to structured errors and updates the rate limiter.
func CheckStatus(rl *RateLimiter, serverID string, status int, body []byte) error {
	if rl != nil && rl.RecordStatus(serverID, status) {
		return fmt.Errorf("%w: HTTP %d", ErrCircuitOpen, status)
	}
	if status == http.StatusTooManyRequests || status == http.StatusMethodNotAllowed {
		return fmt.Errorf("%w: HTTP %d", ErrRateLimited, status)
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return source.Auth("authentication failed (HTTP %d): %s", status, truncate(string(body), 160))
	}
	if status < 200 || status >= 300 {
		return source.Msg("upstream error (HTTP %d): %s", status, truncate(string(body), 160))
	}
	return nil
}
