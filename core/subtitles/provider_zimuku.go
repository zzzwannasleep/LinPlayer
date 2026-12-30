package subtitles

import (
	"context"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"html"
	"net/http"
	"net/url"
	"regexp"
	"strings"
)

var defaultZimukuMirrors = []string{
	"https://srtku.com",
	"https://zimuku.org",
	"https://zmk.pw",
}

var (
	reZimukuVerifyImg   = regexp.MustCompile(`(?is)<img[^>]*class=["'][^"']*verifyimg[^"']*["'][^>]*src=["'](data:image/[^"']+)["']`)
	reZimukuVerifyImg2  = regexp.MustCompile(`(?is)<img[^>]*src=["'](data:image/[^"']+)["'][^>]*class=["'][^"']*verifyimg[^"']*["']`)
	reZimukuSubsLink    = regexp.MustCompile(`(?is)<a[^>]+href=["'](/subs/(\d+)\.html)["'][^>]*>(.*?)</a>`)
	reZimukuDetailLink  = regexp.MustCompile(`(?is)<a[^>]+href=["'](/detail/(\d+)\.html)["'][^>]*>(.*?)</a>`)
	reZimukuDldLink     = regexp.MustCompile(`(?is)href=["']((?:https?://[^"']+)?/dld/(\d+)\.html)["']`)
	reZimukuDownloadURL = regexp.MustCompile(`(?is)href=["']((?:https?://[^"']+)?/download/[^"']+)["']`)
)

func (s *Service) zimukuMirrors(cfg Config) []string {
	if len(s.zimukuMirrorsOverride) > 0 {
		return s.zimukuMirrorsOverride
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
	if cfg.ZimukuMirror != "" {
		add(cfg.ZimukuMirror)
	}
	s.mu.RLock()
	active := s.activeZimukuMirror
	s.mu.RUnlock()
	if active != "" {
		add(active)
	}
	for _, m := range defaultZimukuMirrors {
		add(m)
	}
	return list
}

func isZimukuWAF(status int, page string) bool {
	return strings.Contains(page, "security_verify_img") ||
		strings.Contains(page, `class="verifyimg"`) ||
		strings.Contains(page, `class='verifyimg'`) ||
		strings.Contains(page, "网站访问认证页面") ||
		(status == http.StatusNotFound && strings.Contains(page, "verifyimg"))
}

func extractZimukuCaptchaDataURI(page string) (string, error) {
	var rawURI string
	if m := reZimukuVerifyImg.FindStringSubmatch(page); len(m) > 1 {
		rawURI = strings.TrimSpace(m[1])
	} else if m := reZimukuVerifyImg2.FindStringSubmatch(page); len(m) > 1 {
		rawURI = strings.TrimSpace(m[1])
	}
	if rawURI == "" {
		return "", errors.New("未在字幕库 WAF 页面中找到验证码图片")
	}
	lower := strings.ToLower(rawURI)
	if strings.HasPrefix(lower, "data:image/bmp;base64,") {
		b64 := rawURI[len("data:image/bmp;base64,"):]
		b64 = strings.ReplaceAll(strings.ReplaceAll(b64, "\r", ""), "\n", "")
		bmpBytes, err := base64.StdEncoding.DecodeString(b64)
		if err != nil {
			return "", fmt.Errorf("字幕库 BMP 验证码 Base64 解码失败: %w", err)
		}
		return BMPToPNGDataURI(bmpBytes)
	}
	return rawURI, nil
}

func (s *Service) zimukuGetWithFailover(ctx context.Context, cfg Config, path string) (mirror string, body []byte, status int, err error) {
	mirrors := s.zimukuMirrors(cfg)
	var lastErr error
	for _, m := range mirrors {
		b, st, e := s.httpGetBytes(ctx, s.jarClient, m+path, subHDBrowserHeaders(m), 4*1024*1024)
		if e != nil {
			lastErr = e
			continue
		}
		if st >= 500 || st == http.StatusBadGateway || st == http.StatusServiceUnavailable {
			lastErr = fmt.Errorf("字幕库镜像 %s 返回 HTTP %d", m, st)
			continue
		}
		s.mu.Lock()
		s.activeZimukuMirror = m
		s.mu.Unlock()
		return m, b, st, nil
	}
	if lastErr == nil {
		lastErr = errors.New("所有字幕库镜像均不可用")
	}
	return "", nil, 0, lastErr
}

func (s *Service) buildZimukuChallenge(mirror, page, fallbackURL, sessionID string, pendingHit *SubtitleHit) (*SubtitleChallenge, error) {
	imgURI, err := extractZimukuCaptchaDataURI(page)
	if err != nil {
		return nil, err
	}
	ch := s.registerChallenge(pendingChallenge{
		Source:      SourceZimuku,
		Kind:        ChallengeKindImageCaptcha,
		Mirror:      mirror,
		SessionID:   sessionID,
		PendingHit:  pendingHit,
		FallbackURL: fallbackURL,
	}, SubtitleChallenge{
		Source:           SourceZimuku,
		Kind:             ChallengeKindImageCaptcha,
		Title:            "字幕库访问验证",
		Hint:             "请输入图片中的字符完成访问验证，验证后将自动缓存凭证",
		ImageDataURI:     imgURI,
		InputPlaceholder: "输入图中 4~5 位字符",
		FallbackURL:      fallbackURL,
		CanRefresh:       true,
	})
	return &ch, nil
}

func (s *Service) searchZimuku(ctx context.Context, cfg Config, query, sessionID string) ([]SubtitleHit, *SubtitleChallenge, error) {
	q := strings.TrimSpace(query)
	if q == "" {
		return nil, nil, errors.New("请填写有效片名")
	}
	searchPath := "/search?q=" + url.QueryEscape(q)
	mirror, body, status, err := s.zimukuGetWithFailover(ctx, cfg, searchPath)
	if err != nil {
		return nil, nil, err
	}
	page := string(body)
	if isZimukuWAF(status, page) {
		s.markExpired(SourceZimuku)
		ch, chErr := s.buildZimukuChallenge(mirror, page, mirror+searchPath, sessionID, nil)
		if chErr != nil {
			return nil, nil, chErr
		}
		return nil, ch, nil
	}
	if status < 200 || status >= 300 {
		return nil, nil, fmt.Errorf("字幕库搜索失败 (HTTP %d)", status)
	}
	s.markVerified(SourceZimuku, mirror)

	var hits []SubtitleHit
	seen := make(map[string]bool)
	for _, m := range reZimukuSubsLink.FindAllStringSubmatch(page, -1) {
		relPath, id, title := m[1], m[2], stripHTMLText(m[3])
		if title == "" || seen["subs:"+id] {
			continue
		}
		seen["subs:"+id] = true
		hits = append(hits, SubtitleHit{
			Source:  SourceZimuku,
			Title:   title,
			Ext:     "expand",
			Action:  ActionExpand,
			rawURL:  mirror + relPath,
			referer: mirror + searchPath,
			subID:   "subs:" + id,
		})
	}
	if len(hits) == 0 {
		for _, m := range reZimukuDetailLink.FindAllStringSubmatch(page, -1) {
			relPath, id, title := m[1], m[2], stripHTMLText(m[3])
			if title == "" || seen["detail:"+id] {
				continue
			}
			seen["detail:"+id] = true
			hits = append(hits, SubtitleHit{
				Source:  SourceZimuku,
				Title:   title,
				Ext:     detectExtHint(title),
				Action:  ActionDownload,
				rawURL:  mirror + relPath,
				referer: mirror + searchPath,
				subID:   "detail:" + id,
			})
		}
	}
	return hits, nil, nil
}

func (s *Service) expandZimuku(ctx context.Context, cfg Config, hit SubtitleHit, sessionID string) ([]SubtitleHit, *SubtitleChallenge, error) {
	target := hit.rawURL
	if target == "" {
		return nil, nil, errors.New("缺少字幕库影片页地址")
	}
	u, err := url.Parse(target)
	if err != nil {
		return nil, nil, err
	}
	mirror := u.Scheme + "://" + u.Host
	body, status, err := s.httpGetBytes(ctx, s.jarClient, target, subHDBrowserHeaders(mirror), 4*1024*1024)
	if err != nil {
		return nil, nil, err
	}
	page := string(body)
	if isZimukuWAF(status, page) {
		s.markExpired(SourceZimuku)
		ch, chErr := s.buildZimukuChallenge(mirror, page, target, sessionID, nil)
		if chErr != nil {
			return nil, nil, chErr
		}
		return nil, ch, nil
	}
	if status < 200 || status >= 300 {
		return nil, nil, fmt.Errorf("字幕库影片页请求失败 (HTTP %d)", status)
	}

	var hits []SubtitleHit
	seen := make(map[string]bool)
	for _, m := range reZimukuDetailLink.FindAllStringSubmatch(page, -1) {
		relPath, id, title := m[1], m[2], stripHTMLText(m[3])
		if title == "" || seen[id] {
			continue
		}
		seen[id] = true
		hits = append(hits, SubtitleHit{
			Source:   SourceZimuku,
			Title:    title,
			Ext:      detectExtHint(title),
			Action:   ActionDownload,
			rawURL:   mirror + relPath,
			referer:  target,
			subID:    "detail:" + id,
			season:   hit.season,
			episode:  hit.episode,
			titles:   hit.titles,
			fileName: hit.fileName,
		})
	}
	return hits, nil, nil
}

func (s *Service) resolveZimukuDownload(ctx context.Context, cfg Config, hit SubtitleHit, sessionID string) (dlURL string, referer string, challenge *SubtitleChallenge, err error) {
	detailURL := hit.rawURL
	if detailURL == "" {
		return "", "", nil, errors.New("缺少字幕库详情页地址")
	}
	u, err := url.Parse(detailURL)
	if err != nil {
		return "", "", nil, err
	}
	mirror := u.Scheme + "://" + u.Host

	// 1. 访问 /detail/{id}.html 提取 /dld/{id}.html
	detailBody, st, err := s.httpGetBytes(ctx, s.jarClient, detailURL, subHDBrowserHeaders(mirror), 4*1024*1024)
	if err != nil {
		return "", "", nil, err
	}
	detailPage := string(detailBody)
	if isZimukuWAF(st, detailPage) {
		s.markExpired(SourceZimuku)
		ch, chErr := s.buildZimukuChallenge(mirror, detailPage, detailURL, sessionID, &hit)
		return "", "", ch, chErr
	}
	if st < 200 || st >= 300 {
		return "", "", nil, fmt.Errorf("字幕库详情页请求失败 (HTTP %d)", st)
	}

	dldURL := ""
	if m := reZimukuDldLink.FindStringSubmatch(detailPage); len(m) > 1 {
		dldURL = resolveRelativeURL(mirror, html.UnescapeString(strings.TrimSpace(m[1])))
	} else if direct := reZimukuDownloadURL.FindStringSubmatch(detailPage); len(direct) > 1 {
		return resolveRelativeURL(mirror, html.UnescapeString(strings.TrimSpace(direct[1]))), detailURL, nil, nil
	}
	if dldURL == "" {
		return "", "", nil, errors.New("未在字幕库详情页找到下载入口")
	}

	// 2. 访问 /dld/{id}.html 提取 /download/... 线路直链
	hdr := subHDBrowserHeaders(mirror)
	hdr.Set("Referer", detailURL)
	dldBody, dldSt, err := s.httpGetBytes(ctx, s.jarClient, dldURL, hdr, 2*1024*1024)
	if err != nil {
		return "", "", nil, err
	}
	dldPage := string(dldBody)
	if isZimukuWAF(dldSt, dldPage) {
		s.markExpired(SourceZimuku)
		ch, chErr := s.buildZimukuChallenge(mirror, dldPage, dldURL, sessionID, &hit)
		return "", "", ch, chErr
	}
	if m := reZimukuDownloadURL.FindStringSubmatch(dldPage); len(m) > 1 {
		return resolveRelativeURL(dldURL, html.UnescapeString(strings.TrimSpace(m[1]))), dldURL, nil, nil
	}
	return "", "", nil, errors.New("未在字幕库下载页找到直链")
}

// beginZimukuVerify 供设置页提前验证字幕库或刷新验证码（Refresh=true 强制换一张）。
func (s *Service) beginZimukuVerify(ctx context.Context, cfg Config, refresh bool) (BeginVerifyResponse, error) {
	if refresh {
		// 清除现有字幕库 Cookie 以获取新的 WAF 图形验证码。
		for _, m := range s.zimukuMirrors(cfg) {
			s.clearCookiesForMirror(m)
		}
	}
	mirror, body, status, err := s.zimukuGetWithFailover(ctx, cfg, "/")
	if err != nil {
		return BeginVerifyResponse{Status: s.sourceStatus(SourceZimuku, cfg)}, err
	}
	page := string(body)
	if !isZimukuWAF(status, page) && status >= 200 && status < 300 {
		s.markVerified(SourceZimuku, mirror)
		_ = s.saveCookies()
		return BeginVerifyResponse{
			Verified: true,
			Status:   s.sourceStatus(SourceZimuku, cfg),
			Message:  "字幕库当前无需验证，可直接搜索下载",
		}, nil
	}

	ch, chErr := s.buildZimukuChallenge(mirror, page, mirror+"/", "", nil)
	if chErr != nil {
		return BeginVerifyResponse{Status: s.sourceStatus(SourceZimuku, cfg)}, chErr
	}
	return BeginVerifyResponse{
		Verified:  false,
		Challenge: ch,
		Status:    s.sourceStatus(SourceZimuku, cfg),
	}, nil
}

// verifyZimukuChallenge 将用户输入的字符按字节转小写十六进制提交云锁 WAF 验证，
// 校验通过后回访首页确认过墙并持久化 Cookie（含 security_session_high_verify）。
func (s *Service) verifyZimukuChallenge(ctx context.Context, cfg Config, pc pendingChallenge, code string) (VerifyResult, error) {
	code = strings.TrimSpace(code)
	if code == "" {
		return VerifyResult{OK: false, Message: "请输入图形验证码"}, nil
	}
	hexCode := hex.EncodeToString([]byte(code))
	verifyURL := strings.TrimRight(pc.Mirror, "/") + "/?security_verify_img=" + hexCode

	body, status, err := s.httpGetBytes(ctx, s.jarClient, verifyURL, subHDBrowserHeaders(pc.Mirror), 1024*1024)
	if err != nil {
		return VerifyResult{OK: false, Message: err.Error()}, nil
	}
	page := string(body)

	// 云锁验证通过特征：包含 YunSuoAutoJump 或不再命中 WAF 标记。
	passed := strings.Contains(page, "YunSuoAutoJump") || (!isZimukuWAF(status, page) && status >= 200 && status < 400)
	if !passed {
		// 验证失败：若页面带新验证码，一并返回方便用户重试。
		newCh, _ := s.buildZimukuChallenge(pc.Mirror, page, pc.FallbackURL, pc.SessionID, pc.PendingHit)
		return VerifyResult{
			OK:        false,
			Challenge: newCh,
			Message:   "验证码不正确，请重新输入",
		}, nil
	}

	// 回访首页确认过墙并让服务端下发最终会话 Cookie。
	homeBody, homeSt, homeErr := s.httpGetBytes(ctx, s.jarClient, strings.TrimRight(pc.Mirror, "/")+"/", subHDBrowserHeaders(pc.Mirror), 1024*1024)
	if homeErr == nil && isZimukuWAF(homeSt, string(homeBody)) {
		newCh, _ := s.buildZimukuChallenge(pc.Mirror, string(homeBody), pc.FallbackURL, pc.SessionID, pc.PendingHit)
		return VerifyResult{
			OK:        false,
			Challenge: newCh,
			Message:   "验证未通过，请重新输入验证码",
		}, nil
	}

	s.markVerified(SourceZimuku, pc.Mirror)
	_ = s.saveCookies()

	// 若原操作是下载，自动续跑下载流程。
	if pc.PendingHit != nil {
		dlURL, ref, newCh, dlErr := s.resolveZimukuDownload(ctx, cfg, *pc.PendingHit, pc.SessionID)
		if dlErr != nil {
			return VerifyResult{OK: true, RetryReady: true, Message: dlErr.Error()}, nil
		}
		if newCh != nil {
			return VerifyResult{OK: false, Challenge: newCh, Message: "需要重新验证"}, nil
		}
		hit := *pc.PendingHit
		hit.rawURL = dlURL
		hit.referer = ref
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

	return VerifyResult{
		OK:         true,
		RetryReady: true,
		Message:    "字幕库验证成功，已持久化会话凭证",
	}, nil
}
