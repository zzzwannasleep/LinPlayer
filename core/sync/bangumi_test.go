package sync

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/bus"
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

// ★ 初次 bangumiUserKey 失败保留了 `/-/` 时，401 刷新重试前必须重新获取真实 userKey 替换。
func TestProxyRequest_Bangumi401重试重新展开UserID(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	rt := "bgm-rt-stale"
	future := NowMs() + 3600_000
	if err := Save("bangumi", &Account{
		Service:      "bangumi",
		AccessToken:  "bgm-at-stale",
		RefreshToken: &rt,
		ExpiresAt:    &future,
	}); err != nil {
		t.Fatal(err)
	}

	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"access_token":  "bgm-at-fresh",
			"refresh_token": "bgm-rt-fresh",
			"expires_in":    604800,
		})
	}))
	defer proxy.Close()
	defer setTraktProxyForTest(proxy.URL)()

	var colPaths []string
	var mu sync.Mutex
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		auth := r.Header.Get("Authorization")
		if r.URL.Path == "/v0/me" {
			if auth != "Bearer bgm-at-fresh" {
				w.WriteHeader(401)
				return
			}
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"id":7788,"nickname":"mio"}`))
			return
		}
		mu.Lock()
		colPaths = append(colPaths, r.URL.Path)
		mu.Unlock()
		if auth != "Bearer bgm-at-fresh" {
			w.WriteHeader(401)
			return
		}
		if r.URL.Path == "/v0/users/-/collections" {
			w.WriteHeader(404)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"data":[{"subject_id":100}]}`))
	}))
	defer api.Close()
	defer setBangumiBaseForTest(api.URL)()

	out, err := ProxyRequest(context.Background(), "bangumi", "GET", "/v0/users/-/collections?subject_type=2&type=3", nil)
	if err != nil {
		t.Fatalf("401 刷新重试后应重新展开 userKey 并成功，实际失败: %v", err)
	}
	if len(colPaths) != 2 || colPaths[0] != "/v0/users/-/collections" || colPaths[1] != "/v0/users/7788/collections" {
		t.Fatalf("重试路径异常: %v", colPaths)
	}
	if out == nil {
		t.Fatal("响应不应为 nil")
	}
}

// ★ S-8：bangumiUserKey 并发场景下不得用旧账号对象覆盖刚刚刷新的新 Token。
func TestBangumiUserKey_不覆盖并发刷新的新Token(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	rt := "rt-old"
	stale := &Account{
		Service:      "bangumi",
		AccessToken:  "at-old",
		RefreshToken: &rt,
	}
	if err := Save("bangumi", stale); err != nil {
		t.Fatal(err)
	}

	profileEntered := make(chan struct{})
	releaseProfile := make(chan struct{})
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(profileEntered)
		<-releaseProfile
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"id":3344,"nickname":"yuki"}`))
	}))
	defer api.Close()
	defer setBangumiBaseForTest(api.URL)()

	done := make(chan string, 1)
	go func() {
		done <- bangumiUserKey(context.Background(), stale)
	}()

	<-profileEntered
	// 模拟另一协程已完成令牌刷新并落盘新 Token
	newRT := "rt-new"
	if err := Save("bangumi", &Account{
		Service:      "bangumi",
		AccessToken:  "at-new",
		RefreshToken: &newRT,
	}); err != nil {
		t.Fatal(err)
	}
	close(releaseProfile)

	if uid := <-done; uid != "3344" {
		t.Fatalf("应返回查到的 uid 3344, 实际 %q", uid)
	}
	got := Load("bangumi")
	if got == nil || got.AccessToken != "at-new" || got.RefreshToken == nil || *got.RefreshToken != "rt-new" {
		t.Fatalf("bangumiUserKey 覆盖了新 Token: %+v", got)
	}
}

// ★ M-2：BangumiCalendarWithErr(onlyMine=true) 分页拉取并在上游错误时透传错误。
func TestBangumiCalendarWithErr_分页与错误透传(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	uid := "4242"
	acc := &Account{Service: "bangumi", AccessToken: "bgm-tok", UserID: &uid}
	if err := Save("bangumi", acc); err != nil {
		t.Fatal(err)
	}

	var offsets []string
	var failMode atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v0/users/4242/collections":
			switch failMode.Load() {
			case 401:
				w.WriteHeader(401)
				return
			case 500:
				w.WriteHeader(500)
				return
			}
			off := r.URL.Query().Get("offset")
			offsets = append(offsets, off)
			switch off {
			case "0":
				var items []string
				for i := 1; i <= 50; i++ {
					items = append(items, fmt.Sprintf(`{"subject_id":%d}`, i))
				}
				_, _ = w.Write([]byte(`{"total":51,"data":[` + strings.Join(items, ",") + `]}`))
			case "50":
				_, _ = w.Write([]byte(`{"total":51,"data":[{"subject_id":100}]}`))
			default:
				_, _ = w.Write([]byte(`{"total":51,"data":[]}`))
			}
		case "/calendar":
			_, _ = w.Write([]byte(calendarFixture))
		default:
			w.WriteHeader(404)
		}
	}))
	defer srv.Close()
	defer setBangumiBaseForTest(srv.URL)()

	got, err := BangumiCalendarWithErr(context.Background(), acc, true)
	if err != nil {
		t.Fatalf("分页拉取失败: %v", err)
	}
	if len(offsets) != 2 || offsets[0] != "0" || offsets[1] != "50" {
		t.Fatalf("应拉取 offset=0 和 offset=50 两页, 实际 %v", offsets)
	}
	if len(got) != 1 || got[0].BangumiID == nil || *got[0].BangumiID != 100 {
		t.Fatalf("第 2 页的 subject_id=100 应被匹配到, 实际 %+v", got)
	}

	failMode.Store(401)
	if _, err := BangumiCalendarWithErr(context.Background(), acc, true); err == nil {
		t.Fatal("上游 401 应向上透传错误")
	} else if be, ok := err.(*bus.Err); !ok || be.Code != bus.EAuth {
		t.Fatalf("401 应返回 E_AUTH, 实际 %v", err)
	}

	failMode.Store(500)
	if _, err := BangumiCalendarWithErr(context.Background(), acc, true); err == nil {
		t.Fatal("上游 500 应向上透传错误")
	} else if be, ok := err.(*bus.Err); !ok || be.Code != bus.EUpstream {
		t.Fatalf("500 应返回 E_UPSTREAM, 实际 %v", err)
	}
}

// ★ M-3：broadcastIndex 失败后冷却 5 分钟即可重试成功，不再永久锁死。
func TestBroadcastIndex_失败冷却后可重试(t *testing.T) {
	paths.SetRoot(t.TempDir())
	oldURL, oldNow := bcastDataURL, bcastNow
	oldLoaded, oldRetry, oldIdx := bcastLoaded, bcastRetryAfter, bcastIdx
	defer func() {
		bcastMu.Lock()
		bcastDataURL, bcastNow = oldURL, oldNow
		bcastLoaded, bcastRetryAfter, bcastIdx = oldLoaded, oldRetry, oldIdx
		bcastMu.Unlock()
	}()

	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if hits.Add(1) == 1 {
			w.WriteHeader(500)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"items":[{"broadcast":"R/2026-07-06T14:30:00.000Z/P7D","sites":[{"site":"bangumi","id":"100"}]}]}`))
	}))
	defer srv.Close()

	baseTime := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
	curTime := baseTime
	bcastMu.Lock()
	bcastDataURL = srv.URL
	bcastNow = func() time.Time { return curTime }
	bcastLoaded = false
	bcastRetryAfter = time.Time{}
	bcastIdx = nil
	bcastMu.Unlock()

	if idx := broadcastIndex(context.Background()); len(idx) != 0 {
		t.Fatalf("首次 500 应返回空索引, 实际 %v", idx)
	}
	// 冷却期内不应再次请求上游
	curTime = baseTime.Add(2 * time.Minute)
	_ = broadcastIndex(context.Background())
	if hits.Load() != 1 {
		t.Fatalf("冷却期内不应重试上游, 实际命中 %d 次", hits.Load())
	}
	// 超过 5 分钟冷却后应重试并成功
	curTime = baseTime.Add(6 * time.Minute)
	idx := broadcastIndex(context.Background())
	if got := idx["100"]; got != "2026-07-06T14:30:00.000Z" {
		t.Fatalf("冷却后重试应拿到放送时刻, 实际 %q (hits=%d)", got, hits.Load())
	}
	if _, err := strconv.Atoi("100"); err != nil {
		t.Fatal(err)
	}
}
