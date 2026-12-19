package config

import (
	"encoding/json"
	"strings"
	"testing"
)

// ★★ 这个域最贵的一条:**默认值不是零值**。
//
// Rust 那边一半字段带 serde default,缺字段时拿到 true / 1.0 / "auto-safe" / 512MB。
// Go 的缺字段一律零值 —— 直接 unmarshal 进零值结构体的话,老用户升级之后
// **字幕默认不开了、倍速是 0 放不出来、进度条预览没了**,而配置文件看上去一点问题都没有。
//
// 这条测试拿一份**只有一个键**的 prefs 去解,把每一个「默认非零」的字段都点一遍。
func TestParsePrefs缺字段要拿到默认值不是零值(t *testing.T) {
	p := ParsePrefs(json.RawMessage(`{"skip_intro":true}`))

	if !p.SkipIntro {
		t.Fatal("给了的字段要读到")
	}
	for _, c := range []struct {
		name string
		ok   bool
		got  any
	}{
		{"sub_enabled", p.SubEnabled, p.SubEnabled},
		{"preview_thumbs", p.PreviewThumbs, p.PreviewThumbs},
		{"dolby_auto_sw", p.DolbyAutoSW, p.DolbyAutoSW},
		{"preload_enabled", p.PreloadEnabled, p.PreloadEnabled},
		{"cross_server_writeback_progress", p.CrossServerWritebackProgress, p.CrossServerWritebackProgress},
		{"hwdec", p.Hwdec == "auto-safe", p.Hwdec},
		{"default_speed", p.DefaultSpeed == 1.0, p.DefaultSpeed},
		{"prefetch_threads", p.PrefetchThreads == 3, p.PrefetchThreads},
		{"prefetch_cache_bytes", p.PrefetchCacheBytes == 512*1024*1024, p.PrefetchCacheBytes},
		{"preload_head_mb", p.PreloadHeadMB == 32, p.PreloadHeadMB},
		{"detail_blur", p.DetailBlur == 40, p.DetailBlur},
		{"update_channel", p.UpdateChannel == "stable", p.UpdateChannel},
		{"cross_server_writeback_range", p.CrossServerWritebackRange == "all", p.CrossServerWritebackRange},
	} {
		if !c.ok {
			t.Errorf("%s 的默认值丢了,实得 %v —— 这是「升级之后字幕默认不开了」那类故障", c.name, c.got)
		}
	}
	// 默认**关**的那几个也要对:默认开了同样是故障(往别人服务器写数据)
	for _, c := range []struct {
		name string
		on   bool
	}{
		{"cross_server_resume", p.CrossServerResume},
		{"cross_server_writeback", p.CrossServerWriteback},
		{"skip_outro", p.SkipOutro},
		// 2026-09-12 从「默认开」改成「默认关」(用户要求需先打开才自动查)。
		// 顺带换了 JSON 键名,所以老配置里的 update_auto_check 读不进来 —— 正是要的。
		{"update_auto_check_optin", p.UpdateAutoCheck},
	} {
		if c.on {
			t.Errorf("%s 默认必须是关的", c.name)
		}
	}
	if len(p.PrefetchServers) != 0 {
		t.Error("多线程加载默认一台都不开")
	}
}

// 老配置里那个 update_auto_check 不许再被读进来。
//
// ☠ 它从落库到 2026-09-11 之前一个消费者都没有,盘上那个 true 不是谁的选择,
// 只是当年的默认值被整体落了盘。认它 = 改了默认值对所有老用户都没用。
func TestParsePrefs不认老的自动检查键(t *testing.T) {
	if ParsePrefs(json.RawMessage(`{"update_auto_check":true}`)).UpdateAutoCheck {
		t.Fatal("老键还在被读 —— 存过设置的用户仍然会被自动检查更新")
	}
	if !ParsePrefs(json.RawMessage(`{"update_auto_check_optin":true}`)).UpdateAutoCheck {
		t.Fatal("新键读不进来 —— 用户勾了也不生效")
	}
}

// 完全没有 prefs 段(全新安装)时也要拿到同一份默认值。
func TestParsePrefs空段(t *testing.T) {
	if a, b := ParsePrefs(nil), ParsePrefs(json.RawMessage(`{}`)); a.SubEnabled != b.SubEnabled ||
		a.Hwdec != b.Hwdec || a.DefaultSpeed != b.DefaultSpeed {
		t.Fatal("「没有 prefs 段」和「空的 prefs 段」必须拿到同一份默认值")
	}
}

// 越界值**读出来的时候就要钳**,不能只在保存时钳。
//
// ★ 否则设置页拿到一个越界值,用户什么都没改点一下保存就被核层拒,
// 而他根本不知道哪儿不对(Rust 侧真发生过:旧配置里存着 1GB,
// 新校验是 16~32MB,用户连「打开某台服务器」都点不动)。
func TestParsePrefs越界值读出来就钳(t *testing.T) {
	p := ParsePrefs(json.RawMessage(`{
		"prefetch_cache_bytes": 1099511627776,
		"prefetch_threads": 64,
		"default_speed": 99,
		"preload_head_mb": 99999,
		"detail_blur": 500,
		"cross_server_writeback_range": "乱写的",
		"hwdec": "   ",
		"update_channel": "nightly"
	}`))
	if p.PrefetchCacheBytes != PrefetchCacheMax {
		t.Errorf("缓存上限没钳: %d", p.PrefetchCacheBytes)
	}
	if p.PrefetchThreads != 4 {
		t.Errorf("线程数没钳: %d", p.PrefetchThreads)
	}
	if p.DefaultSpeed != 1.0 {
		t.Errorf("越界倍速要回默认 1.0(0 倍速根本放不出来): %v", p.DefaultSpeed)
	}
	if p.PreloadHeadMB != PreloadHeadMBMax {
		t.Errorf("预热量没钳: %d", p.PreloadHeadMB)
	}
	if p.DetailBlur != 100 {
		t.Errorf("模糊强度没钳: %d", p.DetailBlur)
	}
	if p.CrossServerWritebackRange != "all" {
		t.Errorf("非法回传范围要回 all: %q", p.CrossServerWritebackRange)
	}
	if p.Hwdec != "auto-safe" {
		t.Errorf("空 hwdec 直接喂 mpv 会变成软解(用户:我没关硬解啊怎么这么卡): %q", p.Hwdec)
	}
	if p.UpdateChannel != "stable" {
		t.Errorf("未知渠道要回 stable: %q", p.UpdateChannel)
	}
}

// 偏好里**还没接的键**要原样留住。
func TestPrefs未接的键不丢(t *testing.T) {
	p := ParsePrefs(json.RawMessage(`{"skip_intro":true,"某个还没移植的开关":123}`))
	b, err := json.Marshal(p)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(b), "某个还没移植的开关") {
		t.Fatalf("没接的键被抹掉了:%s", b)
	}
}

// 偏好解不动时回默认值,**不能让整个应用起不来**。
// (和账号不同:账号丢了不可恢复,所以那边是报错;偏好丢了用户重新勾一遍就是。)
func TestParsePrefs坏了回默认(t *testing.T) {
	p := ParsePrefs(json.RawMessage(`{这不是 JSON`))
	if !p.SubEnabled || p.Hwdec != "auto-safe" {
		t.Fatal("偏好坏了应回默认值")
	}
}

// 存进配置再读回来,值不变(往返一致)。
func TestPrefs往返一致(t *testing.T) {
	c := defaults()
	p := DefaultPrefs()
	p.SubEnabled = false
	p.DefaultSpeed = 1.5
	p.PrefetchServers = []string{"https://a"}
	p.VersionRegex = "4K"
	if err := c.SetPrefs(p); err != nil {
		t.Fatal(err)
	}
	got := c.PrefsOf()
	if got.SubEnabled || got.DefaultSpeed != 1.5 || got.VersionRegex != "4K" {
		t.Fatalf("往返之后值变了: %+v", got)
	}
	if !got.PrefetchEnabledFor("https://a") || got.PrefetchEnabledFor("https://b") {
		t.Fatal("按服务器的开关判错了")
	}
}

// 片头片尾是**两个**开关。一个字段喂两行会出现「点片头把片尾也翻了」。
func TestSkipIntroOutro是两个开关(t *testing.T) {
	p := ParsePrefs(json.RawMessage(`{"skip_intro":true}`))
	if !p.SkipIntro || p.SkipOutro {
		t.Fatalf("只开片头时片尾必须还是关的: intro=%v outro=%v", p.SkipIntro, p.SkipOutro)
	}
}

// 老配置里**没有** watched_threshold_percent 这个键时,解出来必须是 90 而不是 0。
//
// ☠☠ 0 的含义是「放第一帧就算看完」—— 每一集刚起播就被标已看完,
// 续播位置全部作废,而且配置文件看上去一点问题都没有。
// 这正是本文件头写的那类坑:Go 的缺字段是零值,不是 Rust 的 serde default。
func Test老配置没有观看阈值时回默认(t *testing.T) {
	// 这一条守的是「ParsePrefs 从 DefaultPrefs 起手」那条规矩(见 prefs.go 文件头)
	p := ParsePrefs([]byte(`{"sub_enabled":true,"hwdec":"auto-safe"}`))
	if p.WatchedThresholdPercent != 90 {
		t.Fatalf("缺字段时观看阈值应当是 90,实得 %d —— 0 等于「起播即看完」",
			p.WatchedThresholdPercent)
	}
	/* 这一条守的是 Clamped():**越界值也要回默认**。
	   0 或 5 存进配置(手改 / 老版本 / 导入别人的配置)的含义是
	   「放几秒就算看完」—— 每一集刚起播就被标已看完,续播位置全部作废,
	   而配置文件看上去一点问题都没有。 */
	if got := ParsePrefs([]byte(`{"watched_threshold_percent":5}`)).WatchedThresholdPercent; got != 90 {
		t.Fatalf("低于下限的阈值应当回 90,实得 %d", got)
	}
	if got := ParsePrefs([]byte(`{"watched_threshold_percent":85}`)).WatchedThresholdPercent; got != 85 {
		t.Fatalf("合法值应当原样留着,实得 %d", got)
	}
}

// WatchedAt:算不算看完。
//
// ★ 片长未知(0)时**必须**返回 false —— 猜一个的下场是「刚起播就标已看完」。
func Test看完判定(t *testing.T) {
	p := DefaultPrefs() // 90%
	for _, c := range []struct {
		pos, runtime float64
		want         bool
		why          string
	}{
		{0, 1000, false, "还没开始"},
		{100, 1000, false, "才 10%"},
		{899, 1000, false, "89.9% 差一点"},
		{900, 1000, true, "刚好 90%,含等号"},
		{1000, 1000, true, "放到结尾"},
		{500, 0, false, "片长未知就不许判 —— 猜一个等于起播即看完"},
		{0, 0, false, "两个都不知道"},
	} {
		if got := p.WatchedAt(c.pos, c.runtime); got != c.want {
			t.Errorf("WatchedAt(%.0f/%.0f)=%v,想要 %v(%s)", c.pos, c.runtime, got, c.want, c.why)
		}
	}
}

// 合集栏是**黑名单**:表里没有 = 显示。
//
// ★ 反过来(白名单)的话,新加的服务器默认不显示合集栏,而用户完全不知道
// 有这么个开关 —— 他只会以为「这台服没有合集」。
func Test合集栏默认显示(t *testing.T) {
	p := DefaultPrefs()
	if !p.CollectionsEnabledFor("https://never-seen") {
		t.Fatal("没在表里的服务器应当显示合集栏 —— 存的是黑名单不是白名单")
	}
	p.HideCollectionServers = []string{"https://a"}
	if p.CollectionsEnabledFor("https://a") {
		t.Fatal("表里记着的服务器应当不显示")
	}
	if !p.CollectionsEnabledFor("https://b") {
		t.Fatal("别的服务器不该被牵连 —— 这个开关的粒度就是服务器")
	}
}

func TestUpdateIgnoredVersion往返与清空(t *testing.T) {
	c := defaults()
	if c.PrefsOf().UpdateIgnoredVersion != "" {
		t.Fatal("默认不应忽略任何版本")
	}
	p := DefaultPrefs()
	p.UpdateIgnoredVersion = "v2.0.0-build105"
	if err := c.SetPrefs(p); err != nil {
		t.Fatal(err)
	}
	got := c.PrefsOf()
	if got.UpdateIgnoredVersion != "v2.0.0-build105" {
		t.Fatalf("update_ignored_version 没存上: %q", got.UpdateIgnoredVersion)
	}
	// 清空后不得从 rest 复活
	p.UpdateIgnoredVersion = ""
	if err := c.SetPrefs(p); err != nil {
		t.Fatal(err)
	}
	if got := c.PrefsOf().UpdateIgnoredVersion; got != "" {
		t.Fatalf("清空 update_ignored_version 后复活了: %q", got)
	}
}
