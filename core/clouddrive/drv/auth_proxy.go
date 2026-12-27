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

// DefaultAuthProxyBase is the default OpenList authentication proxy site.
const DefaultAuthProxyBase = "https://api.oplist.org"

// AuthProxyToken is the token pair returned by an OpenList auth proxy.
type AuthProxyToken struct {
	AccessToken  string `json:"access_token"`
	RefreshToken string `json:"refresh_token"`
	TokenType    string `json:"token_type,omitempty"`
	ExpiresIn    int64  `json:"expires_in,omitempty"`
}

// AuthProxy wraps OpenList-compatible OAuth token refresh endpoints (api.oplist.org).
type AuthProxy struct {
	BaseURL string
}

// NewAuthProxy creates an AuthProxy client using baseURL (falling back to DefaultAuthProxyBase).
func NewAuthProxy(baseURL string) *AuthProxy {
	base := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if base == "" {
		base = DefaultAuthProxyBase
	}
	return &AuthProxy{BaseURL: base}
}

// RefreshToken refreshes a token via the OpenList auth proxy for the given provider kind.
// Supported kinds: "aliyun", "onedrive", "gdrive", "115", "baidu".
func (p *AuthProxy) RefreshToken(ctx context.Context, c *http.Client, kind, refreshToken string) (*AuthProxyToken, error) {
	if c == nil {
		c = httpx.Client()
	}
	refreshToken = strings.TrimSpace(refreshToken)
	if refreshToken == "" {
		return nil, source.Auth("missing refresh_token")
	}

	var endpoint string
	var body io.Reader
	var contentType string

	switch kind {
	case "aliyun":
		endpoint = p.BaseURL + "/alist/ali_open/token"
		payload, _ := json.Marshal(map[string]string{
			"grant_type":    "refresh_token",
			"refresh_token": refreshToken,
		})
		body = bytes.NewReader(payload)
		contentType = "application/json"
	case "onedrive":
		endpoint = p.BaseURL + "/alist/onedrive/token"
		form := url.Values{
			"grant_type":    {"refresh_token"},
			"refresh_token": {refreshToken},
		}
		body = strings.NewReader(form.Encode())
		contentType = "application/x-www-form-urlencoded"
	case "gdrive":
		endpoint = p.BaseURL + "/alist/google/token"
		form := url.Values{
			"grant_type":    {"refresh_token"},
			"refresh_token": {refreshToken},
		}
		body = strings.NewReader(form.Encode())
		contentType = "application/x-www-form-urlencoded"
	case "115":
		endpoint = p.BaseURL + "/alist/115/token"
		form := url.Values{
			"grant_type":    {"refresh_token"},
			"refresh_token": {refreshToken},
		}
		body = strings.NewReader(form.Encode())
		contentType = "application/x-www-form-urlencoded"
	case "baidu":
		endpoint = p.BaseURL + "/alist/baidu/token"
		form := url.Values{
			"grant_type":    {"refresh_token"},
			"refresh_token": {refreshToken},
		}
		body = strings.NewReader(form.Encode())
		contentType = "application/x-www-form-urlencoded"
	default:
		return nil, source.Msg("auth proxy does not support driver kind %q", kind)
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", contentType)
	req.Header.Set("Accept", "application/json")

	resp, err := c.Do(req)
	if err != nil {
		return nil, fmt.Errorf("auth proxy request failed: %w", err)
	}
	defer resp.Body.Close()

	raw, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusBadRequest {
		return nil, source.Auth("auth proxy rejected refresh_token (%d): %s", resp.StatusCode, truncate(string(raw), 200))
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, source.Msg("auth proxy error (%d): %s", resp.StatusCode, truncate(string(raw), 200))
	}

	var tok AuthProxyToken
	if err := json.Unmarshal(raw, &tok); err != nil {
		return nil, fmt.Errorf("auth proxy invalid JSON: %w", err)
	}
	if tok.AccessToken == "" {
		// Some proxy responses wrap error in JSON with 200 status.
		var errObj struct {
			Error            string `json:"error"`
			ErrorDescription string `json:"error_description"`
			Message          string `json:"message"`
		}
		_ = json.Unmarshal(raw, &errObj)
		msg := errObj.ErrorDescription
		if msg == "" {
			msg = errObj.Message
		}
		if msg == "" {
			msg = errObj.Error
		}
		if msg == "" {
			msg = "empty access_token from auth proxy"
		}
		return nil, source.Auth("%s", msg)
	}
	if tok.RefreshToken == "" {
		tok.RefreshToken = refreshToken
	}
	return &tok, nil
}

func truncate(s string, max int) string {
	s = strings.TrimSpace(s)
	if len(s) <= max {
		return s
	}
	return s[:max] + "..."
}
