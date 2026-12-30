package subtitles

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"

	"linplayer/core/httpx"
)

func (s *Service) registerChallenge(pc pendingChallenge, ch SubtitleChallenge) SubtitleChallenge {
	id := s.nextID("ch")
	pc.ID = id
	pc.CreatedAt = time.Now()
	ch.ChallengeID = id
	s.mu.Lock()
	s.challenges[id] = pc
	s.mu.Unlock()
	return ch
}

func (s *Service) markVerified(source, mirror string) {
	s.mu.Lock()
	s.verifyStates[source] = verifyRecord{
		State:      VerifyStateVerified,
		VerifiedAt: time.Now().Unix(),
		Mirror:     mirror,
	}
	if mirror != "" {
		s.cookieOrigins[mirror] = true
	}
	s.mu.Unlock()
}

func (s *Service) markExpired(source string) {
	s.mu.Lock()
	rec := s.verifyStates[source]
	if rec.State == VerifyStateVerified {
		rec.State = VerifyStateExpired
		s.verifyStates[source] = rec
	}
	s.mu.Unlock()
}

func (s *Service) clearCookiesForMirror(mirror string) {
	u, err := url.Parse(mirror)
	if err != nil {
		return
	}
	existing := s.jar.Cookies(u)
	if len(existing) == 0 {
		return
	}
	expired := make([]*http.Cookie, 0, len(existing))
	for _, c := range existing {
		expired = append(expired, &http.Cookie{
			Name:    c.Name,
			Value:   "",
			Path:    "/",
			MaxAge:  -1,
			Expires: time.Unix(1, 0),
		})
	}
	s.jar.SetCookies(u, expired)
}

func (s *Service) loadCookies() {
	b, err := os.ReadFile(s.cookiesFilePath())
	if err != nil || len(b) == 0 {
		return
	}
	var st persistedState
	if err := json.Unmarshal(b, &st); err != nil {
		return
	}
	now := time.Now()
	s.mu.Lock()
	defer s.mu.Unlock()
	for k, v := range st.VerifyStates {
		s.verifyStates[k] = v
	}
	byOrigin := make(map[string][]*http.Cookie)
	for _, pc := range st.Cookies {
		if pc.Origin == "" || pc.Name == "" {
			continue
		}
		if pc.Expires > 0 && time.Unix(pc.Expires, 0).Before(now) {
			continue
		}
		c := &http.Cookie{
			Name:   pc.Name,
			Value:  pc.Value,
			Path:   pc.Path,
			Domain: pc.Domain,
			Secure: pc.Secure,
		}
		if pc.Expires > 0 {
			c.Expires = time.Unix(pc.Expires, 0)
		}
		byOrigin[pc.Origin] = append(byOrigin[pc.Origin], c)
		s.cookieOrigins[pc.Origin] = true
	}
	for origin, list := range byOrigin {
		if u, err := url.Parse(origin); err == nil {
			s.jar.SetCookies(u, list)
		}
	}
}

func (s *Service) saveCookies() error {
	s.mu.RLock()
	origins := make([]string, 0, len(s.cookieOrigins)+len(defaultSubHDMirrors)+len(defaultZimukuMirrors))
	seen := make(map[string]bool)
	addOrigin := func(o string) {
		o = strings.TrimRight(strings.TrimSpace(o), "/")
		if o != "" && !seen[o] {
			seen[o] = true
			origins = append(origins, o)
		}
	}
	for o := range s.cookieOrigins {
		addOrigin(o)
	}
	addOrigin(s.activeSubHDMirror)
	addOrigin(s.activeZimukuMirror)
	for _, m := range defaultSubHDMirrors {
		addOrigin(m)
	}
	for _, m := range defaultZimukuMirrors {
		addOrigin(m)
	}
	for _, m := range s.subHDMirrorsOverride {
		addOrigin(m)
	}
	for _, m := range s.zimukuMirrorsOverride {
		addOrigin(m)
	}
	vsCopy := make(map[string]verifyRecord, len(s.verifyStates))
	for k, v := range s.verifyStates {
		vsCopy[k] = v
	}
	s.mu.RUnlock()

	var cookies []persistedCookie
	for _, origin := range origins {
		u, err := url.Parse(origin)
		if err != nil {
			continue
		}
		for _, c := range s.jar.Cookies(u) {
			if c.Name == "" || c.Value == "" {
				continue
			}
			pc := persistedCookie{
				Origin: origin,
				Name:   c.Name,
				Value:  c.Value,
				Path:   c.Path,
				Domain: c.Domain,
				Secure: c.Secure,
			}
			if !c.Expires.IsZero() {
				pc.Expires = c.Expires.Unix()
			}
			cookies = append(cookies, pc)
		}
	}

	if err := os.MkdirAll(s.rootDir(), 0o755); err != nil {
		return err
	}
	payload, err := json.MarshalIndent(persistedState{
		Cookies:      cookies,
		VerifyStates: vsCopy,
	}, "", "  ")
	if err != nil {
		return err
	}
	tmp := s.cookiesFilePath() + ".tmp"
	if err := os.WriteFile(tmp, payload, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, s.cookiesFilePath())
}

// SourceStatuses 返回全部 6 个字幕源的当前配置与验证状态。
func (s *Service) SourceStatuses(cfg Config) []SourceStatus {
	out := make([]SourceStatus, 0, 6)
	for _, id := range []string{SourceXunlei, SourceAssrt, SourceOpenSubtitles, SourceShooter, SourceSubHD, SourceZimuku} {
		out = append(out, s.sourceStatus(id, cfg))
	}
	return out
}

func (s *Service) sourceStatus(id string, cfg Config) SourceStatus {
	enabled := false
	for _, e := range cfg.EnabledSources {
		if e == id {
			enabled = true
			break
		}
	}
	s.mu.RLock()
	vr := s.verifyStates[id]
	activeSubHD := s.activeSubHDMirror
	activeZimuku := s.activeZimukuMirror
	s.mu.RUnlock()

	st := SourceStatus{
		Source:      id,
		Enabled:     enabled,
		VerifyState: VerifyStateNone,
		Configured:  true,
	}
	switch id {
	case SourceXunlei:
		st.Name = "迅雷字幕库"
	case SourceAssrt:
		st.Name = "伪射手 (Assrt)"
		if cfg.AssrtToken == "" {
			st.Message = "当前使用公开演示 Token，建议配置个人 Token 避免限流"
		}
	case SourceOpenSubtitles:
		st.Name = "OpenSubtitles"
		st.Configured = strings.TrimSpace(cfg.OpenSubtitlesAPIKey) != ""
		if !st.Configured {
			st.Message = "需配置免费 Api-Key 后使用"
		}
	case SourceShooter:
		st.Name = "射手网 (本地哈希)"
		st.Message = "仅本地视频文件自动可用"
	case SourceSubHD:
		st.Name = "SubHD"
		st.RequiresVerify = true
		st.ActiveMirror = activeSubHD
		if vr.State != "" {
			st.VerifyState = vr.State
			st.VerifiedAt = vr.VerifiedAt
		} else {
			st.VerifyState = VerifyStateUnverified
		}
	case SourceZimuku:
		st.Name = "字幕库 (Zimuku)"
		st.RequiresVerify = true
		st.ActiveMirror = activeZimuku
		if vr.State != "" {
			st.VerifyState = vr.State
			st.VerifiedAt = vr.VerifiedAt
		} else {
			st.VerifyState = VerifyStateUnverified
		}
	}
	return st
}

func countFiles(dir string) int {
	n := 0
	_ = filepath.Walk(dir, func(_ string, info os.FileInfo, err error) error {
		if err == nil && !info.IsDir() {
			n++
		}
		return nil
	})
	return n
}

func (s *Service) httpGetBytes(ctx context.Context, cli *http.Client, rawURL string, hdr http.Header, maxBytes int64) ([]byte, int, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
	if err != nil {
		return nil, 0, err
	}
	if req.Header.Get("User-Agent") == "" {
		req.Header.Set("User-Agent", httpx.APIUA())
	}
	for k, vs := range hdr {
		req.Header[k] = append([]string(nil), vs...)
	}
	resp, err := cli.Do(req)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(io.LimitReader(resp.Body, maxBytes+1))
	if err != nil {
		return nil, resp.StatusCode, err
	}
	if int64(len(b)) > maxBytes {
		return nil, resp.StatusCode, errors.New("响应体积超过上限")
	}
	return b, resp.StatusCode, nil
}

func (s *Service) httpPostBytes(ctx context.Context, cli *http.Client, rawURL string, body io.Reader, hdr http.Header, maxBytes int64) ([]byte, int, http.Header, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, rawURL, body)
	if err != nil {
		return nil, 0, nil, err
	}
	if req.Header.Get("User-Agent") == "" {
		req.Header.Set("User-Agent", httpx.APIUA())
	}
	for k, vs := range hdr {
		req.Header[k] = append([]string(nil), vs...)
	}
	resp, err := cli.Do(req)
	if err != nil {
		return nil, 0, nil, err
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(io.LimitReader(resp.Body, maxBytes+1))
	if err != nil {
		return nil, resp.StatusCode, resp.Header, err
	}
	if int64(len(b)) > maxBytes {
		return nil, resp.StatusCode, resp.Header, errors.New("响应体积超过上限")
	}
	return b, resp.StatusCode, resp.Header, nil
}
