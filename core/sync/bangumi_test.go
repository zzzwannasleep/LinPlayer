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

// ★★ Bangumi v0 读收藏接口是 GET /v0/users/{username}/collections，不支持字面量 `-`；
// 写接口 POST /v0/users/-/collections/{id} 才用字面量 `-`。
func TestProxyRequest_Bangumi读收藏自动展开UserID(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	uid := "9527"
	if err := Save("bangumi", &Account{Service: "bangumi", AccessToken: "bgm-tok", UserID: &uid}); err != nil {
		t.Fatal(err)
	}

	var gotPaths []string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPaths = append(gotPaths, r.Method+" "+r.URL.RequestURI())
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"data":[]}`))
	}))
	defer up.Close()
	defer setBangumiBaseForTest(up.URL)()

	if _, err := ProxyRequest(context.Background(), "bangumi", "GET", "/v0/users/-/collections?subject_type=2&type=3&limit=50", nil); err != nil {
		t.Fatal(err)
	}
	if _, err := ProxyRequest(context.Background(), "bangumi", "GET", "/v0/users/-/collections/100", nil); err != nil {
		t.Fatal(err)
	}
	if _, err := ProxyRequest(context.Background(), "bangumi", "POST", "/v0/users/-/collections/100", map[string]any{"type": 3}); err != nil {
		t.Fatal(err)
	}

	want := []string{
		"GET /v0/users/9527/collections?subject_type=2&type=3&limit=50",
		"GET /v0/users/9527/collections/100",
		"POST /v0/users/-/collections/100",
	}
	if len(gotPaths) != len(want) {
		t.Fatalf("请求数不对: got=%v want=%v", gotPaths, want)
	}
	for i := range want {
		if gotPaths[i] != want[i] {
			t.Fatalf("第 %d 条路径不对: got=%q want=%q", i, gotPaths[i], want[i])
		}
	}
}

// ★ BangumiCalendar(onlyMine=true) 必须用 UserID 查在看列表，不能打 /v0/users/-/collections。
func TestBangumiCalendar_只看我追的用UserID而不是短横线(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	uid := "4242"
	acc := &Account{Service: "bangumi", AccessToken: "bgm-tok", UserID: &uid}
	if err := Save("bangumi", acc); err != nil {
		t.Fatal(err)
	}

	var gotColPath string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v0/users/4242/collections":
			gotColPath = r.URL.Path
			_, _ = w.Write([]byte(`{"data":[{"subject_id":100}]}`))
		case "/calendar":
			_, _ = w.Write([]byte(calendarFixture))
		default:
			w.WriteHeader(404)
		}
	}))
	defer srv.Close()
	defer setBangumiBaseForTest(srv.URL)()

	got := BangumiCalendar(context.Background(), acc, true)
	if gotColPath != "/v0/users/4242/collections" {
		t.Fatalf("未按 UserID 查询在看列表: %q", gotColPath)
	}
	if len(got) != 1 || got[0].BangumiID == nil || *got[0].BangumiID != 100 {
		t.Fatalf("只看我追的过滤结果不对: %+v", got)
	}
}

// ★ Bangumi OAuth 令牌并发刷新单飞 + 401 自动刷新重试一次。
func TestBangumiEnsureValid_并发刷新单飞与401重试(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	rt := "bgm-rt-1"
	uid := "9527"
	user := "nana"
	expired := NowMs() - 5_000
	acc := &Account{
		Service:      "bangumi",
		AccessToken:  "bgm-at-old",
		RefreshToken: &rt,
		ExpiresAt:    &expired,
		Username:     &user,
		UserID:       &uid,
	}
	if err := Save("bangumi", acc); err != nil {
		t.Fatal(err)
	}

	var refreshHits atomic.Int32
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/bangumi/refresh" {
			w.WriteHeader(404)
			return
		}
		n := refreshHits.Add(1)
		time.Sleep(30 * time.Millisecond)
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"access_token":  "bgm-at-new-" + string(rune('0'+n)),
			"refresh_token": "bgm-rt-2",
			"expires_in":    604800,
		})
	}))
	defer proxy.Close()
	defer setTraktProxyForTest(proxy.URL)()

	const workers = 5
	var wg sync.WaitGroup
	wg.Add(workers)
	for i := 0; i < workers; i++ {
		go func() {
			defer wg.Done()
			if got := BangumiEnsureValid(context.Background(), acc); got == nil || got.AccessToken != "bgm-at-new-1" {
				t.Errorf("并发刷新未拿到新令牌: %+v", got)
			}
		}()
	}
	wg.Wait()
	if refreshHits.Load() != 1 {
		t.Fatalf("Bangumi 并发刷新应当只打 1 次代理，实际 %d 次", refreshHits.Load())
	}

	// 再测 401 自动刷新重试一次
	var apiHits atomic.Int32
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		apiHits.Add(1)
		if r.Header.Get("Authorization") != "Bearer bgm-at-new-2" {
			w.WriteHeader(401)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	defer api.Close()
	defer setBangumiBaseForTest(api.URL)()

	out, err := ProxyRequest(context.Background(), "bangumi", "GET", "/v0/me", nil)
	if err != nil {
		t.Fatalf("Bangumi 401 自动刷新重试失败: %v", err)
	}
	m, _ := out.(map[string]any)
	if m["ok"] != true || apiHits.Load() != 2 {
		t.Fatalf("重试结果异常: out=%v hits=%d", out, apiHits.Load())
	}
}
