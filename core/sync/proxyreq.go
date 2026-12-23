package sync

// Trakt / Bangumi 代发(SPEC 17.3 18.2,D365)。
//
// 账号连接与 token 刷新留在宿主(用户只登一次),同步插件借宿主的 token 发请求。
// ☠ **插件拿不到 token**:这是 D11 在第三方账号上的同一条底线 ——
//   token 交出去等于把用户的 Trakt / Bangumi 账号交出去,而那件事出事时
//   看起来像是上游被盗,查不到是我们放的口。

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"path"
	"strings"
	"unicode"

	"linplayer/core/bus"
	"linplayer/core/httpx"
)

var (
	traktAllowedPrefixes   = []string{"/users/", "/scrobble/", "/sync/", "/calendars/", "/shows/", "/movies/", "/search/"}
	bangumiAllowedExact    = []string{"/v0/me", "/calendar"}
	bangumiAllowedPrefixes = []string{"/v0/users/", "/v0/subjects/", "/v0/episodes/"}
)

func hasUnsafeProxyChars(s string) bool {
	for _, r := range s {
		if r < 0x20 || r == 0x7f || unicode.IsSpace(r) || r == '\\' {
			return true
		}
	}
	return false
}

func hasDotDotSegment(p string) bool {
	for _, seg := range strings.Split(p, "/") {
		if seg == ".." {
			return true
		}
	}
	return false
}

func isAllowedProxyPath(service, cleaned string) bool {
	switch service {
	case "trakt", "ducklog":
		for _, pref := range traktAllowedPrefixes {
			if strings.HasPrefix(cleaned, pref) {
				return true
			}
		}
	case "bangumi":
		for _, ex := range bangumiAllowedExact {
			if cleaned == ex {
				return true
			}
		}
		for _, pref := range bangumiAllowedPrefixes {
			if strings.HasPrefix(cleaned, pref) {
				return true
			}
		}
	}
	return false
}

// sanitizeProxyPath 严格校验并归一化代发请求相对路径（S-11）：
// 拦截绝对 URL、协议相对路径 //、路径穿越 ..、反斜杠、控制字符、空白字符以及白名单外路径。
func sanitizeProxyPath(service, rawPath string) (string, error) {
	if rawPath == "" {
		return "", bus.NewErr(bus.EInvalid, "path 不能为空")
	}
	if hasUnsafeProxyChars(rawPath) {
		return "", bus.NewErr(bus.EInvalid, "path 含有非法字符(控制字符、空白或反斜杠)")
	}
	if strings.Contains(rawPath, "://") || strings.HasPrefix(rawPath, "//") {
		return "", bus.NewErr(bus.EInvalid, "path 只能是相对路径(带 token 的请求不许发去任意地址)")
	}
	if strings.ContainsRune(rawPath, '#') {
		return "", bus.NewErr(bus.EInvalid, "path 不允许包含 fragment (#)")
	}
	p := rawPath
	if !strings.HasPrefix(p, "/") {
		p = "/" + p
	}
	if strings.HasPrefix(p, "//") {
		return "", bus.NewErr(bus.EInvalid, "path 只能是相对路径(不允许 // 前缀)")
	}
	u, err := url.ParseRequestURI(p)
	if err != nil || u.Scheme != "" || u.Host != "" || u.Opaque != "" || u.User != nil || u.Fragment != "" {
		return "", bus.NewErr(bus.EInvalid, "path 格式非法")
	}
	if hasDotDotSegment(u.Path) || (u.RawPath != "" && hasDotDotSegment(u.RawPath)) {
		return "", bus.NewErr(bus.EInvalid, "path 不允许包含 .. 路径段")
	}
	// 最多两轮解码检查，拦截 %2e%2e / %252e%252e / %5c / 控制字符与 // 前缀绕过。
	decoded := u.Path
	for i := 0; i < 2; i++ {
		next, err := url.PathUnescape(decoded)
		if err != nil {
			return "", bus.NewErr(bus.EInvalid, "path 百分号编码非法")
		}
		if hasUnsafeProxyChars(next) || strings.Contains(next, "://") || strings.HasPrefix(next, "//") || hasDotDotSegment(next) {
			return "", bus.NewErr(bus.EInvalid, "path 含有非法编码或路径穿越")
		}
		if next == decoded {
			break
		}
		decoded = next
	}
	cleaned := path.Clean("/" + u.Path)
	if strings.HasSuffix(u.Path, "/") && cleaned != "/" {
		cleaned += "/"
	}
	if !isAllowedProxyPath(service, cleaned) {
		return "", bus.NewErr(bus.EInvalid, "%s 代理路径不在白名单内: %s", service, cleaned)
	}
	if u.RawQuery != "" {
		return cleaned + "?" + u.RawQuery, nil
	}
	return cleaned, nil
}

// ProxyRequest 用宿主的 token 发一条请求,把响应原样交回。
//
// path 只接白名单内的**相对路径**:给绝对地址或穿越路径的话插件可以让我们带着
// Authorization 头去打任意站点或非授权端点,那是一个凭据外泄的口子。
func ProxyRequest(ctx context.Context, service, method, rawPath string, body any) (any, error) {
	base, hdr, acc, err := serviceAuth(ctx, service)
	if err != nil {
		return nil, err
	}
	p, err := sanitizeProxyPath(service, rawPath)
	if err != nil {
		return nil, err
	}

	m := strings.ToUpper(strings.TrimSpace(method))
	switch m {
	case "GET", "POST", "PUT", "PATCH", "DELETE":
	default:
		return nil, bus.NewErr(bus.EInvalid, "不支持的方法 %s", method)
	}

	baseURL, err := url.Parse(base)
	if err != nil || baseURL.Scheme == "" || baseURL.Host == "" {
		return nil, bus.NewErr(bus.EInvalid, "代理上游基址非法")
	}

	// ★ Bangumi v0 读收藏接口是 GET /v0/users/{username}/collections，不支持字面量 `-`（传 `-` 会 404）；
	//   自动把插件传来的 `-` 展开成当前账号的 UserID，避免插件自己维护用户标识。
	needsBangumiUserKey := service == "bangumi" && m == "GET" && strings.HasPrefix(p, "/v0/users/-/collections")
	expandBangumiUserKey := func(a *Account) {
		if !needsBangumiUserKey {
			return
		}
		if ukey := bangumiUserKey(ctx, a); ukey != "" {
			p = "/v0/users/" + url.PathEscape(ukey) + strings.TrimPrefix(p, "/v0/users/-")
			needsBangumiUserKey = false
		}
	}
	expandBangumiUserKey(acc)

	var bodyBytes []byte
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "body 序列化失败: %v", err)
		}
		bodyBytes = b
		hdr.Set("Content-Type", "application/json")
	}

	doOnce := func(h http.Header) (int, []byte, error) {
		ref, err := url.Parse(p)
		if err != nil {
			return 0, nil, bus.NewErr(bus.EInvalid, "path 格式非法: %v", err)
		}
		target := baseURL.ResolveReference(ref)
		if target.Scheme != baseURL.Scheme || target.Host != baseURL.Host {
			return 0, nil, bus.NewErr(bus.EInvalid, "请求目标越界，已拒绝")
		}
		var rd io.Reader
		if bodyBytes != nil {
			rd = bytes.NewReader(bodyBytes)
		}
		req, err := http.NewRequestWithContext(ctx, m, target.String(), rd)
		if err != nil {
			return 0, nil, bus.NewErr(bus.EInvalid, "%v", err)
		}
		req.Header = h.Clone()
		resp, err := httpx.Client().Do(req)
		if err != nil {
			return 0, nil, &bus.Err{Code: bus.ENetwork, Msg: err.Error(), Retryable: true}
		}
		defer resp.Body.Close()
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
		return resp.StatusCode, raw, nil
	}

	status, raw, err := doOnce(hdr)
	if err != nil {
		return nil, err
	}
	// 令牌可能在服务端提前失效或因时钟偏差被拒：遇 401 时强制刷新并重试一次。
	if status == 401 && acc != nil {
		var fresh *Account
		switch service {
		case "trakt":
			fresh = TraktForceRefresh(ctx, acc)
		case "bangumi":
			fresh = BangumiForceRefresh(ctx, acc)
		case "ducklog":
			fresh = DucklogForceRefresh(ctx, acc)
		}
		if fresh != nil {
			hdr.Set("Authorization", "Bearer "+fresh.AccessToken)
			// 若初次 bangumiUserKey 失败仍保留 `/-/`，刷新后再重新获取真实 userKey 替换，杜绝重试必 404。
			expandBangumiUserKey(fresh)
			status, raw, err = doOnce(hdr)
			if err != nil {
				return nil, err
			}
		}
	}

	if status >= 400 {
		// 上游说了话就原样带回去:插件要按 409 / 404 分支走,笼统的「失败」它分不出来
		return nil, &bus.Err{
			Code:      bus.EUpstream,
			Msg:       fmt.Sprintf("%s 返回 HTTP %d", service, status),
			Detail:    truncate(string(raw), 512),
			Retryable: status == 429 || status >= 500,
		}
	}
	if len(bytes.TrimSpace(raw)) == 0 {
		return map[string]any{"status": status}, nil
	}
	var out any
	if json.Unmarshal(raw, &out) != nil {
		return string(raw), nil
	}
	return out, nil
}

// serviceAuth 取这个服务的基址、**带 token 的请求头**以及有效账号。
// 头只在这个函数里造,不往外返回 token 本身。
func serviceAuth(ctx context.Context, service string) (string, http.Header, *Account, error) {
	a := Load(service)
	if a == nil {
		return "", nil, nil, bus.NewErr(bus.EAuth, "还没有连接 %s", service)
	}
	switch service {
	case "trakt":
		v := TraktEnsureValid(ctx, a)
		if v == nil {
			return "", nil, nil, bus.NewErr(bus.EAuth, "Trakt 登录已过期,请重新连接")
		}
		return TraktAPI, http.Header{
			"Authorization":     {"Bearer " + v.AccessToken},
			"trakt-api-version": {"2"},
			"trakt-api-key":     {TraktClientID()},
		}, v, nil
	case "bangumi":
		v := BangumiEnsureValid(ctx, a)
		if v == nil {
			return "", nil, nil, bus.NewErr(bus.EAuth, "Bangumi 登录已过期,请重新连接")
		}
		return BangumiAPIOfficial, http.Header{"Authorization": {"Bearer " + v.AccessToken}}, v, nil
	case "ducklog":
		v := DucklogEnsureValid(ctx, a)
		if v == nil {
			return "", nil, nil, bus.NewErr(bus.EAuth, "Ducklog 登录已过期,请重新连接")
		}
		return DucklogAPI, http.Header{
			"Authorization":     {"Bearer " + v.AccessToken},
			"trakt-api-version": {"2"},
			"trakt-api-key":     {DucklogClientID()},
		}, v, nil
	}
	return "", nil, nil, bus.NewErr(bus.EInvalid, "未知服务 %s", service)
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "…"
}

func registerProxyRequests() {
	for _, svc := range []string{"trakt", "bangumi", "ducklog"} {
		service := svc
		bus.Register("sync."+service+"Request", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
			method, _ := a["method"].(string)
			path, _ := a["path"].(string)
			return ProxyRequest(ctx, service, method, path, a["body"])
		})
	}
}
