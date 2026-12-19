package sync

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/config"
	"linplayer/core/paths"
)

func setTraktProxyForTest(url string) func() {
	old := traktProxyOverride
	traktProxyOverride = url
	return func() { traktProxyOverride = old }
}

func setTraktAPIForTest(url string) func() {
	old := TraktAPI
	TraktAPI = url
	return func() { TraktAPI = old }
}

// ★★ Trakt access_token 有效期仅 24h 且 refresh_token 单次有效：
// 多个协程同时发现过期时，必须只刷一次，否则后到的请求会触发 invalid_grant 误报掉登录。
func TestTraktEnsureValid_并发刷新只消耗一次RefreshToken(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	rt := "old-rt"
	user := "alice"
	expired := NowMs() - 10_000
	acc := &Account{
		Service:      "trakt",
		AccessToken:  "old-at",
		RefreshToken: &rt,
		ExpiresAt:    &expired,
		Username:     &user,
	}
	if err := Save("trakt", acc); err != nil {
		t.Fatal(err)
	}

	var refreshHits atomic.Int32
	var meHits atomic.Int32
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/trakt/refresh" {
			w.WriteHeader(404)
			return
		}
		n := refreshHits.Add(1)
		time.Sleep(40 * time.Millisecond)
		if n > 1 {
			w.WriteHeader(400)
			_, _ = w.Write([]byte(`{"error":"invalid_grant"}`))
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"access_token":  "new-at",
			"refresh_token": "new-rt",
			"expires_in":    86400,
		})
	}))
	defer proxy.Close()
	defer setTraktProxyForTest(proxy.URL)()

	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/users/me" {
			meHits.Add(1)
		}
		w.WriteHeader(200)
		_, _ = w.Write([]byte(`{"username":"alice"}`))
	}))
	defer api.Close()
	defer setTraktAPIForTest(api.URL)()

	const workers = 6
	results := make([]*Account, workers)
	var wg sync.WaitGroup
	wg.Add(workers)
	for i := 0; i < workers; i++ {
		go func(idx int) {
			defer wg.Done()
			results[idx] = TraktEnsureValid(context.Background(), acc)
		}(i)
	}
	wg.Wait()

	if got := refreshHits.Load(); got != 1 {
		t.Fatalf("并发刷新应当只打 1 次 /trakt/refresh，实际 %d 次", got)
	}
	if got := meHits.Load(); got != 0 {
		t.Fatalf("已有用户名时刷新不应重复打 /users/me，实际 %d 次", got)
	}
	for i, r := range results {
		if r == nil || r.AccessToken != "new-at" || r.Username == nil || *r.Username != "alice" {
			t.Fatalf("第 %d 个协程未拿到刷新后的账号: %+v", i, r)
		}
	}
}

// ★ 上游因提前失效返回 401 时，ProxyRequest 应当强制刷新并重试一次。
func TestProxyRequest_Trakt401自动刷新重试一次(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	rt := "rt-1"
	user := "bob"
	future := NowMs() + 3600_000
	if err := Save("trakt", &Account{
		Service:      "trakt",
		AccessToken:  "stale-at",
		RefreshToken: &rt,
		ExpiresAt:    &future,
		Username:     &user,
	}); err != nil {
		t.Fatal(err)
	}

	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"access_token":  "fresh-at",
			"refresh_token": "rt-2",
			"expires_in":    86400,
		})
	}))
	defer proxy.Close()
	defer setTraktProxyForTest(proxy.URL)()

	var apiHits atomic.Int32
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		apiHits.Add(1)
		if r.Header.Get("Authorization") != "Bearer fresh-at" {
			w.WriteHeader(401)
			_, _ = w.Write([]byte(`{"error":"invalid_token"}`))
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	defer api.Close()
	defer setTraktAPIForTest(api.URL)()

	out, err := ProxyRequest(context.Background(), "trakt", "POST", "/scrobble/start", map[string]any{"progress": 10})
	if err != nil {
		t.Fatalf("401 自动刷新重试应当成功，实际失败: %v", err)
	}
	m, _ := out.(map[string]any)
	if m["ok"] != true {
		t.Fatalf("响应不对: %v", out)
	}
	if apiHits.Load() != 2 {
		t.Fatalf("应当请求上游 2 次（首包 401 + 刷新重试），实际 %d 次", apiHits.Load())
	}
}

// ★ 登出时尽力调用 /trakt/revoke 释放免费账号的社区应用名额。
func TestTraktRevoke_登出调用撤销端点(t *testing.T) {
	var gotPath, gotToken string
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		var body map[string]string
		_ = json.NewDecoder(r.Body).Decode(&body)
		gotToken = body["token"]
		w.WriteHeader(200)
	}))
	defer proxy.Close()
	defer setTraktProxyForTest(proxy.URL)()

	TraktRevoke(context.Background(), &Account{Service: "trakt", AccessToken: "tok-123"})
	if gotPath != "/trakt/revoke" || gotToken != "tok-123" {
		t.Fatalf("revoke 请求不对: path=%q token=%q", gotPath, gotToken)
	}
}

// ★ TraktPollOnce 必须正确区分 oauth-proxy 的 422（客户端参数错误）与 Trakt 的 400/404/409/410/418/429，
// 且 authorized 返回的 JSON 不得包含任何令牌。
func TestTraktPollOnce_状态码与脱敏(t *testing.T) {
	var respCode atomic.Int32
	var respBody atomic.Value
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(int(respCode.Load()))
		_, _ = w.Write([]byte(respBody.Load().(string)))
	}))
	defer proxy.Close()
	defer setTraktProxyForTest(proxy.URL)()

	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"username":"alice"}`))
	}))
	defer api.Close()
	defer setTraktAPIForTest(api.URL)()

	cases := []struct {
		code int
		body string
		want string
	}{
		{400, `{}`, "pending"},
		{422, `{"message":"缺少有效的 device_code"}`, "error"},
		{429, `{}`, "slowDown"},
		{404, `{}`, "expired"},
		{409, `{}`, "expired"},
		{410, `{}`, "expired"},
		{418, `{}`, "denied"},
	}
	for _, tc := range cases {
		respCode.Store(int32(tc.code))
		respBody.Store(tc.body)
		got := TraktPollOnce(context.Background(), "dev-123")
		if got.State != tc.want {
			t.Fatalf("HTTP %d 应映射为 %q, 实际 %q (err=%q)", tc.code, tc.want, got.State, got.Error)
		}
		if tc.code == 422 && got.Error == "" {
			t.Fatal("422 应带回具体错误消息")
		}
	}

	respCode.Store(200)
	respBody.Store(`{"access_token":"secret-at","refresh_token":"secret-rt","expires_in":86400}`)
	res := TraktPollOnce(context.Background(), "dev-123")
	if res.State != "authorized" || res.Account == nil || !res.Account.Connected || !res.Account.HasRefresh {
		t.Fatalf("200 响应异常: %+v", res)
	}
	b, err := json.Marshal(res)
	if err != nil {
		t.Fatal(err)
	}
	s := string(b)
	for _, forbidden := range []string{"secret-at", "secret-rt", "access_token", "refresh_token"} {
		if containsStr(s, forbidden) {
			t.Fatalf("TraktPollResult JSON 泄漏了敏感字段 %q: %s", forbidden, s)
		}
	}
}

func containsStr(s, sub string) bool {
	return len(s) >= len(sub) && (s == sub || indexStr(s, sub) >= 0)
}

func indexStr(s, sub string) int {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return i
		}
	}
	return -1
}
