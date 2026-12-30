package subtitles

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
)

var defaultSubHDMirrors = []string{
	"https://subhd.me",
	"https://subhdtw.com",
	"https://subhd.one",
	"https://subhd.top",
	"https://subhd.cc",
}

var (
	reSubHDMovieLink = regexp.MustCompile(`(?is)<a[^>]+href=["'](/d/([a-zA-Z0-9_-]+))["'][^>]*>(.*?)</a>`)
	reSubHDSubLink   = regexp.MustCompile(`(?is)<a[^>]+href=["'](/a/([a-zA-Z0-9_-]+))["'][^>]*>(.*?)</a>`)
	reSubHDHTMLTags  = regexp.MustCompile(`<[^>]+>`)
)

func (s *Service) subHDMirrors(cfg Config) []string {
	if len(s.subHDMirrorsOverride) > 0 {
		return s.subHDMirrorsOverride
	}
	var list []string
	add := func(m string) {
		m = strings.TrimRight(strings.TrimSpace(m), "/")
		if m == "" {
			return
		}
		for _, exist := range list {
			if strings.EqualFold(exist, m) {
				return
			}
		}
		list = append(list, m)
	}
	if cfg.SubHDMirror != "" {
		add(cfg.SubHDMirror)
	}
	s.mu.RLock()
	active := s.activeSubHDMirror
	s.mu.RUnlock()
	if active != "" {
		add(active)
	}
	for _, m := range defaultSubHDMirrors {
		add(m)
	}
	return list
}

func (s *Service) subHDGetWithFailover(ctx context.Context, cfg Config, path string) (mirror string, body []byte, status int, err error) {
	mirrors := s.subHDMirrors(cfg)
	var lastErr error
	for _, m := range mirrors {
		target := m + path
		b, st, e := s.httpGetBytes(ctx, s.jarClient, target, subHDBrowserHeaders(m), 4*1024*1024)
		if e != nil {
			lastErr = e
			continue
		}
		if st >= 500 || st == http.StatusBadGateway || st == http.StatusServiceUnavailable {
			lastErr = fmt.Errorf("SubHD 镜像 %s 返回 HTTP %d", m, st)
			continue
		}
		s.mu.Lock()
		s.activeSubHDMirror = m
		s.mu.Unlock()
		return m, b, st, nil
	}
	if lastErr == nil {
		lastErr = errors.New("所有 SubHD 镜像均不可用")
	}
	return "", nil, 0, lastErr
}

func subHDBrowserHeaders(mirror string) http.Header {
	h := make(http.Header)
	h.Set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
	h.Set("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
	if mirror != "" {
		h.Set("Referer", mirror+"/")
	}
	return h
}

func (s *Service) searchSubHD(ctx context.Context, cfg Config, query string) ([]SubtitleHit, error) {
	q := strings.TrimSpace(query)
	if q == "" {
		return nil, errors.New("请填写有效片名")
	}
	mirror, body, status, err := s.subHDGetWithFailover(ctx, cfg, "/search/"+url.PathEscape(q))
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("SubHD 搜索失败 (HTTP %d)", status)
	}

	page := string(body)
	var hits []SubtitleHit
	seen := make(map[string]bool)

	for _, m := range reSubHDMovieLink.FindAllStringSubmatch(page, -1) {
		relPath, movieID, rawTitle := m[1], m[2], stripHTMLText(m[3])
		if rawTitle == "" || seen[movieID] {
			continue
		}
		seen[movieID] = true
		hits = append(hits, SubtitleHit{
			Source:  SourceSubHD,
			Title:   rawTitle,
			Ext:     "expand",
			Action:  ActionExpand,
			rawURL:  mirror + relPath,
			referer: mirror + "/search/" + url.PathEscape(q),
			subID:   "d:" + movieID,
		})
	}

	// 部分搜索页会直接列出 /a/{sid} 字幕链接
	if len(hits) == 0 {
		for _, m := range reSubHDSubLink.FindAllStringSubmatch(page, -1) {
			relPath, sid, rawTitle := m[1], m[2], stripHTMLText(m[3])
			if rawTitle == "" || seen["a:"+sid] {
				continue
			}
			seen["a:"+sid] = true
			hits = append(hits, SubtitleHit{
				Source:  SourceSubHD,
				Title:   rawTitle,
				Ext:     detectExtHint(rawTitle),
				Action:  ActionDownload,
				rawURL:  mirror + relPath,
				referer: mirror + "/search/" + url.PathEscape(q),
				subID:   sid,
			})
		}
	}
	return hits, nil
}

func (s *Service) expandSubHD(ctx context.Context, cfg Config, hit SubtitleHit) ([]SubtitleHit, error) {
	target := hit.rawURL
	if target == "" {
		return nil, errors.New("缺少 SubHD 影片页地址")
	}
	u, err := url.Parse(target)
	if err != nil {
		return nil, err
	}
	mirror := u.Scheme + "://" + u.Host
	body, status, err := s.httpGetBytes(ctx, s.jarClient, target, subHDBrowserHeaders(mirror), 4*1024*1024)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("SubHD 影片页请求失败 (HTTP %d)", status)
	}

	page := string(body)
	var hits []SubtitleHit
	seen := make(map[string]bool)
	for _, m := range reSubHDSubLink.FindAllStringSubmatch(page, -1) {
		relPath, sid, rawTitle := m[1], m[2], stripHTMLText(m[3])
		if rawTitle == "" || seen[sid] {
			continue
		}
		seen[sid] = true
		hits = append(hits, SubtitleHit{
			Source:   SourceSubHD,
			Title:    rawTitle,
			Ext:      detectExtHint(rawTitle),
			Action:   ActionDownload,
			rawURL:   mirror + relPath,
			referer:  target,
			subID:    sid,
			season:   hit.season,
			episode:  hit.episode,
			titles:   hit.titles,
			fileName: hit.fileName,
		})
	}
	return hits, nil
}

// resolveSubHDDownload 执行 SubHD 真实下载链路：
// 1) POST /api/sub/prepare-download -> 2) POST /api/sub/down (附带 CookieJar)
// 若返回 wechatRequired，调用 POST /api/wechat-gate/code + GET /public/images/wechat-qr.jpg 返回真实公众号二维码与 6 位数字。
// 绝不绕过或破解 Cloudflare Turnstile 或公众号验证。
func (s *Service) resolveSubHDDownload(ctx context.Context, cfg Config, hit SubtitleHit, sessionID string) (dlURL string, challenge *SubtitleChallenge, err error) {
	sid := strings.TrimPrefix(strings.TrimSpace(hit.subID), "a:")
	if sid == "" {
		return "", nil, errors.New("缺少 SubHD 字幕 ID")
	}
	mirror := ""
	if u, parseErr := url.Parse(hit.rawURL); parseErr == nil && u.Host != "" {
		mirror = u.Scheme + "://" + u.Host
	} else {
		mirrors := s.subHDMirrors(cfg)
		if len(mirrors) > 0 {
			mirror = mirrors[0]
		}
	}
	if mirror == "" {
		return "", nil, errors.New("无可用 SubHD 镜像")
	}

	prepPayload, _ := json.Marshal(map[string]string{"sid": sid})
	hdr := subHDBrowserHeaders(mirror)
	hdr.Set("Content-Type", "application/json")
	hdr.Set("Origin", mirror)
	hdr.Set("Referer", mirror+"/a/"+sid)
	hdr.Set("X-Requested-With", "XMLHttpRequest")
	prepBody, prepStatus, _, err := s.httpPostBytes(ctx, s.jarClient, mirror+"/api/sub/prepare-download", bytes.NewReader(prepPayload), hdr, 512*1024)
	if err != nil {
		return "", nil, err
	}
	if prepStatus < 200 || prepStatus >= 300 {
		return "", nil, fmt.Errorf("SubHD 准备下载失败 (HTTP %d)", prepStatus)
	}

	var prepResp struct {
		Success bool   `json:"success"`
		URL     string `json:"url"`
		Msg     string `json:"msg"`
	}
	if err := json.Unmarshal(prepBody, &prepResp); err != nil {
		return "", nil, fmt.Errorf("SubHD 准备下载响应解析失败: %w", err)
	}
	downPath := strings.TrimSpace(prepResp.URL)
	if downPath == "" {
		downPath = "/down/" + sid
	}
	downURL := resolveRelativeURL(mirror, downPath)

	// 调用真实的 /api/sub/down 接口获取直链或验证要求
	dlURL, needWechat, needTurnstile, msg, err := s.callSubHDDownAPI(ctx, mirror, sid, downURL)
	if err != nil {
		return "", nil, err
	}
	if dlURL != "" {
		s.markVerified(SourceSubHD, mirror)
		_ = s.saveCookies()
		return dlURL, nil, nil
	}
	if needWechat {
		ch, chErr := s.startSubHDWechatChallenge(ctx, mirror, downURL, sid, sessionID, &hit)
		if chErr != nil {
			return "", nil, chErr
		}
		return "", &ch, nil
	}
	if needTurnstile {
		if msg == "" {
			msg = "SubHD 今日请求较多触发了 Cloudflare 人机验证，请在浏览器打开下载页完成下载"
		}
		return "", nil, errors.New(msg)
	}
	if msg == "" {
		msg = "SubHD 暂无法直接获取下载链接，请稍后重试或切换其他字幕源"
	}
	return "", nil, errors.New(msg)
}

func (s *Service) callSubHDDownAPI(ctx context.Context, mirror, sid, downURL string) (dlURL string, wechatRequired bool, turnstileRequired bool, msg string, err error) {
	payload, _ := json.Marshal(map[string]any{
		"sid":            sid,
		"turnstileToken": "",
		"timeZone":       "Asia/Shanghai",
	})
	hdr := subHDBrowserHeaders(mirror)
	hdr.Set("Content-Type", "application/json")
	hdr.Set("Origin", mirror)
	hdr.Set("Referer", downURL)
	hdr.Set("X-Requested-With", "XMLHttpRequest")
	body, status, _, err := s.httpPostBytes(ctx, s.jarClient, mirror+"/api/sub/down", bytes.NewReader(payload), hdr, 512*1024)
	if err != nil {
		return "", false, false, "", err
	}
	var resp struct {
		Success           bool   `json:"success"`
		Pass              bool   `json:"pass"`
		URL               string `json:"url"`
		Msg               string `json:"msg"`
		WechatRequired    bool   `json:"wechatRequired"`
		TurnstileRequired bool   `json:"turnstileRequired"`
		DailyLimitReached bool   `json:"dailyLimitReached"`
	}
	if jErr := json.Unmarshal(body, &resp); jErr != nil {
		if status < 200 || status >= 300 {
			return "", false, false, "", fmt.Errorf("SubHD 下载请求失败 (HTTP %d)", status)
		}
		return "", false, false, "", fmt.Errorf("SubHD 下载响应解析失败: %w", jErr)
	}
	if resp.DailyLimitReached {
		m := strings.TrimSpace(resp.Msg)
		if m == "" {
			m = "SubHD 今日下载次数已达上限，请明天再来"
		}
		return "", false, false, m, errors.New(m)
	}
	if resp.WechatRequired {
		return "", true, false, strings.TrimSpace(resp.Msg), nil
	}
	if resp.TurnstileRequired {
		return "", false, true, strings.TrimSpace(resp.Msg), nil
	}
	if resp.Success && resp.Pass && strings.TrimSpace(resp.URL) != "" {
		return resolveRelativeURL(mirror, strings.TrimSpace(resp.URL)), false, false, "", nil
	}
	return "", false, false, strings.TrimSpace(resp.Msg), nil
}

func (s *Service) checkSubHDWechatStatus(ctx context.Context, mirror string) (bool, error) {
	hdr := subHDBrowserHeaders(mirror)
	hdr.Set("Accept", "application/json")
	body, status, err := s.httpGetBytes(ctx, s.jarClient, mirror+"/api/wechat-gate/status", hdr, 128*1024)
	if err != nil {
		return false, err
	}
	if status < 200 || status >= 300 {
		return false, fmt.Errorf("SubHD 状态查询失败 (HTTP %d)", status)
	}
	var resp struct {
		Verified bool `json:"verified"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return false, err
	}
	return resp.Verified, nil
}

func (s *Service) startSubHDWechatChallenge(ctx context.Context, mirror, downURL, sid, sessionID string, pendingHit *SubtitleHit) (SubtitleChallenge, error) {
	// 1. 请求真实 6 位一次性验证码（5 分钟有效）
	hdr := subHDBrowserHeaders(mirror)
	hdr.Set("Content-Type", "application/json")
	hdr.Set("Origin", mirror)
	if downURL != "" {
		hdr.Set("Referer", downURL)
	}
	codeBody, codeStatus, _, err := s.httpPostBytes(ctx, s.jarClient, mirror+"/api/wechat-gate/code", bytes.NewReader([]byte(`{}`)), hdr, 128*1024)
	if err != nil {
		return SubtitleChallenge{}, fmt.Errorf("获取 SubHD 微信验证数字失败: %w", err)
	}
	if codeStatus < 200 || codeStatus >= 300 {
		return SubtitleChallenge{}, fmt.Errorf("获取 SubHD 微信验证数字失败 (HTTP %d)", codeStatus)
	}
	var codeResp struct {
		Code string `json:"code"`
		Msg  string `json:"msg"`
	}
	if err := json.Unmarshal(codeBody, &codeResp); err != nil || strings.TrimSpace(codeResp.Code) == "" {
		return SubtitleChallenge{}, errors.New("SubHD 未返回有效微信验证数字，请稍后重试")
	}
	wechatCode := strings.TrimSpace(codeResp.Code)
	_ = s.saveCookies()

	// 2. 拉取公众号「火星研究社」真实二维码图并转 Data URI
	imgURI := s.fetchSubHDImageDataURI(ctx, mirror, mirror+"/public/images/wechat-qr.jpg")

	fallback := downURL
	if fallback == "" {
		fallback = mirror + "/"
	}
	title := "SubHD 微信公众号验证"
	if pendingHit == nil {
		title = "SubHD 提前扫码验证"
	}
	hint := fmt.Sprintf("1. 微信扫码或搜索公众号「火星研究社」点关注\n2. 在公众号里发送数字：%s（5 分钟内有效）\n3. 发送完成后点击下方「我已发送，立即验证」（30 天内免再验证）", wechatCode)

	ch := s.registerChallenge(pendingChallenge{
		Source:      SourceSubHD,
		Kind:        ChallengeKindWechatQR,
		Mirror:      mirror,
		SubmitURL:   mirror + "/api/wechat-gate/status",
		DownURL:     downURL,
		SID:         sid,
		SessionID:   sessionID,
		PendingHit:  pendingHit,
		FallbackURL: fallback,
	}, SubtitleChallenge{
		Source:           SourceSubHD,
		Kind:             ChallengeKindWechatQR,
		Title:            title,
		Hint:             hint,
		ImageDataURI:     imgURI,
		InputPlaceholder: "无需输入，发送数字后直接点验证",
		FallbackURL:      fallback,
		CanRefresh:       true,
	})
	return ch, nil
}

// beginSubHDVerify 供设置页提前扫码验证 SubHD（也可用于刷新 6 位数字）。
func (s *Service) beginSubHDVerify(ctx context.Context, cfg Config) (BeginVerifyResponse, error) {
	mirrors := s.subHDMirrors(cfg)
	var mirror string
	var lastErr error
	for _, m := range mirrors {
		verified, err := s.checkSubHDWechatStatus(ctx, m)
		if err != nil {
			lastErr = err
			continue
		}
		mirror = m
		s.mu.Lock()
		s.activeSubHDMirror = m
		s.mu.Unlock()
		if verified {
			s.markVerified(SourceSubHD, m)
			_ = s.saveCookies()
			return BeginVerifyResponse{
				Verified: true,
				Status:   s.sourceStatus(SourceSubHD, cfg),
				Message:  "SubHD 微信验证有效（30 天内免再验证）",
			}, nil
		}
		break
	}
	if mirror == "" {
		if lastErr == nil {
			lastErr = errors.New("所有 SubHD 镜像均不可用")
		}
		return BeginVerifyResponse{Status: s.sourceStatus(SourceSubHD, cfg)}, lastErr
	}

	ch, err := s.startSubHDWechatChallenge(ctx, mirror, mirror+"/", "", "", nil)
	if err != nil {
		return BeginVerifyResponse{Status: s.sourceStatus(SourceSubHD, cfg)}, err
	}
	return BeginVerifyResponse{
		Verified:  false,
		Challenge: &ch,
		Status:    s.sourceStatus(SourceSubHD, cfg),
	}, nil
}

// verifySubHDChallenge 检查用户是否已在公众号发送 6 位数字完成解锁，通过后持久化 Cookie 并续跑下载。
func (s *Service) verifySubHDChallenge(ctx context.Context, cfg Config, pc pendingChallenge, _ string) (VerifyResult, error) {
	verified, err := s.checkSubHDWechatStatus(ctx, pc.Mirror)
	if err != nil {
		return VerifyResult{OK: false, Message: err.Error()}, nil
	}
	if !verified {
		return VerifyResult{
			OK:      false,
			Message: "尚未检测到公众号验证通过，请确认已在「火星研究社」发送上方 6 位数字后再点验证",
		}, nil
	}

	s.markVerified(SourceSubHD, pc.Mirror)
	_ = s.saveCookies()

	if pc.PendingHit != nil && pc.SID != "" {
		dlURL, _, _, msg, dlErr := s.callSubHDDownAPI(ctx, pc.Mirror, pc.SID, pc.DownURL)
		if dlErr != nil {
			return VerifyResult{OK: true, RetryReady: true, Message: dlErr.Error()}, nil
		}
		if dlURL != "" {
			hit := *pc.PendingHit
			hit.rawURL = dlURL
			hit.referer = pc.DownURL
			dr, err := s.downloadDirectHit(ctx, hit, pc.SessionID)
			if err != nil {
				return VerifyResult{OK: true, RetryReady: true, Message: err.Error()}, nil
			}
			return VerifyResult{
				OK:         true,
				RetryReady: true,
				LocalPath:  dr.LocalPath,
				Ext:        dr.Ext,
				Title:      dr.Title,
				Lang:       dr.Lang,
				SHA256:     dr.SHA256,
			}, nil
		}
		if msg != "" {
			return VerifyResult{OK: true, RetryReady: true, Message: msg}, nil
		}
	}
	return VerifyResult{OK: true, RetryReady: true, Message: "SubHD 公众号验证成功（30 天内免再验证）"}, nil
}

func (s *Service) fetchSubHDImageDataURI(ctx context.Context, mirror, imgURL string) string {
	b, st, err := s.httpGetBytes(ctx, s.jarClient, imgURL, subHDBrowserHeaders(mirror), 1024*1024)
	if err != nil || st < 200 || st >= 300 || len(b) == 0 {
		return ""
	}
	if len(b) >= 2 && b[0] == 'B' && b[1] == 'M' {
		if pngURI, err := BMPToPNGDataURI(b); err == nil {
			return pngURI
		}
	}
	mime := http.DetectContentType(b)
	if !strings.HasPrefix(mime, "image/") {
		mime = "image/jpeg"
	}
	return "data:" + mime + ";base64," + base64.StdEncoding.EncodeToString(b)
}

func stripHTMLText(s string) string {
	cleaned := reSubHDHTMLTags.ReplaceAllString(s, " ")
	cleaned = html.UnescapeString(cleaned)
	return strings.Join(strings.Fields(cleaned), " ")
}

func detectExtHint(title string) string {
	lower := strings.ToLower(title)
	for _, ext := range []string{"ass", "srt", "ssa", "vtt", "zip", "rar", "7z"} {
		if strings.Contains(lower, "."+ext) || strings.Contains(lower, " "+ext) {
			return ext
		}
	}
	return "zip"
}

func resolveRelativeURL(base, ref string) string {
	bu, err := url.Parse(base)
	if err != nil {
		return ref
	}
	ru, err := url.Parse(ref)
	if err != nil {
		return ref
	}
	return bu.ResolveReference(ru).String()
}

func (s *Service) hasValidCookiesForMirror(mirror string) bool {
	u, err := url.Parse(mirror)
	if err != nil {
		return false
	}
	cookies := s.jar.Cookies(u)
	now := time.Now()
	for _, c := range cookies {
		if c.Value != "" && (c.Expires.IsZero() || c.Expires.After(now)) {
			return true
		}
	}
	return false
}
