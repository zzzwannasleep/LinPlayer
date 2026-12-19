package sync

// Trakt:设备码登录 / 刷新 / scrobble / 放送表。
//
// ★ 所有需要 client_secret 的那几步(换 token / 刷新)都经**自建代理**,
// 客户端不持有 secret。代理地址与共享密钥是编译期注入的(见 sync.go 顶部)。

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"linplayer/core/httpx"
)

var (
	// traktRefreshMu 串行化 Trakt 令牌刷新。
	// ★ Trakt 的 access_token 有效期仅 24 小时，且 refresh_token 单次有效（轮换）：
	//   若多个协程并发刷新同一个旧 refresh_token，后到的请求会触发 invalid_grant 误报掉登录。
	traktRefreshMu sync.Mutex

	// traktProxyOverride 仅包内单元测试使用，指向本地 httptest 代理。
	traktProxyOverride string
)

// TraktDeviceCode 设备码流程第一步的返回。
type TraktDeviceCode struct {
	DeviceCode      string `json:"device_code"`
	UserCode        string `json:"user_code"`
	VerificationURL string `json:"verification_url"`
	Interval        int64  `json:"interval"`
	ExpiresIn       int64  `json:"expires_in"`
}

// TraktPollResult 轮询一次的结果。
//
// state:pending | slowDown | authorized | expired | denied | error
type TraktPollResult struct {
	State      string         `json:"state"`
	Account    *PublicAccount `json:"account"`
	Error      string         `json:"error,omitempty"`
	rawAccount *Account
}

func traktAPIHeaders(access string) map[string]string {
	return map[string]string{
		"Authorization":     "Bearer " + access,
		"trakt-api-version": "2",
		"trakt-api-key":     TraktClientID(),
	}
}

// postProxy 往自建代理发一条 JSON 请求。
// PostProxy 给同步以外的代理路由用(system.sendReport)。
func PostProxy(ctx context.Context, path string, body any) (int, []byte, error) {
	return postProxy(ctx, path, body)
}

func postProxy(ctx context.Context, path string, body any) (int, []byte, error) {
	base := traktProxyOverride
	if base == "" {
		if !UseProxy() {
			return 0, nil, fmt.Errorf("这个构建没有配同步服务(需要在构建环境里提供 LP_SYNC_PROXY_BASE)")
		}
		base = ProxyBase()
	}
	var rd *strings.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return 0, nil, err
		}
		rd = strings.NewReader(string(b))
	} else {
		rd = strings.NewReader("")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+path, rd)
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	for k, v := range ProxyHeaders() {
		req.Header.Set(k, v)
	}
	resp, err := httpx.Client().Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	b, _ := readAll(resp)
	return resp.StatusCode, b, nil
}

// TraktRequestDeviceCode 第一步:申请设备码(走代理)。
func TraktRequestDeviceCode(ctx context.Context) (*TraktDeviceCode, error) {
	code, b, err := postProxy(ctx, "/trakt/device", nil)
	if err != nil {
		return nil, err
	}
	if code < 200 || code >= 300 {
		return nil, fmt.Errorf("Trakt 申请设备码失败: HTTP %d", code)
	}
	var j map[string]any
	if json.Unmarshal(b, &j) != nil {
		return nil, fmt.Errorf("Trakt 返回的不是 JSON")
	}
	return &TraktDeviceCode{
		DeviceCode:      jstr(j, "device_code"),
		UserCode:        jstr(j, "user_code"),
		VerificationURL: jstr(j, "verification_url"),
		Interval:        jint(j, "interval", 5),
		ExpiresIn:       jint(j, "expires_in", 600),
	}, nil
}

// TraktPollOnce 第二步:轮询一次(走代理)。
//
// ★ 状态码语义**照 Trakt 设备码流程原样**:400 是「还没授权」不是错误,
// 429 是「问太快了」;422 是 oauth-proxy 拒收非法请求参数,必须立即报错。
func TraktPollOnce(ctx context.Context, deviceCode string) TraktPollResult {
	none := func(s string) TraktPollResult { return TraktPollResult{State: s} }
	deviceCode = strings.TrimSpace(deviceCode)
	if deviceCode == "" {
		return TraktPollResult{State: "error", Error: "缺少 device_code"}
	}
	code, b, err := postProxy(ctx, "/trakt/token", map[string]string{"device_code": deviceCode})
	if err != nil {
		return TraktPollResult{State: "error", Error: err.Error()}
	}
	switch code {
	case 200:
		var tok map[string]any
		if json.Unmarshal(b, &tok) != nil {
			return TraktPollResult{State: "error", Error: "Trakt 返回的不是 JSON"}
		}
		acc := traktAccountFromToken(ctx, tok, nil)
		if acc == nil || acc.AccessToken == "" {
			return TraktPollResult{State: "error", Error: "Trakt 未返回有效令牌"}
		}
		return TraktPollResult{State: "authorized", Account: acc.Public(), rawAccount: acc}
	case 400:
		return none("pending") // 仍在等待授权
	case 422:
		return TraktPollResult{State: "error", Error: extractProxyError(b, "客户端参数无效 (HTTP 422)")}
	case 429:
		return none("slowDown") // 轮询过快
	case 404, 409, 410:
		return none("expired")
	case 418:
		return none("denied")
	}
	return TraktPollResult{State: "error", Error: extractProxyError(b, fmt.Sprintf("HTTP %d", code))}
}

func extractProxyError(b []byte, fallback string) string {
	var m map[string]any
	if json.Unmarshal(b, &m) == nil {
		for _, k := range []string{"message", "error_description", "error"} {
			if msg := strings.TrimSpace(jstr(m, k)); msg != "" {
				return truncate(msg, 200)
			}
		}
	}
	return fallback
}

// TraktRefresh 用 refresh_token 换新令牌(走代理)。失败返回 nil(通常要重登)。
func TraktRefresh(ctx context.Context, a *Account) *Account {
	if a == nil || a.RefreshToken == nil || *a.RefreshToken == "" {
		return nil
	}
	code, b, err := postProxy(ctx, "/trakt/refresh", map[string]string{"refresh_token": *a.RefreshToken})
	if err != nil || code < 200 || code >= 300 {
		return nil
	}
	var tok map[string]any
	if json.Unmarshal(b, &tok) != nil {
		return nil
	}
	return traktAccountFromToken(ctx, tok, a)
}

// TraktRevoke 尽力通知 Trakt 撤销令牌（登出时释放免费账号社区应用名额），失败不阻塞登出。
func TraktRevoke(ctx context.Context, a *Account) {
	if a == nil || a.AccessToken == "" {
		return
	}
	if traktProxyOverride == "" && !UseProxy() {
		return
	}
	rctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	_, _, _ = postProxy(rctx, "/trakt/revoke", map[string]string{"token": a.AccessToken})
}

// TraktEnsureValid 确保令牌有效:过期就刷新。返回可用账号或 nil。
// 带单飞互斥锁与二次检查，防止单次有效的 refresh_token 被并发消耗。
func TraktEnsureValid(ctx context.Context, a *Account) *Account {
	if a == nil {
		return nil
	}
	if !a.IsExpired(NowMs()) {
		return a
	}
	traktRefreshMu.Lock()
	defer traktRefreshMu.Unlock()
	cur := Load("trakt")
	if cur != nil && !cur.IsExpired(NowMs()) {
		return cur
	}
	base := a
	if cur != nil && cur.RefreshToken != nil && *cur.RefreshToken != "" {
		base = cur
	}
	fresh := TraktRefresh(ctx, base)
	if fresh != nil {
		_ = Save("trakt", fresh) // ★ 刷出来的新令牌要落盘,否则每次启动都要刷一遍
	}
	return fresh
}

// TraktForceRefresh 上游返回 401 时的强制刷新兜底。
// 若已有其他协程刚刷出新 access_token，直接复用而不重复消耗 refresh_token。
func TraktForceRefresh(ctx context.Context, failed *Account) *Account {
	if failed == nil {
		return nil
	}
	traktRefreshMu.Lock()
	defer traktRefreshMu.Unlock()
	cur := Load("trakt")
	if cur != nil && cur.AccessToken != "" && cur.AccessToken != failed.AccessToken && !cur.IsExpired(NowMs()) {
		return cur
	}
	base := failed
	if cur != nil && cur.RefreshToken != nil && *cur.RefreshToken != "" {
		base = cur
	}
	fresh := TraktRefresh(ctx, base)
	if fresh != nil {
		_ = Save("trakt", fresh)
	}
	return fresh
}

func traktAccountFromToken(ctx context.Context, tok map[string]any, fallback *Account) *Account {
	access := jstr(tok, "access_token")
	if access == "" && fallback != nil {
		access = fallback.AccessToken
	}
	a := &Account{Service: "trakt", AccessToken: access}
	if rt := jstr(tok, "refresh_token"); rt != "" {
		a.RefreshToken = &rt
	} else if fallback != nil {
		a.RefreshToken = fallback.RefreshToken
	}
	// ★ Trakt 给的是 created_at + expires_in(秒),要自己算出绝对时刻。
	//   只记 expires_in 的话,重启之后就不知道还剩多久了。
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
	// 首次登录拉一次用户名显示「已连接 @xxx」；刷新令牌时复用已有用户名，省一次 /users/me 请求。
	if fallback != nil && fallback.Username != nil && *fallback.Username != "" {
		a.Username = fallback.Username
	} else if u := traktMe(ctx, access); u != "" {
		a.Username = &u
	}
	return a
}

func traktMe(ctx context.Context, access string) string {
	if access == "" {
		return ""
	}
	b, code, err := httpx.GetJSON(ctx, httpx.Client(), TraktAPI+"/users/me", toHeader(traktAPIHeaders(access)))
	if err != nil || code != 200 {
		return ""
	}
	var j map[string]any
	if json.Unmarshal(b, &j) != nil {
		return ""
	}
	return jstr(j, "username")
}


// TraktCalendar 放送表。
//
// ★ onlyMine=false 走 `/calendars/all`,那是**全站火喉** —— 必须截断,
// 否则一次拉回来几千条,前端画到卡死。
func TraktCalendar(ctx context.Context, a *Account, startOffsetDays, days int64, onlyMine bool) []CalendarEntry {
	out := []CalendarEntry{}
	valid := TraktEnsureValid(ctx, a)
	if valid == nil {
		return out
	}
	const allCap = 200
	scope := "all"
	if onlyMine {
		scope = "my"
	}
	u := fmt.Sprintf("%s/calendars/%s/shows/%s/%d", TraktAPI, scope, DateStrDaysAgo(startOffsetDays), days)
	b, code, err := httpx.GetJSON(ctx, httpx.Client(), u, toHeader(traktAPIHeaders(valid.AccessToken)))
	if err == nil && code == 401 {
		if fresh := TraktForceRefresh(ctx, valid); fresh != nil {
			b, code, err = httpx.GetJSON(ctx, httpx.Client(), u, toHeader(traktAPIHeaders(fresh.AccessToken)))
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
		if !onlyMine && len(out) >= allCap {
			break
		}
		show, _ := raw["show"].(map[string]any)
		if show == nil {
			continue
		}
		title := jstr(show, "title")
		if title == "" {
			title = "未知剧集"
		}
		e := CalendarEntry{Title: title, Source: "trakt"}
		if ids, _ := show["ids"].(map[string]any); ids != nil {
			if v, ok := ids["tmdb"].(float64); ok {
				id := int64(v)
				e.TMDBID = &id
			}
		}
		if ad := jstr(raw, "first_aired"); ad != "" {
			e.AirDate = &ad
		}
		// 副标题 = SxxExx · 集名。两截各自可能没有,拼出来是空就不给。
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

// ---------- 小工具 ----------

func jstr(m map[string]any, k string) string {
	if v, ok := m[k].(string); ok {
		return v
	}
	return ""
}

func jint(m map[string]any, k string, def int64) int64 {
	if v, ok := m[k].(float64); ok {
		return int64(v)
	}
	return def
}

func toHeader(m map[string]string) http.Header {
	h := http.Header{}
	for k, v := range m {
		h.Set(k, v)
	}
	return h
}

// readAll 读响应体,**封顶 4MB**。代理不该回大响应,回了就是出事了 ——
// 不封顶的话一个坏掉的上游能把内存吃干。
func readAll(resp *http.Response) ([]byte, error) {
	return io.ReadAll(io.LimitReader(resp.Body, 4<<20))
}
