package localserve

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/imgcache"
	"linplayer/core/paths"
)

// 一张最小的合法 PNG 头 —— 只要魔数对,Sniff 就该判成 image/png。
var pngBytes = append([]byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'}, make([]byte, 64)...)

// newTestServer 起一个真的 localserve + 一个假上游,并把缓存指到临时目录。
//
// ★ 缓存是**进程级**的(磁盘目录 + 内存表),不隔离的话测试之间会互相喂缓存,
// 表现是「单跑绿、一起跑红」或者反过来 —— 比失败更糟的那种。
func newTestServer(t *testing.T, upstream http.HandlerFunc) (*Server, *httptest.Server) {
	t.Helper()
	paths.SetRoot(t.TempDir())
	imgcache.Clear()
	t.Cleanup(imgcache.Clear)

	up := httptest.NewServer(upstream)
	t.Cleanup(up.Close)

	s, err := Start()
	if err != nil {
		t.Fatalf("起服务失败: %v", err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return s, up
}

func get(t *testing.T, s *Server, path string, withToken bool) *http.Response {
	t.Helper()
	req, err := http.NewRequest(http.MethodGet, s.BaseURL()+path, nil)
	if err != nil {
		t.Fatal(err)
	}
	if withToken {
		req.Header.Set("X-LP-Token", s.Token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("请求失败: %v", err)
	}
	t.Cleanup(func() { _ = resp.Body.Close() })
	return resp
}

// B1.7 判据一:带 token 能取图**并落缓存**。
//
// 「落缓存」不是锦上添花:没有它,每翻一次库就把服务器再打一遍
// (用户 2026-07-15 原话:「每次都要重新加载,服务器压力很大」)。
// 所以这条断言的是**第二次请求不再回源**,而不只是「第一次拿到了字节」。
func TestImgFetchesAndCaches(t *testing.T) {
	hits := 0
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		hits++
		w.Header().Set("Content-Type", "application/octet-stream") // 反代抹掉真类型是常态
		_, _ = w.Write(pngBytes)
	})
	s.Allow(up.URL, http.Header{"X-Emby-Token": {"tok"}})

	q := "/img?src=" + up.URL + "/Items/x/Images/Primary&h=480"

	r1 := get(t, s, q, true)
	if r1.StatusCode != 200 {
		t.Fatalf("第一次取图应该 200,实得 %d", r1.StatusCode)
	}
	if got := r1.Header.Get("X-LP-Cache"); got != "miss" {
		t.Fatalf("第一次应该是回源(miss),实得 %q", got)
	}
	// ★ 按魔数嗅,不信上游那个 octet-stream
	if ct := r1.Header.Get("Content-Type"); ct != "image/png" {
		t.Fatalf("Content-Type 必须按魔数嗅成 image/png,实得 %q —— 信了上游的话图不显示且不报错", ct)
	}

	r2 := get(t, s, q, true)
	if got := r2.Header.Get("X-LP-Cache"); got != "hit" {
		t.Fatalf("第二次必须命中缓存,实得 %q", got)
	}
	if hits != 1 {
		t.Fatalf("上游只该被打一次,实得 %d 次 —— 没落缓存等于每翻一次库就把服务器再打一遍", hits)
	}

	// 落到磁盘了吗(内存层清掉之后还能供图 = 真落盘了)
	imgcache.MemClear()
	ents, _ := os.ReadDir(paths.ImageCache())
	if len(ents) == 0 {
		t.Fatalf("磁盘缓存目录 %s 是空的 —— 只落内存的话重启就全没了", paths.ImageCache())
	}
	r3 := get(t, s, q, true)
	if got := r3.Header.Get("X-LP-Cache"); got != "hit" || hits != 1 {
		t.Fatalf("清掉内存层后应由磁盘层供图,实得 X-LP-Cache=%q 上游打了 %d 次", got, hits)
	}
}

// ★ 真服实测(2026-09-15):有的服按 UA 拉黑 Go-http-client,封面 / Logo / 背景全 403。
// 调用方(插件源)自己给了 UA 的,不许被盖掉。
func TestImgSendsUA(t *testing.T) {
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		ua := r.UserAgent()
		if !strings.HasPrefix(ua, "LinPlayer/") && ua != "PluginUA/1" {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		_, _ = w.Write(pngBytes)
	})
	s.Allow(up.URL, http.Header{"X-Emby-Token": {"tok"}})
	if r := get(t, s, "/img?src="+up.URL+"/Items/ua/Images/Logo", true); r.StatusCode != 200 {
		t.Fatalf("取图被上游拒了(%d)—— 没带 LinPlayer/ 的 UA", r.StatusCode)
	}

	var got string
	s2, up2 := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		got = r.UserAgent()
		_, _ = w.Write(pngBytes)
	})
	s2.Allow(up2.URL, http.Header{"User-Agent": {"PluginUA/1"}})
	get(t, s2, "/img?src="+up2.URL+"/Items/ua2/Images/Primary", true)
	if got != "PluginUA/1" {
		t.Fatalf("调用方给的 UA 被盖掉了,上游收到 %q", got)
	}
}

// B1.7 判据二:不带 token 401。
func TestImgWithoutTokenIs401(t *testing.T) {
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		t.Error("没 token 的请求不该到达上游 —— 那说明鉴权是摆设")
	})
	s.Allow(up.URL, nil)

	r := get(t, s, "/img?src="+up.URL+"/a.jpg", false)
	if r.StatusCode != http.StatusUnauthorized {
		t.Fatalf("不带 token 应该 401,实得 %d", r.StatusCode)
	}

	// 带一个错的也不行
	req, _ := http.NewRequest(http.MethodGet, s.BaseURL()+"/img?src="+up.URL+"/a.jpg", nil)
	req.Header.Set("X-LP-Token", "不是这个")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("token 不对也应该 401,实得 %d", resp.StatusCode)
	}
}

// B1.7 判据三:白名单外的 src 404。
//
// ★ 这条是**安全判据**,不是功能判据:没有它,/img 就是一个开放的 SSRF 代理 ——
// 任何能打到本机回环的东西都能借我们的进程去打内网。
func TestImgRejectsSrcOutsideAllowlist(t *testing.T) {
	reached := false
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		reached = true
		_, _ = w.Write(pngBytes)
	})
	// 故意**不**调 Allow

	for _, bad := range []string{
		up.URL + "/a.jpg",             // 没登记过的 http 源
		"http://127.0.0.1:1/internal", // 内网直连
		"file:///C:/Windows/win.ini",  // 非 http scheme
		"gopher://127.0.0.1:11211/_x", // 经典 SSRF 跳板
		"/Items/x/Images/Primary",     // 相对路径(没有 host)
		"",                            // 空
	} {
		r := get(t, s, "/img?src="+bad, true)
		if r.StatusCode != http.StatusNotFound {
			t.Fatalf("src=%q 不在白名单,应该 404,实得 %d", bad, r.StatusCode)
		}
	}
	if reached {
		t.Fatal("白名单外的 src 竟然打到了上游 —— 这就是一个开放的 SSRF 代理")
	}

	// 登记之后才放行
	s.Allow(up.URL, nil)
	if r := get(t, s, "/img?src="+up.URL+"/a.jpg", true); r.StatusCode != 200 {
		t.Fatalf("登记后应该放行,实得 %d", r.StatusCode)
	}
	// ★ 撤销之后必须立刻失效 —— 删了账号但白名单还留着,那个 origin 就成了永久出口
	s.Revoke(up.URL)
	if r := get(t, s, "/img?src="+up.URL+"/a.jpg", true); r.StatusCode != http.StatusNotFound {
		t.Fatalf("撤销后应该 404,实得 %d", r.StatusCode)
	}
}

// 白名单按 origin 存,不按完整 URL —— 按 URL 存等于没有白名单。
// 同一台服务器的另一条路径要放行,另一台服务器不能因为路径像就放行。
func TestAllowlistIsPerOrigin(t *testing.T) {
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write(pngBytes)
	})
	s.Allow(up.URL+"/Items/1/Images/Primary", nil) // 登记时给了完整 URL

	if r := get(t, s, "/img?src="+up.URL+"/Items/2/Images/Backdrop", true); r.StatusCode != 200 {
		t.Fatalf("同一 origin 的另一条路径应该放行,实得 %d —— 按完整 URL 存等于没有白名单", r.StatusCode)
	}
	if r := get(t, s, "/img?src=http://192.0.2.1/Items/1/Images/Primary", true); r.StatusCode != http.StatusNotFound {
		t.Fatalf("另一台服务器不能因为路径像就放行,实得 %d", r.StatusCode)
	}
}

// 尺寸参数只放行纯数字,并且拼成上游认得的键。
func TestWithSizeOnlyAcceptsDigits(t *testing.T) {
	u, err := withSize("http://h/img", "480", "270")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(u, "maxWidth=480") || !strings.Contains(u, "maxHeight=270") {
		t.Fatalf("w/h 要拼成 maxWidth/maxHeight,实得 %s", u)
	}
	u, _ = withSize("http://h/img", "480&evil=1", "abc")
	if strings.Contains(u, "evil") || strings.Contains(u, "abc") {
		t.Fatalf("非纯数字的尺寸参数必须丢掉,实得 %s", u)
	}
}

// 缓存键必须区分尺寸:同一张图要了 480 高又要 1080 高,是两份字节。
// 不区分的话小图会被当成大图供出去,表现是「详情页大图糊」。
func TestCacheKeyIncludesSize(t *testing.T) {
	hits := 0
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		hits++
		_, _ = w.Write(pngBytes)
	})
	s.ReplaceAllowlist(func(add func(string, http.Header)) { add(up.URL, nil) }) // 账号表那条路 = Emby 服务器
	get(t, s, "/img?src="+up.URL+"/a.jpg&h=480", true)
	get(t, s, "/img?src="+up.URL+"/a.jpg&h=1080", true)
	if hits != 2 {
		t.Fatalf("不同尺寸是两份缓存,上游该被打 2 次,实得 %d", hits)
	}
}

// 数据源 / 排行榜的图床不是 Emby:query 原样回源,拼 maxHeight 会弄坏签名地址。
func TestRawOriginKeepsQuery(t *testing.T) {
	var got string
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		got = r.URL.RawQuery
		_, _ = w.Write(pngBytes)
	})
	s.Allow(up.URL, nil)
	get(t, s, "/img?src="+url.QueryEscape(up.URL+"/a.jpg?sign=x1")+"&h=480", true)
	if got != "sign=x1" {
		t.Fatalf("第三方图床的地址要原样回源,上游收到 query=%q", got)
	}
}

// 缓存目录必须走 paths 这个唯一出口(SPEC §10.1)——
// 别的包自己拼路径的话,「绿色包单一数据根」那条就守不住了。
func TestCacheDirGoesThroughPaths(t *testing.T) {
	paths.SetRoot(t.TempDir())
	want := filepath.Join(paths.Root(), "cache", "img")
	if got := imgcache.Dir(); got != want {
		t.Fatalf("缓存目录应为 %s,实得 %s", want, got)
	}
}

// 白名单**登记时**就只收 http/https。
//
// ★ 这条单拎出来测,是因为上面那条「白名单外的 src 404」**盖不到它** ——
// 那个用例里名单本来就是空的,`file://` 被空名单挡下,scheme 检查有没有都一样红/绿。
// 一条永远不会红的断言不算断言。真正要挡的是「登记环节被喂了一个非 http 的来源」
// (插件 manifest 里声明的源、配置里迁移过来的旧值),让它连进名单的机会都没有。
func TestAllowRejectsNonHTTPScheme(t *testing.T) {
	paths.SetRoot(t.TempDir())
	s, err := Start()
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	for _, bad := range []string{
		"file:///C:/Windows",
		"gopher://127.0.0.1:11211",
		"ftp://127.0.0.1",
		"lpimg://localhost",
	} {
		s.Allow(bad, nil)
		if _, ok := s.lookup(bad); ok {
			t.Fatalf("%q 不该进得了白名单", bad)
		}
	}
	// 对照组:http/https 要进得去,否则这条测试可能只是「Allow 整个坏掉了」
	s.Allow("https://example.invalid:8096", nil)
	if _, ok := s.lookup("https://example.invalid:8096/Items/1/Images/Primary"); !ok {
		t.Fatal("https 来源必须能登记 —— 不然这条测试证明不了任何事")
	}
}

func TestImgSingleflightDeduplicatesConcurrentUpstream(t *testing.T) {
	var hits atomic.Int32
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		time.Sleep(60 * time.Millisecond)
		_, _ = w.Write(pngBytes)
	})
	s.MinFetchInterval = 0
	s.Allow(up.URL, nil)

	const n = 5
	var wg sync.WaitGroup
	errs := make(chan int, n)
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			r := get(t, s, "/img?src="+up.URL+"/Items/same/Images/Primary", true)
			errs <- r.StatusCode
		}()
	}
	wg.Wait()
	close(errs)
	for code := range errs {
		if code != 200 {
			t.Fatalf("并发同键请求都应返回 200,实得 %d", code)
		}
	}
	if got := hits.Load(); got != 1 {
		t.Fatalf("并发同键请求应 singleflight 合并为 1 次上游回源,实得 %d 次", got)
	}
}

func TestImgPropagates404InsteadOf502(t *testing.T) {
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		http.NotFound(w, r)
	})
	s.MinFetchInterval = 0
	s.Allow(up.URL, nil)

	r := get(t, s, "/img?src="+up.URL+"/Items/missing/Images/Logo", true)
	if r.StatusCode != http.StatusNotFound {
		t.Fatalf("上游 404 必须透传为 404 防止前端连重试 3 次,实得 %d", r.StatusCode)
	}
}

func TestImg429SetsOriginCooldownAndPreservesCacheHits(t *testing.T) {
	var hits atomic.Int32
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		if strings.Contains(r.URL.Path, "cached") {
			_, _ = w.Write(pngBytes)
			return
		}
		w.Header().Set("Retry-After", "8")
		w.WriteHeader(http.StatusTooManyRequests)
	})
	s.MinFetchInterval = 0
	s.Allow(up.URL, nil)

	// 先预热一张缓存图
	if r := get(t, s, "/img?src="+up.URL+"/Items/cached/Images/Primary", true); r.StatusCode != 200 {
		t.Fatalf("预热缓存图应 200,实得 %d", r.StatusCode)
	}
	if hits.Load() != 1 {
		t.Fatalf("预热应命中上游 1 次,实得 %d", hits.Load())
	}

	// 第一次未缓存图撞 429 -> 透传 429 + Retry-After,并登记冷却
	r1 := get(t, s, "/img?src="+up.URL+"/Items/a/Images/Primary", true)
	if r1.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("上游 429 应透传 429,实得 %d", r1.StatusCode)
	}
	if r1.Header.Get("Retry-After") == "" {
		t.Fatal("429 响应必须携带 Retry-After")
	}
	if hits.Load() != 2 {
		t.Fatalf("此时上游应为 2 次,实得 %d", hits.Load())
	}

	// 冷却期内另一张未缓存图应直接熔断,绝不再打上游
	r2 := get(t, s, "/img?src="+up.URL+"/Items/b/Images/Primary", true)
	if r2.StatusCode != http.StatusTooManyRequests {
		t.Fatalf("冷却期内未缓存图应直接返回 429,实得 %d", r2.StatusCode)
	}
	if hits.Load() != 2 {
		t.Fatalf("冷却期内不应继续打上游,实得 %d 次", hits.Load())
	}

	// 冷却期内已缓存的图照样 200 命中直出
	r3 := get(t, s, "/img?src="+up.URL+"/Items/cached/Images/Primary", true)
	if r3.StatusCode != 200 || r3.Header.Get("X-LP-Cache") != "hit" {
		t.Fatalf("冷却期内缓存命中必须不受影响,实得 status=%d cache=%q", r3.StatusCode, r3.Header.Get("X-LP-Cache"))
	}
}

func TestImgPerOriginPacingLimitsBurstRate(t *testing.T) {
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write(pngBytes)
	})
	s.MinFetchInterval = 40 * time.Millisecond
	s.Allow(up.URL, nil)

	start := time.Now()
	var wg sync.WaitGroup
	for i := 0; i < 4; i++ {
		wg.Add(1)
		path := "/img?src=" + up.URL + "/Items/p" + string(rune('0'+i)) + "/Images/Primary"
		go func(p string) {
			defer wg.Done()
			r := get(t, s, p, true)
			if r.StatusCode != 200 {
				t.Errorf("节流请求 %s 应 200,实得 %d", p, r.StatusCode)
			}
		}(path)
	}
	wg.Wait()
	elapsed := time.Since(start)
	// 4 张图至少隔 3 个 interval = 120ms(留 20ms 时钟抖动余量)
	if elapsed < 100*time.Millisecond {
		t.Fatalf("4 张未缓存图并发回源未触发单源节流,仅耗时 %v", elapsed)
	}
}

func TestImgReusesCacheAcrossAccountLines(t *testing.T) {
	var hits atomic.Int32
	s, up1 := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		_, _ = w.Write(pngBytes)
	})
	up2 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		_, _ = w.Write(pngBytes)
	}))
	t.Cleanup(up2.Close)

	s.ReplaceAllowlist(func(add func(string, http.Header)) {
		add(up1.URL, nil)
		add(up2.URL, nil)
	})
	s.SetOriginAliases(map[string]string{up2.URL: up1.URL})

	r1 := get(t, s, "/img?src="+up1.URL+"/Items/42/Images/Primary&h=330", true)
	if r1.StatusCode != 200 || r1.Header.Get("X-LP-Cache") != "miss" {
		t.Fatalf("主线首次取图应 200 miss, 实得 %d %q", r1.StatusCode, r1.Header.Get("X-LP-Cache"))
	}
	// 切到备用线路访问同一条目封面，必须直接命中主线落盘缓存，不再打备用线路上游
	r2 := get(t, s, "/img?src="+up2.URL+"/Items/42/Images/Primary&h=330", true)
	if r2.StatusCode != 200 || r2.Header.Get("X-LP-Cache") != "hit" {
		t.Fatalf("切线后应命中规范键缓存, 实得 %d %q", r2.StatusCode, r2.Header.Get("X-LP-Cache"))
	}
	if hits.Load() != 1 {
		t.Fatalf("切线复用后上游应仅被打 1 次, 实得 %d", hits.Load())
	}
}

func TestImgReusesHigherRungDownwardAndCacheOnlyProbe(t *testing.T) {
	var hits atomic.Int32
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		_, _ = w.Write(pngBytes)
	})
	s.ReplaceAllowlist(func(add func(string, http.Header)) { add(up.URL, nil) })

	// cache_only=1 未命中时立刻 204，不回源
	rProbeMiss := get(t, s, "/img?src="+up.URL+"/Items/99/Images/Primary&h=330&cache_only=1", true)
	if rProbeMiss.StatusCode != http.StatusNoContent {
		t.Fatalf("cache_only 未命中应回 204, 实得 %d", rProbeMiss.StatusCode)
	}
	if hits.Load() != 0 {
		t.Fatalf("cache_only 未命中不应回源, 实得 %d", hits.Load())
	}

	// 先拉取 600px 高清详情海报
	r600 := get(t, s, "/img?src="+up.URL+"/Items/99/Images/Primary&h=600", true)
	if r600.StatusCode != 200 || hits.Load() != 1 {
		t.Fatalf("600px 首拉应 200 且 hits=1, 实得 %d hits=%d", r600.StatusCode, hits.Load())
	}

	// 再请求 330px 列表卡片（含 cache_only=1 探针）：直接向下复用 600px 缓存，不回源
	r330 := get(t, s, "/img?src="+up.URL+"/Items/99/Images/Primary&h=330&cache_only=1", true)
	if r330.StatusCode != 200 || r330.Header.Get("X-LP-Cache") != "hit" {
		t.Fatalf("330px 应直接复用 600px 缓存, 实得 %d %q", r330.StatusCode, r330.Header.Get("X-LP-Cache"))
	}
	if hits.Load() != 1 {
		t.Fatalf("向下复用高档位缓存后上游仍应为 1 次, 实得 %d", hits.Load())
	}
}

func TestAllowlistPrefixSeparatesSharedProxyTokens(t *testing.T) {
	var mu sync.Mutex
	seen := map[string]string{}
	s, up := newTestServer(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		seen[r.URL.Path] = r.Header.Get("X-Emby-Token")
		mu.Unlock()
		_, _ = w.Write(pngBytes)
	})
	s.ReplaceAllowlist(func(add func(string, http.Header)) {
		add(up.URL+"/https://a.example", http.Header{"X-Emby-Token": {"tok-a"}})
		add(up.URL+"/https://b.example", http.Header{"X-Emby-Token": {"tok-b"}})
	})

	rA := get(t, s, "/img?src="+up.URL+"/https://a.example/Items/1/Images/Primary", true)
	rB := get(t, s, "/img?src="+up.URL+"/https://b.example/Items/2/Images/Primary", true)
	if rA.StatusCode != 200 || rB.StatusCode != 200 {
		t.Fatalf("期望两次 200, 实得 A=%d B=%d", rA.StatusCode, rB.StatusCode)
	}
	if seen["/https://a.example/Items/1/Images/Primary"] != "tok-a" {
		t.Fatalf("账号 A 应带 tok-a, 实得 %q", seen["/https://a.example/Items/1/Images/Primary"])
	}
	if seen["/https://b.example/Items/2/Images/Primary"] != "tok-b" {
		t.Fatalf("账号 B 应带 tok-b, 实得 %q", seen["/https://b.example/Items/2/Images/Primary"])
	}
}
