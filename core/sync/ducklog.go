package sync

// Ducklog 接入（Trakt API v2 兼容 · 公开客户端 + 设备码流程直连，无需 oauth-proxy）。
//
// 接入文档要点：
//   - 授权域名：https://ducklog.feifeiduck.cn（/oauth/device/code, /oauth/device/token, /oauth/token, /oauth/revoke, /activate）
//   - API 域名：https://ducklog-api.feifeiduck.cn（/users/me?extended=full, /scrobble/*, /sync/*, /calendars/*）
//   - 不支持 GET /users/settings（404），必须用 GET /users/me?extended=full。
//   - 刷新令牌采用轮换机制（60 秒重放保护），必须持久化保存新的 refresh_token。

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"

	"linplayer/core/httpx"
)

var ducklogRefreshMu sync.Mutex

func ducklogAPIHeaders(access string) map[string]string {
	return map[string]string{
		"Authorization":     "Bearer " + access,
		"trakt-api-version": "2",
		"trakt-api-key":     DucklogClientID(),
		"Content-Type":      "application/json",
	}
}

func postDucklogAuth(ctx context.Context, path string, body any) (int, []byte, error) {
	b, err := json.Marshal(body)
	if err != nil {
		return 0, nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(DucklogAuth, "/")+path, strings.NewReader(string(b)))
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := httpx.Client().Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	raw, _ := readAll(resp)
	return resp.StatusCode, raw, nil
}

// DucklogRequestDeviceCode 第一步：向 Ducklog 授权域名直接申请设备码（公开客户端无需 secret）。
func DucklogRequestDeviceCode(ctx context.Context) (*TraktDeviceCode, error) {
	cid := DucklogClientID()
	if cid == "" {
		return nil, fmt.Errorf("未配置 Ducklog client_id")
	}
	code, b, err := postDucklogAuth(ctx, "/oauth/device/code", map[string]string{
		"client_id": cid,
	})
	if err != nil {
		return nil, err
	}
	if code < 200 || code >= 300 {
		return nil, fmt.Errorf("Ducklog 申请设备码失败: %s", extractProxyError(b, fmt.Sprintf("HTTP %d", code)))
	}
	var j map[string]any
	if json.Unmarshal(b, &j) != nil {
		return nil, fmt.Errorf("Ducklog 返回的不是 JSON")
	}
	verURL := jstr(j, "verification_url")
	if verURL == "" {
		verURL = strings.TrimRight(DucklogAuth, "/") + "/activate"
	}
	return &TraktDeviceCode{
		DeviceCode:      jstr(j, "device_code"),
		UserCode:        jstr(j, "user_code"),
		VerificationURL: verURL,
		Interval:        jint(j, "interval", 5),
		ExpiresIn:       jint(j, "expires_in", 600),
	}, nil
}

// DucklogPollOnce 第二步：轮询一次设备码换取令牌。
func DucklogPollOnce(ctx context.Context, deviceCode string) TraktPollResult {
	none := func(s string) TraktPollResult { return TraktPollResult{State: s} }
	deviceCode = strings.TrimSpace(deviceCode)
	if deviceCode == "" {
		return TraktPollResult{State: "error", Error: "缺少 device_code"}
	}
	code, b, err := postDucklogAuth(ctx, "/oauth/device/token", map[string]string{
		"code":      deviceCode,
		"client_id": DucklogClientID(),
	})
	if err != nil {
		return TraktPollResult{State: "error", Error: err.Error()}
	}
	switch code {
	case 200:
		var tok map[string]any
		if json.Unmarshal(b, &tok) != nil {
			return TraktPollResult{State: "error", Error: "Ducklog 返回的不是 JSON"}
		}
		acc := ducklogAccountFromToken(ctx, tok, nil)
		if acc == nil || acc.AccessToken == "" {
			return TraktPollResult{State: "error", Error: "Ducklog 未返回有效令牌"}
		}
		return TraktPollResult{State: "authorized", Account: acc.Public(), rawAccount: acc}
	case 400:
		var m map[string]any
		if json.Unmarshal(b, &m) == nil {
			switch jstr(m, "error") {
			case "unauthorized_client":
				return TraktPollResult{State: "error", Error: "该 Ducklog 应用未启用设备码流程，请在 Ducklog 开发者后台开启"}
			case "expired_token":
				return none("expired")
			case "access_denied":
				return none("denied")
			case "slow_down":
				return none("slowDown")
			}
		}
		return none("pending")
	case 401:
		return TraktPollResult{State: "error", Error: extractProxyError(b, "Ducklog 客户端凭据无效或已停用")}
	case 429:
		return none("slowDown")
	case 404, 409, 410:
		return none("expired")
	case 418:
		return none("denied")
	}
	return TraktPollResult{State: "error", Error: extractProxyError(b, fmt.Sprintf("HTTP %d", code))}
}

// DucklogRefresh 用 refresh_token 换新令牌（公开客户端直连，令牌轮换后必须持久化）。
func DucklogRefresh(ctx context.Context, a *Account) *Account {
	if a == nil || a.RefreshToken == nil || *a.RefreshToken == "" {
		return nil
	}
	code, b, err := postDucklogAuth(ctx, "/oauth/token", map[string]string{
		"refresh_token": *a.RefreshToken,
		"client_id":     DucklogClientID(),
		"grant_type":    "refresh_token",
	})
	if err != nil || code < 200 || code >= 300 {
		return nil
	}
	var tok map[string]any
	if json.Unmarshal(b, &tok) != nil {
		return nil
	}
	return ducklogAccountFromToken(ctx, tok, a)
}

// DucklogRevoke 登出时尽力通知 Ducklog 撤销访问令牌及配对的刷新令牌，失败不阻塞登出。
func DucklogRevoke(ctx context.Context, a *Account) {
	if a == nil || a.AccessToken == "" {
		return
	}
	rctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	_, _, _ = postDucklogAuth(rctx, "/oauth/revoke", map[string]string{
		"token":     a.AccessToken,
		"client_id": DucklogClientID(),
	})
}

// DucklogEnsureValid 确保令牌有效：过期就刷新，单飞互斥锁防止并发消耗轮换 refresh_token。
func DucklogEnsureValid(ctx context.Context, a *Account) *Account {
	if a == nil {
		return nil
	}
	if !a.IsExpired(NowMs()) {
		return a
	}
	ducklogRefreshMu.Lock()
	defer ducklogRefreshMu.Unlock()
	cur := Load("ducklog")
	if cur != nil && !cur.IsExpired(NowMs()) {
		return cur
	}
	base := a
	if cur != nil && cur.RefreshToken != nil && *cur.RefreshToken != "" {
		base = cur
	}
	fresh := DucklogRefresh(ctx, base)
	if fresh != nil {
		_ = Save("ducklog", fresh)
	}
	return fresh
}

// DucklogForceRefresh 上游返回 401 时的强制刷新兜底。
func DucklogForceRefresh(ctx context.Context, failed *Account) *Account {
	if failed == nil {
		return nil
	}
	ducklogRefreshMu.Lock()
	defer ducklogRefreshMu.Unlock()
	cur := Load("ducklog")
	if cur != nil && cur.AccessToken != "" && cur.AccessToken != failed.AccessToken && !cur.IsExpired(NowMs()) {
		return cur
	}
	base := failed
	if cur != nil && cur.RefreshToken != nil && *cur.RefreshToken != "" {
		base = cur
	}
	fresh := DucklogRefresh(ctx, base)
	if fresh != nil {
		_ = Save("ducklog", fresh)
	}
	return fresh
}

func ducklogAccountFromToken(ctx context.Context, tok map[string]any, fallback *Account) *Account {
	access := jstr(tok, "access_token")
	if access == "" && fallback != nil {
		access = fallback.AccessToken
	}
	a := &Account{Service: "ducklog", AccessToken: access}
	if rt := jstr(tok, "refresh_token"); rt != "" {
		a.RefreshToken = &rt
	} else if fallback != nil {
		a.RefreshToken = fallback.RefreshToken
	}
	createdAt, hasCreated := tok["created_at"].(float64)
	expiresIn, hasExpires := tok["expires_in"].(float64)
	switch {
	case hasCreated && hasExpires:
		v := int64(createdAt+expiresIn) * 1000
		a.ExpiresAt = &v
	case hasExpires:
		v := NowMs() + int64(expiresIn)*1000
		a.ExpiresAt = &v
	case fallback != nil:
		a.ExpiresAt = fallback.ExpiresAt
	}
	if fallback != nil && fallback.Username != nil && *fallback.Username != "" {
		a.Username = fallback.Username
		a.UserID = fallback.UserID
	} else if displayName, slug := ducklogMe(ctx, access); displayName != "" || slug != "" {
		if displayName != "" {
			a.Username = &displayName
		} else {
			a.Username = &slug
		}
		if slug != "" {
			a.UserID = &slug
		}
	}
	return a
}

// ducklogMe 调用 GET /users/me?extended=full（Ducklog 不支持 /users/settings）。
// 返回 (显示名优先 name 回退 username, 12位公开ID username/slug)。
func ducklogMe(ctx context.Context, access string) (string, string) {
	if access == "" {
		return "", ""
	}
	u := strings.TrimRight(DucklogAPI, "/") + "/users/me?extended=full"
	b, code, err := httpx.GetJSON(ctx, httpx.Client(), u, toHeader(ducklogAPIHeaders(access)))
	if err != nil || code != 200 {
		return "", ""
	}
	var j map[string]any
	if json.Unmarshal(b, &j) != nil {
		return "", ""
	}
	username := strings.TrimSpace(jstr(j, "username"))
	name := strings.TrimSpace(jstr(j, "name"))
	if name == "" {
		name = username
	}
	return name, username
}

// DucklogCalendar 获取在追剧集首播日历（GET /calendars/my/shows/{start_date}/{days}?extended=full）。
func DucklogCalendar(ctx context.Context, a *Account, startOffsetDays, days int64) []CalendarEntry {
	out := []CalendarEntry{}
	valid := DucklogEnsureValid(ctx, a)
	if valid == nil {
		return out
	}
	if days < 1 {
		days = 1
	}
	if days > 41 {
		days = 41
	}
	u := fmt.Sprintf("%s/calendars/my/shows/%s/%d?extended=full", strings.TrimRight(DucklogAPI, "/"), DateStrDaysAgo(startOffsetDays), days)
	b, code, err := httpx.GetJSON(ctx, httpx.Client(), u, toHeader(ducklogAPIHeaders(valid.AccessToken)))
	if err == nil && code == 401 {
		if fresh := DucklogForceRefresh(ctx, valid); fresh != nil {
			b, code, err = httpx.GetJSON(ctx, httpx.Client(), u, toHeader(ducklogAPIHeaders(fresh.AccessToken)))
		}
	}
	if err != nil || code < 200 || code >= 300 {
		return out
	}
	var list []map[string]any
	if json.Unmarshal(b, &list) != nil {
		return out
	}
	for _, raw := range list {
		show, _ := raw["show"].(map[string]any)
		if show == nil {
			continue
		}
		title := jstr(show, "title")
		if title == "" {
			title = "未知剧集"
		}
		e := CalendarEntry{Title: title, Source: "ducklog"}
		if ids, _ := show["ids"].(map[string]any); ids != nil {
			if v, ok := ids["tmdb"].(float64); ok && v > 0 {
				id := int64(v)
				e.TMDBID = &id
			}
		}
		if ad := jstr(raw, "first_aired"); ad != "" {
			e.AirDate = &ad
		}
		if ep, _ := raw["episode"].(map[string]any); ep != nil {
			var parts []string
			s, hasS := ep["season"].(float64)
			n, hasN := ep["number"].(float64)
			if hasS && hasN {
				parts = append(parts, fmt.Sprintf("S%02dE%02d", int(s), int(n)))
				si, ni := int(s), int(n)
				e.Season, e.Episode = &si, &ni
			}
			if t := jstr(ep, "title"); t != "" {
				parts = append(parts, t)
			}
			if len(parts) > 0 {
				sub := strings.Join(parts, " · ")
				e.Subtitle = &sub
			}
		}
		out = append(out, e)
	}
	return out
}
