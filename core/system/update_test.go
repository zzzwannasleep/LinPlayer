package system

// 更新检查的测试。覆盖版本全偏序、版本守卫、ETag/TTL 缓存与快照复用、
// 非客户端 Release 过滤与翻页、代理校验与自动 fallback、精确资产匹配。

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/config"
	"linplayer/core/httpx"
	"linplayer/core/paths"
)

func resetUpdateTestState(t *testing.T) {
	t.Helper()
	InvalidateUpdateCache()
	SetVariant("")
	oldAPI := githubAPI
	oldNow := nowFn
	t.Cleanup(func() {
		githubAPI = oldAPI
		nowFn = oldNow
		InvalidateUpdateCache()
		SetVariant("")
		httpx.SetProxy("")
	})
}

func TestCompareVersions_构建号要参与比较(t *testing.T) {
	if CompareVersions("v1.2.0-build91-pre", "v1.2.0-build88-pre") <= 0 {
		t.Fatal("build91 没比 build88 新 —— 预览版渠道会永远检测不到新版本")
	}
	if CompareVersions("v1.2.0-build88-pre", "v1.2.0-build91-pre") >= 0 {
		t.Fatal("反过来也要成立")
	}
}

func TestCompareVersions_稳定版压过同号预览版(t *testing.T) {
	if CompareVersions("v1.2.0-build91", "v1.2.0-build91-pre") <= 0 {
		t.Fatal("同号同构建下稳定版应当更新")
	}
	if CompareVersions("v2.0.0-build1", "v1.9.9-build999") <= 0 {
		t.Fatal("major 必须先比")
	}
}

func TestCompareVersions_preview不算预览版(t *testing.T) {
	if CompareVersions("v1.0.0-preview-x", "v1.0.0-preview-x") != 0 {
		t.Fatal("同一个串应当判等")
	}
	if CompareVersions("v1.0.0-preview-x", "v1.0.0") != 0 {
		t.Fatal("-preview- 不是 -pre 标记,不该被当成预览版降一级")
	}
}

func TestCompareVersions_SemVer预发布全偏序与无环性(t *testing.T) {
	// 严格递增链
	ordered := []string{
		"2.0.0-dev",
		"2.0.0-dev.1",
		"2.0.0-alpha.1",
		"2.0.0-alpha.2",
		"2.0.0-beta.1",
		"2.0.0-beta2",
		"2.0.0-rc.1",
		"2.0.0-rc.2",
		"2.0.0-pre",
		"2.0.0",
		"2.0.0-build88-pre",
		"2.0.0-build91-pre",
		"2.0.0-build91",
		"2.0.0-build92-pre",
		"2.0.0-build100",
		"2.0.1-alpha.1",
		"2.0.1",
		"2.0.1-build1",
	}

	// 验证自反性、反对称性与严格递增
	for i := 0; i < len(ordered); i++ {
		if got := CompareVersions(ordered[i], ordered[i]); got != 0 {
			t.Fatalf("自反性破坏: cmp(%s, %s) = %d", ordered[i], ordered[i], got)
		}
		for j := i + 1; j < len(ordered); j++ {
			if got := CompareVersions(ordered[i], ordered[j]); got >= 0 {
				t.Fatalf("偏序错误: 期望 %s < %s, 实得 %d", ordered[i], ordered[j], got)
			}
			if got := CompareVersions(ordered[j], ordered[i]); got <= 0 {
				t.Fatalf("反对称性破坏: 期望 %s > %s, 实得 %d", ordered[j], ordered[i], got)
			}
		}
	}

	// 验证传递性（全三元组）
	for i := range ordered {
		for j := range ordered {
			for k := range ordered {
				ab := CompareVersions(ordered[i], ordered[j])
				bc := CompareVersions(ordered[j], ordered[k])
				ac := CompareVersions(ordered[i], ordered[k])
				if ab < 0 && bc < 0 && ac >= 0 {
					t.Fatalf("传递性破坏: %s < %s < %s 但 cmp=%d", ordered[i], ordered[j], ordered[k], ac)
				}
				if ab > 0 && bc > 0 && ac <= 0 {
					t.Fatalf("传递性破坏: %s > %s > %s 但 cmp=%d", ordered[i], ordered[j], ordered[k], ac)
				}
			}
		}
	}
	// 构建元数据应被忽略
	if CompareVersions("v2.0.0+abc123", "2.0.0+def456") != 0 {
		t.Fatal("构建元数据不应参与比较")
	}
	// 非法串 vs 合法串
	if CompareVersions("v2.0.0", "not-a-version") <= 0 {
		t.Fatal("合法版本应大于非法版本")
	}
}

func TestApplyHostVersion_保护编译期注入版本(t *testing.T) {
	orig := Version
	defer func() { Version = orig }()

	// 场景 1：已注入带 -buildN 的编译期版本，禁止宿主裸 x.y.z 覆盖
	Version = "2.0.0-build105"
	warn := ApplyHostVersion("2.0.0")
	if Version != "2.0.0-build105" {
		t.Fatalf("编译期版本被覆盖成了 %q", Version)
	}
	if warn == "" {
		t.Fatal("版本不一致时应返回告警文本")
	}
	// 相同值不告警
	if w := ApplyHostVersion("2.0.0-build105"); w != "" {
		t.Fatalf("版本一致不应告警: %q", w)
	}

	// 场景 2：占位版本允许回退采用宿主值
	for _, placeholder := range []string{"", "dev", "0.0.0", "0.0.0-dev"} {
		Version = placeholder
		if w := ApplyHostVersion("2.1.0"); w != "" {
			t.Fatalf("占位版本回退不应告警: %q", w)
		}
		if Version != "2.1.0" {
			t.Fatalf("占位版本 %q 应被宿主值替换，实得 %q", placeholder, Version)
		}
	}
}

func TestPickNewestRelease_不照抄列表顺序(t *testing.T) {
	list := []release{
		{TagName: "v1.0.0-build557-pre"},
		{TagName: "v1.0.0-build566-pre"},
		{TagName: "v1.0.0-build560-pre"},
	}
	got := PickNewestRelease(list)
	if got == nil || got.TagName != "v1.0.0-build566-pre" {
		t.Fatalf("挑成了 %v —— 照抄列表顺序会把更旧的包当成最新版推给用户", got)
	}
}

func TestPickNewestRelease_跳过草稿与非客户端Release(t *testing.T) {
	list := []release{
		{TagName: "v9.9.9-build999", Draft: true},
		{TagName: "libmpv-android-v99.0.0"},
		{TagName: "interp-runtime-v88.0.0"},
		{TagName: "asr-whisper-v77.0.0"},
		{TagName: "mihomo-v66.0.0"},
		{TagName: "not-a-semver-tag"},
		{TagName: "v1.0.0-build2"},
	}
	got := PickNewestRelease(list)
	if got == nil || got.TagName != "v1.0.0-build2" {
		t.Fatalf("挑成了 %v —— 应过滤草稿、附属组件与非法 tag", got)
	}
	if PickNewestRelease([]release{{TagName: "x", Draft: true}}) != nil {
		t.Fatal("全是草稿时应当返回 nil")
	}
}

func TestCheckUpdate_查不动不能说成已是最新(t *testing.T) {
	resetUpdateTestState(t)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(403)
		_, _ = w.Write([]byte(`{"message":"rate limit"}`))
	}))
	defer srv.Close()
	githubAPI = srv.URL

	info, err := CheckUpdate(context.Background(), "stable", "v1.0.0")
	if err == nil {
		t.Fatalf("限流(403)被当成了「没有更新」(info=%v)", info)
	}
	if want := "403"; !contains(err.Error(), want) {
		t.Fatalf("错误里没带状态码:%v", err)
	}
	if got := updateErrCode(err); got != "rate_limit" {
		t.Fatalf("403 错误码应为 rate_limit，实得 %q", got)
	}
}

func TestCheckUpdate_已是最新(t *testing.T) {
	resetUpdateTestState(t)
	srv := fakeReleases(t, release{TagName: "v1.0.0-build10"})
	defer srv.Close()
	githubAPI = srv.URL

	info, err := CheckUpdate(context.Background(), "stable", "v1.0.0-build10")
	if err != nil {
		t.Fatalf("同版本不该报错:%v", err)
	}
	if info != nil {
		t.Fatalf("同版本不该有更新:%+v", info)
	}
}

func TestCheckUpdate_挑本平台资产并清洗说明(t *testing.T) {
	resetUpdateTestState(t)
	rel := release{
		TagName: "v2.0.0-build5",
		Name:    "2.0.0",
		Body:    "## 更新内容\n- 修了[某个问题](https://example.invalid/x)\n- **重要**改动\n",
		HTMLURL: "https://example.invalid/release",
		Assets: []releaseAsset{
			{Name: "LinPlayer-linux-x64.tar.gz", URL: "u-linux", Size: 11},
			{Name: "LinPlayer-Windows-v2.0.0-build5.zip", URL: "u-legacy", Size: 20},
			{Name: "LinPlayer-Windows-Native-v2.0.0-build5.zip", URL: "u-win", Size: 22},
			{Name: "SHA256SUMS.txt", URL: "u-sum", Size: 99},
		},
	}
	srv := fakeReleases(t, rel)
	defer srv.Close()
	githubAPI = srv.URL

	info, err := CheckUpdate(context.Background(), "stable", "v1.0.0")
	if err != nil || info == nil {
		t.Fatalf("应当查到更新:info=%v err=%v", info, err)
	}
	want := "LinPlayer-Windows-Native-v2.0.0-build5.zip"
	if runtimeIsWindows() && info.AssetName != want {
		t.Fatalf("挑成了 %q,想要 %q", info.AssetName, want)
	}
	if info.ChecksumURL != "u-sum" {
		t.Fatalf("未解析 ChecksumURL: %+v", info)
	}
	for _, bad := range []string{"##", "**", "]("} {
		if contains(info.Notes, bad) {
			t.Fatalf("说明里还留着 %q:\n%s", bad, info.Notes)
		}
	}
	if !contains(info.Notes, "• ") {
		t.Fatalf("列表项没折成圆点:\n%s", info.Notes)
	}
	if info.Version != "2.0.0-build5" || info.Tag != "v2.0.0-build5" {
		t.Fatalf("version=%q tag=%q", info.Version, info.Tag)
	}
}

func TestCheckUpdate_缓存TTL与ETag304与全局代理失效(t *testing.T) {
	resetUpdateTestState(t)
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}

	var hits atomic.Int32
	var gotINM atomic.Value
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		inm := r.Header.Get("If-None-Match")
		gotINM.Store(inm)
		if inm == `"etag-v1"` {
			w.WriteHeader(http.StatusNotModified)
			return
		}
		w.Header().Set("ETag", `"etag-v1"`)
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(release{
			TagName: "v2.0.0-build10",
			Assets: []releaseAsset{
				{Name: "LinPlayer-Windows-Native-v2.0.0-build10.zip", URL: "https://example.invalid/a.zip", Size: 10},
				{Name: "SHA256SUMS.txt", URL: "https://example.invalid/SHA256SUMS.txt", Size: 64},
			},
		})
	}))
	defer srv.Close()
	githubAPI = srv.URL

	curTime := time.Date(2026, 12, 19, 10, 0, 0, 0, time.UTC)
	nowFn = func() time.Time { return curTime }

	// 第 1 次：未命中缓存，打网络
	info, fromCache, err := CheckUpdateWithOptions(context.Background(), CheckOptions{
		Channel: "stable", CurrentTag: "v1.0.0",
	})
	if err != nil || info == nil || fromCache {
		t.Fatalf("第 1 次应打网络拿到更新: info=%v fromCache=%v err=%v", info, fromCache, err)
	}
	if hits.Load() != 1 {
		t.Fatalf("第 1 次请求数应为 1，实得 %d", hits.Load())
	}

	// 第 2 次（5 分钟后）：命中 10 分钟 TTL，不打网络
	curTime = curTime.Add(5 * time.Minute)
	info, fromCache, err = CheckUpdateWithOptions(context.Background(), CheckOptions{
		Channel: "stable", CurrentTag: "v1.0.0",
	})
	if err != nil || info == nil || !fromCache || hits.Load() != 1 {
		t.Fatalf("TTL 内应命中缓存不打网络: fromCache=%v hits=%d err=%v", fromCache, hits.Load(), err)
	}

	// 快照复用断言：downloadUpdate 能直接命中内存快照
	if snap := findCachedSnapshot("stable", "", info.Tag); snap == nil || snap.Tag != info.Tag {
		t.Fatalf("应保存供 downloadUpdate 复用的快照: %+v", snap)
	}

	// 第 3 次（force: true）：跳过 TTL，带 If-None-Match 收到 304 后复用缓存
	info, fromCache, err = CheckUpdateWithOptions(context.Background(), CheckOptions{
		Channel: "stable", CurrentTag: "v1.0.0", Force: true,
	})
	if err != nil || info == nil || !fromCache {
		t.Fatalf("304 应复用缓存: info=%v fromCache=%v err=%v", info, fromCache, err)
	}
	if hits.Load() != 2 {
		t.Fatalf("force 应发第 2 次请求，实得 %d", hits.Load())
	}
	if inm, _ := gotINM.Load().(string); inm != `"etag-v1"` {
		t.Fatalf("未携带 If-None-Match ETag，实得 %q", inm)
	}

	// 切换全局代理后，缓存键变化，应重新请求而不命中旧缓存
	httpx.SetProxy("http://127.0.0.1:7890")
	// 注意：httptest 走 127.0.0.1 回环，httpx.proxyFor 自动直连，测试可验证缓存键失效
	_, fromCache, _ = CheckUpdateWithOptions(context.Background(), CheckOptions{
		Channel: "stable", CurrentTag: "v1.0.0",
	})
	if fromCache || hits.Load() != 3 {
		t.Fatalf("切换全局代理后应绕过旧缓存重新请求: fromCache=%v hits=%d", fromCache, hits.Load())
	}
}

func TestCheckUpdate_过滤与跨页翻页(t *testing.T) {
	resetUpdateTestState(t)

	var srv *httptest.Server
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if strings.HasSuffix(r.URL.Path, "/releases/latest") {
			// latest 误指向非客户端 Release，触发回退翻页扫描
			_ = json.NewEncoder(w).Encode(release{TagName: "libmpv-android-v99.0.0"})
			return
		}
		page := r.URL.Query().Get("page")
		if page == "1" {
			// 第 1 页放满 30 条（混入附属组件、草稿、预发布与旧正式版）
			list := make([]release, 0, 30)
			list = append(list,
				release{TagName: "libmpv-android-v10.0.0"},
				release{TagName: "interp-runtime-v10.0.0"},
				release{TagName: "v9.0.0-build1", Draft: true},
				release{TagName: "v3.0.0-build50-pre", Prerelease: true},
				release{TagName: "v3.0.0-build40-pre", Prerelease: false}, // hasPreFlag=true，stable 仍应拒
			)
			for len(list) < 30 {
				list = append(list, release{TagName: fmt.Sprintf("v1.0.0-build%d", len(list))})
			}
			_ = json.NewEncoder(w).Encode(list)
			return
		}
		if page == "2" {
			list := []release{
				{TagName: "v2.5.0-build20", Prerelease: false},
				{TagName: "v3.1.0-build99-pre", Prerelease: true},
			}
			_ = json.NewEncoder(w).Encode(list)
			return
		}
		_ = json.NewEncoder(w).Encode([]release{})
	}))
	defer srv.Close()
	githubAPI = srv.URL

	// stable 应忽略 libmpv / interp / draft / prerelease / hasPreFlag，跨页选中 v2.5.0-build20
	info, err := CheckUpdate(context.Background(), "stable", "v1.0.0")
	if err != nil || info == nil {
		t.Fatalf("stable 应查到更新: info=%v err=%v", info, err)
	}
	if info.Tag != "v2.5.0-build20" {
		t.Fatalf("stable 选错版本: got %q, want v2.5.0-build20", info.Tag)
	}

	// prerelease 应跨页选中 v3.1.0-build99-pre
	InvalidateUpdateCache()
	infoPre, err := CheckUpdate(context.Background(), "prerelease", "v1.0.0")
	if err != nil || infoPre == nil {
		t.Fatalf("prerelease 应查到更新: info=%v err=%v", infoPre, err)
	}
	if infoPre.Tag != "v3.1.0-build99-pre" {
		t.Fatalf("prerelease 选错版本: got %q, want v3.1.0-build99-pre", infoPre.Tag)
	}
}

func TestValidateProxyURL与候选链(t *testing.T) {
	// 合法
	for _, ok := range []string{"", "https://gh-proxy.com", "https://gh-proxy.com/", "http://fake.invalid", "http://127.0.0.1:8080"} {
		if _, err := ValidateProxyURL(ok); err != nil {
			t.Fatalf("合法代理 %q 被误拒: %v", ok, err)
		}
	}
	// 非法
	for _, bad := range []string{
		"ftp://proxy.example.com",
		"http://proxy.example.com",
		"https://user:pass@proxy.example.com",
		"https://proxy.example.com?q=1",
		"https://proxy.example.com#hash",
		"https:///missing-host",
	} {
		if _, err := ValidateProxyURL(bad); err == nil {
			t.Fatalf("非法代理 %q 应当被拒", bad)
		}
	}

	// 默认未配 UpdateProxy：直连优先 + 内置公共代理 fallback
	ghURL := "https://api.github.com/repos/zzzwannasleep/LinPlayer/releases/latest"
	cands := proxyCandidates(ghURL, "")
	if len(cands) < 2 || cands[0] != "" {
		t.Fatalf("默认候选链应直连优先并包含公共代理 fallback: %v", cands)
	}

	// 用户配了 UpdateProxy：用户代理优先 -> 直连 -> 公共代理（去重）
	candsUser := proxyCandidates(ghURL, "https://custom.proxy.example/")
	if candsUser[0] != "https://custom.proxy.example" || candsUser[1] != "" {
		t.Fatalf("用户代理候选链顺序不对: %v", candsUser)
	}

	// 假上游 .invalid 不套代理
	fakeCands := proxyCandidates("http://fake-upstream.invalid/repos/x/y/releases/latest", "https://custom.proxy.example")
	if len(fakeCands) != 1 || fakeCands[0] != "" {
		t.Fatalf("假上游不该套代理: %v", fakeCands)
	}
}

func runtimeIsWindows() bool {
	sets := assetKeywordSets()
	return len(sets) > 0 && len(sets[0]) > 0 && sets[0][0] == "windows"
}

func contains(s, sub string) bool {
	return strings.Contains(s, sub)
}

func fakeReleases(t *testing.T, rels ...release) *httptest.Server {
	t.Helper()
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if strings.HasSuffix(r.URL.Path, "/releases/latest") {
			_ = json.NewEncoder(w).Encode(rels[0])
			return
		}
		_ = json.NewEncoder(w).Encode(rels)
	}))
}

func Test代理只套GitHub自己的域(t *testing.T) {
	paths.SetRoot(t.TempDir())
	c, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	p := c.PrefsOf()
	p.UpdateProxy = "https://example-proxy.invalid"
	if err := c.SetPrefs(p); err != nil {
		t.Fatal(err)
	}

	api := "https://api.github.com/repos/x/y/releases/latest"
	dl := "https://github.com/x/y/releases/download/v1/a.zip"
	for _, raw := range []string{api, dl} {
		if got := proxied(raw); got != "https://example-proxy.invalid/"+raw {
			t.Fatalf("该套代理却没套:%s -> %s", raw, got)
		}
	}
	local := "http://fake-upstream.invalid/repos/x/y/releases/latest"
	if got := proxied(local); got != local {
		t.Fatalf("假上游被套了代理:%s", got)
	}
	twice := "https://example-proxy.invalid/" + api
	if got := proxied(twice); got != twice {
		t.Fatalf("套了两层:%s", got)
	}
}

func Test没配代理就原样直连(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	raw := "https://api.github.com/repos/x/y/releases/latest"
	if got := proxied(raw); got != raw {
		t.Fatalf("没配代理却改了地址:%s", got)
	}
}

func Test界面版本串保留构建号(t *testing.T) {
	for _, c := range [][2]string{
		{"v1.1.0-build733-pre", "1.1.0-build733-pre"},
		{"v1.1.0-build730", "1.1.0-build730"},
		{"1.1.0", "1.1.0"},
	} {
		if got := DisplayVersion(c[0]); got != c[1] {
			t.Fatalf("%s → %q,要 %q", c[0], got, c[1])
		}
	}
	a, b := DisplayVersion("v1.1.0-build732-pre"), DisplayVersion("v1.1.0-build733-pre")
	if a == b {
		t.Fatalf("相邻两个构建显示成同一串 %q", a)
	}
}

func TestPickAsset_精确平台与变体匹配(t *testing.T) {
	// Windows 仅匹配 Native zip，不再回退旧 LinPlayer-Windows-v*.zip
	winNames := []string{
		"LinPlayer-Windows-v2.0.0.zip",
		"LinPlayer-Windows-Native-v2.0.0.zip",
		"LinPlayer-Linux-v2.0.0.tar.gz",
	}
	if idx := pickAsset(winNames, assetKeywordSetsFor("windows", "amd64", "desktop")); idx != 1 {
		t.Fatalf("Windows 应选中 Native 包(idx=1), 实得 %d", idx)
	}
	legacyOnly := []string{"LinPlayer-Linux-v2.0.0.tar.gz", "LinPlayer-Windows-v2.0.0.zip"}
	if idx := pickAsset(legacyOnly, assetKeywordSetsFor("windows", "amd64", "desktop")); idx != -1 {
		t.Fatalf("Windows 不应再回退旧命名包, 实得 %d", idx)
	}

	// Android Mobile 严格排除 -tv- 包（即便未来出现 arm64-v8a TV 包）
	androidAssets := []string{
		"LinPlayer-TV-arm64-v8a-v2.0.0.apk",
		"LinPlayer-Mobile-arm64-v8a-v2.0.0.apk",
		"LinPlayer-TV-armeabi-v7a-v2.0.0.apk",
	}
	if idx := pickAsset(androidAssets, assetKeywordSetsFor("android", "arm64", "mobile")); idx != 1 {
		t.Fatalf("Android mobile(arm64) 必须排除 -tv- 并命中 idx=1, 实得 %d", idx)
	}
	if idx := pickAsset(androidAssets[:1], assetKeywordSetsFor("android", "arm64", "mobile")); idx != -1 {
		t.Fatalf("只有 TV arm64 包时 mobile 应返回 -1, 实得 %d", idx)
	}
	// Android TV 匹配 -tv- 包
	if idx := pickAsset(androidAssets, assetKeywordSetsFor("android", "arm", "tv")); idx != 2 {
		t.Fatalf("Android tv(arm) 应命中 idx=2, 实得 %d", idx)
	}
	if idx := pickAsset(androidAssets, assetKeywordSetsFor("android", "arm64", "tv")); idx != 0 {
		t.Fatalf("Android tv(arm64) 应命中 idx=0, 实得 %d", idx)
	}
	// 未知 ABI 与未知平台返回 nil / -1
	if abi := androidABI("mips"); abi != "" {
		t.Fatalf("未知 ABI 应返回空串, 实得 %q", abi)
	}
	if sets := assetKeywordSetsFor("android", "mips", "mobile"); sets != nil {
		t.Fatalf("未知 ABI 应返回 nil, 实得 %v", sets)
	}
	if sets := assetKeywordSetsFor("freebsd", "amd64", ""); sets != nil {
		t.Fatalf("未知平台应返回 nil, 实得 %v", sets)
	}
}
