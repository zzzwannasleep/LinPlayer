package prefs

import (
	"encoding/json"
	"os"
	"testing"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/paths"
	"linplayer/core/system"
)

func TestMain(m *testing.M) {
	bus.Init()
	RegisterCommands("9.9.9")
	os.Exit(m.Run())
}

type result struct {
	OK   bool
	Data map[string]any
	Code string
	Msg  string
}

// call 走**真的命令总线**发一条命令。失败不 Fatal —— 有几条测试要的正是失败。
func call(t *testing.T, seq int64, cmd string, args map[string]any) result {
	t.Helper()
	b, _ := json.Marshal(args)
	if err := bus.Call(seq, cmd, string(b)); err != nil {
		t.Fatalf("发命令失败: %v", err)
	}
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		ev := bus.NextEvent(200)
		if len(ev) == 0 {
			continue
		}
		var e struct {
			T    string          `json:"t"`
			Seq  int64           `json:"seq"`
			OK   bool            `json:"ok"`
			Data json.RawMessage `json:"data"`
			Err  *struct {
				Code string `json:"code"`
				Msg  string `json:"msg"`
			} `json:"err"`
		}
		if json.Unmarshal(ev, &e) != nil || e.T != "result" || e.Seq != seq {
			continue
		}
		r := result{OK: e.OK}
		if e.Err != nil {
			r.Code, r.Msg = e.Err.Code, e.Err.Msg
		}
		_ = json.Unmarshal(e.Data, &r.Data)
		return r
	}
	t.Fatalf("等不到 %s 的 result", cmd)
	return result{}
}

func setup(t *testing.T) {
	t.Helper()
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
}

// ★★ 这一层最贵的一条:**写的时候拒,不要悄悄钳**。
//
// 悄悄钳的表现是「用户设了 8 线程 / 8GB,界面显示成功,实际生效 4 线程 / 4GB」——
// 毫无反馈,而且他下次还会再设一遍。
func TestSetters拒绝越界而不是悄悄钳(t *testing.T) {
	setup(t)
	for _, c := range []struct {
		name string
		seq  int64
		cmd  string
		args map[string]any
	}{
		{"线程数 8", 101, "prefs.setPrefetchSettings",
			map[string]any{"settings": map[string]any{"threads": float64(8), "cache_bytes": float64(config.PrefetchCacheMin)}}},
		{"线程数 1", 102, "prefs.setPrefetchSettings",
			map[string]any{"settings": map[string]any{"threads": float64(1), "cache_bytes": float64(config.PrefetchCacheMin)}}},
		{"缓存 8GB", 103, "prefs.setPrefetchSettings",
			map[string]any{"settings": map[string]any{"threads": float64(3), "cache_bytes": float64(8 << 30)}}},
		{"缓存 1MB", 104, "prefs.setPrefetchSettings",
			map[string]any{"settings": map[string]any{"threads": float64(3), "cache_bytes": float64(1 << 20)}}},
		{"预热 9999MB", 105, "prefs.setPreloadSettings",
			map[string]any{"settings": map[string]any{"head_mb": float64(9999)}}},
		{"回传范围乱写", 106, "prefs.setWritebackSettings",
			map[string]any{"settings": map[string]any{"range": "乱写的"}}},
		{"更新渠道乱写", 107, "prefs.setUpdateSettings", map[string]any{"channel": "nightly"}},
		{"模糊强度 500", 108, "prefs.setDetailBlur", map[string]any{"value": float64(500)}},
		{"视图版式乱写", 109, "prefs.setPrefs", map[string]any{"library_view": "瀑布流"}},
	} {
		t.Run(c.name, func(t *testing.T) {
			r := call(t, c.seq, c.cmd, c.args)
			if r.OK {
				t.Fatal("越界必须报错 —— 悄悄钳的话用户以为设成功了,实际生效的是别的值")
			}
			if r.Code != bus.EInvalid {
				t.Fatalf("错误码该是 %s,实得 %s(%s)", bus.EInvalid, r.Code, r.Msg)
			}
		})
	}
}

// 读的时候相反:老配置里存着离谱值也要能打开设置页。
//
// ★ 不钳的话,设置页拿到一个越界值,用户什么都没改点一下保存就被上面那条规矩拒掉,
// 而他根本不知道哪儿不对。
func TestGetters对老配置里的离谱值要钳(t *testing.T) {
	setup(t)
	c := config.Current()
	c.Prefs = json.RawMessage(`{"prefetch_cache_bytes": 1099511627776, "prefetch_threads": 64}`)
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}

	r := call(t, 201, "prefs.getPrefetchSettings", nil)
	if !r.OK {
		t.Fatalf("读设置不该失败: %s", r.Msg)
	}
	if got := int64(r.Data["cache_bytes"].(float64)); got != config.PrefetchCacheMax {
		t.Fatalf("读出来要钳到上限,实得 %d —— 不钳的话设置页一保存就被自己拒掉", got)
	}
	if got := int(r.Data["threads"].(float64)); got != 4 {
		t.Fatalf("线程数要钳到 4,实得 %d", got)
	}
}

// setPrefs **没传的键一律不动** —— 包括选轨那两条。
//
// ☠ 它们原来是无条件赋值:只想存「界面字体」的调用方一保存,用户的音轨/字幕语言
// 偏好当场被清空,而且不报错。这一条钉住的就是那个静默清空。
func TestSetPrefs没传的键不动(t *testing.T) {
	setup(t)
	c := config.Current()
	p := config.DefaultPrefs()
	jpn, chi := "jpn", "chi"
	p.AudioLang, p.SubLang = &jpn, &chi
	if err := c.SetPrefs(p); err != nil {
		t.Fatal(err)
	}
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}

	if r := call(t, 302, "prefs.setPrefs", map[string]any{
		"ui_font": "D:/字体/思源黑体.ttf",
	}); !r.OK {
		t.Fatalf("只存字体不该失败: %s", r.Msg)
	}
	got := config.Current().PrefsOf()
	if got.UiFont != "D:/字体/思源黑体.ttf" {
		t.Fatalf("字体没存上,实得 %q", got.UiFont)
	}
	if got.AudioLang == nil || *got.AudioLang != "jpn" {
		t.Error("只存了字体,音轨语言偏好被清空了")
	}
	if got.SubLang == nil || *got.SubLang != "chi" {
		t.Error("只存了字体,字幕语言偏好被清空了")
	}

	// 传了空串仍然是「不限定语言」—— 那是**传了**,和没传是两件事
	if r := call(t, 303, "prefs.setPrefs", map[string]any{"audio_lang": ""}); !r.OK {
		t.Fatalf("清空语言偏好不该失败: %s", r.Msg)
	}
	if config.Current().PrefsOf().AudioLang != nil {
		t.Error("传空串该把语言偏好清掉")
	}
}

// setPrefs **只改选轨三项**,别整体覆盖。
//
// ★ 整体覆盖的表现是:用户改个字幕语言,跨服续播 / 跳过片头 / 多线程加载全被重置。
func TestSetPrefs不碰别的字段(t *testing.T) {
	setup(t)
	c := config.Current()
	p := config.DefaultPrefs()
	p.CrossServerResume = true
	p.SkipIntro = true
	p.DetailBlur = 7
	p.VersionRegex = "4K"
	if err := c.SetPrefs(p); err != nil {
		t.Fatal(err)
	}
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}

	if r := call(t, 301, "prefs.setPrefs", map[string]any{
		"audio_lang": "jpn", "sub_lang": "chi", "sub_enabled": true,
	}); !r.OK {
		t.Fatalf("改选轨不该失败: %s", r.Msg)
	}
	got := config.Current().PrefsOf()
	if got.AudioLang == nil || *got.AudioLang != "jpn" {
		t.Fatal("选轨没改上")
	}
	for _, x := range []struct {
		name string
		ok   bool
	}{
		{"cross_server_resume", got.CrossServerResume},
		{"skip_intro", got.SkipIntro},
		{"detail_blur=7", got.DetailBlur == 7},
		{"version_regex=4K", got.VersionRegex == "4K"},
	} {
		if !x.ok {
			t.Errorf("改个字幕语言把 %s 一起重置了 —— 别整体覆盖", x.name)
		}
	}
}

// 每条 setter 都必须落盘。漏了的表现是「改完看着对了,重启回到改之前」。
func TestSetters都落盘(t *testing.T) {
	setup(t)
	call(t, 401, "prefs.setDetailBlur", map[string]any{"value": float64(88)})
	call(t, 402, "prefs.setUpdateSettings", map[string]any{"channel": "prerelease", "auto_check": false})
	call(t, 403, "prefs.setWritebackSettings",
		map[string]any{"settings": map[string]any{"enabled": true, "range": "latest"}})
	call(t, 404, "prefs.setPreloadSettings",
		map[string]any{"settings": map[string]any{"enabled": false, "head_mb": float64(8)}})

	// ★ 从磁盘重新读 —— 只看内存的话,忘了 Save 的命令照样绿
	reloaded, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	p := reloaded.PrefsOf()
	if p.DetailBlur != 88 {
		t.Errorf("detail_blur 没落盘: %d", p.DetailBlur)
	}
	if p.UpdateChannel != "prerelease" || p.UpdateAutoCheck {
		t.Errorf("更新设置没落盘: %s %v", p.UpdateChannel, p.UpdateAutoCheck)
	}
	if !p.CrossServerWriteback || p.CrossServerWritebackRange != "latest" {
		t.Errorf("回传设置没落盘: %v %s", p.CrossServerWriteback, p.CrossServerWritebackRange)
	}
	if p.PreloadEnabled || p.PreloadHeadMB != 8 {
		t.Errorf("预加载设置没落盘: %v %d", p.PreloadEnabled, p.PreloadHeadMB)
	}
}

// 多线程加载的服务器表**只留真实存在的账号**。
//
// ★ 服务器删了它的 id 还赖在表里的话,重新加同一地址的服会「自己就开着」——
// 用户没开过,它却是开的,而且没有任何地方解释为什么。
func TestPrefetchServers只留真实账号(t *testing.T) {
	setup(t)
	c := config.Current()
	c.Upsert(config.Account{Server: "https://a", Token: "t", UserID: "u"})
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}

	r := call(t, 501, "prefs.setPrefetchSettings", map[string]any{"settings": map[string]any{
		"servers":     []any{"https://a", "https://早就删了的"},
		"threads":     float64(3),
		"cache_bytes": float64(config.PrefetchCacheMin),
	}})
	if !r.OK {
		t.Fatalf("不该失败: %s", r.Msg)
	}
	p := config.Current().PrefsOf()
	if len(p.PrefetchServers) != 1 || p.PrefetchServers[0] != "https://a" {
		t.Fatalf("不存在的服务器不该留在表里: %v", p.PrefetchServers)
	}
}

func TestPrefetchLines按线路独立生效(t *testing.T) {
	setup(t)
	c := config.Current()
	c.Upsert(config.Account{
		Server: "https://a",
		Name:   "主服",
		Token:  "t",
		UserID: "u",
		Lines: []config.ServerLine{
			{ID: "l1", Name: "直连", URL: "https://a1.example.com"},
			{ID: "l2", Name: "CF线", URL: "https://a2.example.com"},
		},
	})
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}
	r := call(t, 508, "prefs.setPrefetchSettings", map[string]any{"settings": map[string]any{
		"lines":       []any{"https://a2.example.com/"},
		"threads":     float64(3),
		"cache_bytes": float64(config.PrefetchCacheMin),
	}})
	if !r.OK {
		t.Fatalf("按线路设置失败: %s", r.Msg)
	}
	p := config.Current().PrefsOf()
	if p.PrefetchEnabledForLine("https://a", "https://a1.example.com") {
		t.Fatal("未勾选的直连线路不应开启多线程预取")
	}
	if !p.PrefetchEnabledForLine("https://a", "https://a2.example.com") {
		t.Fatal("已勾选的 CF 线路应开启多线程预取")
	}
}

// 删账号时,按服务器存的开关要跟着走。
func TestRemoveAccount清掉预取开关(t *testing.T) {
	setup(t)
	c := config.Current()
	c.Upsert(config.Account{Server: "https://a", Token: "t", UserID: "u"})
	p := c.PrefsOf()
	p.PrefetchServers = []string{"https://a"}
	if err := c.SetPrefs(p); err != nil {
		t.Fatal(err)
	}
	if !c.Remove("https://a") {
		t.Fatal("该删得掉")
	}
	if got := c.PrefsOf().PrefetchServers; len(got) != 0 {
		t.Fatalf("删了账号开关还留着: %v —— 重新加同一地址的服会「自己就开着」", got)
	}
}

// settings 既能嵌套传也能摊平传 —— 少收一种就是「某个端上设置页点了没反应」。
func TestSettings嵌套与摊平都收(t *testing.T) {
	setup(t)
	if r := call(t, 601, "prefs.setPreloadSettings",
		map[string]any{"enabled": false, "head_mb": float64(4)}); !r.OK {
		t.Fatalf("摊平传应当也收: %s", r.Msg)
	}
	if p := config.Current().PrefsOf(); p.PreloadEnabled || p.PreloadHeadMB != 4 {
		t.Fatalf("摊平传的值没生效: %v %d", p.PreloadEnabled, p.PreloadHeadMB)
	}
}

// 首页栏目开关:**改的是指定的那台服务器,不是当前登录的那台**。
//
// ☠☠ 设置页那张表里每台服务器一行,点第二行时送的是它自己的 server。
// 少送这个字段(或者核心层不看它)的话,点哪一行改的都是当前那台 ——
// 用户会看到「我关的是 B,结果 A 的合集栏没了」,而两台都没报错。
//
// ★ 另一半同样重要:**不认识的服务器键必须拒**。
// 静默写进表里的话,那一条谁也看不到、谁也删不掉,而它一直在生效。
func Test首页栏目开关改的是指定那台(t *testing.T) {
	setup(t)
	c := config.Current()
	c.AccountList = []config.Account{
		{Server: "https://a", UserID: "u", UserName: "甲"},
		{Server: "https://b", UserID: "u", UserName: "乙"},
	}
	zero := 0
	c.Active = &zero // 当前登录的是 a
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}

	// 关掉 **b**(不是当前那台)
	r := call(t, 501, "prefs.setHomeSettings", map[string]any{
		"settings": map[string]any{"server": "https://b", "collections_enabled": false},
	})
	if !r.OK {
		t.Fatalf("关掉 b 应当成功,实得 %s %s", r.Code, r.Msg)
	}
	p := config.Current().PrefsOf()
	if !p.CollectionsEnabledFor("https://a") {
		t.Fatal("关的是 b,a 却被关掉了 —— 送过去的 server 没被采纳,改的是当前登录那台")
	}
	if p.CollectionsEnabledFor("https://b") {
		t.Fatal("b 没被关掉")
	}

	// 读回来:两台都要在表里,状态各自对
	g := call(t, 502, "prefs.getHomeSettings", nil)
	if !g.OK {
		t.Fatalf("读不回来: %s", g.Msg)
	}
	list, _ := g.Data["servers"].([]any)
	if len(list) != 2 {
		t.Fatalf("总览该列出 2 台服务器,实得 %d —— 只列当前那台的话,"+
			"用户得一台台切过去才知道自己设了什么", len(list))
	}
	got := map[string]bool{}
	for _, it := range list {
		m, _ := it.(map[string]any)
		en, _ := m["enabled"].(bool)
		got[m["server"].(string)] = en
	}
	if !got["https://a"] || got["https://b"] {
		t.Fatalf("总览里的状态不对:%v", got)
	}

	// 不认识的服务器键必须拒,不能静默写进表里
	if bad := call(t, 503, "prefs.setHomeSettings", map[string]any{
		"settings": map[string]any{"server": "https://never-added", "collections_enabled": false},
	}); bad.OK {
		t.Fatal("不认识的服务器键被静默收下了 —— 那一条谁也看不到、谁也删不掉,而它一直在生效")
	}
}

// 窗口尺寸要落盘,而且**只在普通窗口态下记**。
//
// ☠ 这一条钉的是「关掉再打开还是那个大小」。零值是合法的「还没记过」,
// 所以不能用「非零即有效」来判 —— 真正要拒的是最小化时窗口管理器报回来的
// 那种一条缝的尺寸(存进去下次开机就是一条缝,而且用户无从恢复)。
func TestSetPrefs记住窗口尺寸(t *testing.T) {
	setup(t)
	call(t, 501, "prefs.setPrefs", map[string]any{
		"window_w": float64(760), "window_h": float64(520), "window_max": true,
	})
	reloaded, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	p := reloaded.PrefsOf()
	if p.WindowW != 760 || p.WindowH != 520 || !p.WindowMax {
		t.Fatalf("窗口尺寸没落盘: %dx%d max=%v", p.WindowW, p.WindowH, p.WindowMax)
	}

	// 一条缝的尺寸要拒掉,原值不动
	call(t, 502, "prefs.setPrefs", map[string]any{"window_w": float64(12), "window_h": float64(8)})
	p = config.Current().PrefsOf()
	if p.WindowW != 760 || p.WindowH != 520 {
		t.Fatalf("离谱尺寸被写进去了: %dx%d", p.WindowW, p.WindowH)
	}

	// 没传的键一律不动 —— 只报「最大化了」不该把尺寸清空
	call(t, 503, "prefs.setPrefs", map[string]any{"window_max": false})
	p = config.Current().PrefsOf()
	if p.WindowW != 760 || p.WindowH != 520 || p.WindowMax {
		t.Fatalf("只改最大化把尺寸带走了: %dx%d max=%v", p.WindowW, p.WindowH, p.WindowMax)
	}
}

// 视图版式(草稿 08 页第 9 条)要落盘。
//
// ★ 不落盘的表现是「每进一次库都被拨回海报网格」—— 那颗按钮点了有反应,
// 但选择留不住,用户会当成它坏了。
func TestSetPrefs记住视图版式(t *testing.T) {
	setup(t)
	call(t, 511, "prefs.setPrefs", map[string]any{"library_view": "list"})
	reloaded, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	if got := reloaded.PrefsOf().LibraryView; got != "list" {
		t.Fatalf("视图版式没落盘,实得 %q", got)
	}
	// 拒掉的那次不能把原值带走
	call(t, 512, "prefs.setPrefs", map[string]any{"library_view": "瀑布流"})
	if got := config.Current().PrefsOf().LibraryView; got != "list" {
		t.Fatalf("被拒的那次把原值改了,实得 %q", got)
	}
}

// 首页栏目那张表**只列 Emby**(用户 2026-09-21:「直接忽略 Vod 源,
// 他们就没有首页的概念,不该出现在设置里的首页栏目显示列表里面」)。
//
// ☠ 这个开关管的是**合集栏**。数据源(TVBox 这类采集站)没有合集、也没有首页,
// 列进去等于给用户一排点了毫无作用的勾 —— 本仓最讨厌的那种控件。
func Test首页栏目只列Emby(t *testing.T) {
	setup(t)
	c := config.Current()
	vod := config.Account{Server: "https://vod", UserID: "u", UserName: "采集站"}
	vod.SetRestValue("source_kind", "plugin:linplayer/tvbox/x")
	c.AccountList = []config.Account{
		{Server: "https://a", UserID: "u", UserName: "甲"},
		vod,
	}
	zero := 0
	c.Active = &zero
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}
	r := call(t, 601, "prefs.getHomeSettings", map[string]any{})
	if !r.OK {
		t.Fatalf("取首页栏目失败: %s %s", r.Code, r.Msg)
	}
	b, _ := json.Marshal(r.Data["servers"])
	var list []struct {
		Server string `json:"server"`
	}
	if err := json.Unmarshal(b, &list); err != nil {
		t.Fatal(err)
	}
	if len(list) != 1 || list[0].Server != "https://a" {
		t.Fatalf("只该列出 Emby 那一台,得到 %s", b)
	}
}

func TestSetPrefs记住媒体库排序(t *testing.T) {
	setup(t)
	r := call(t, 611, "prefs.setPrefs", map[string]any{
		"library_sort": "DateLastContentAdded",
		"library_sort_by_view": map[string]any{
			"lib_anime": "DateLastContentAdded",
			"lib_movie": "CommunityRating",
		},
	})
	if !r.OK {
		t.Fatalf("保存媒体库排序失败: %s %s", r.Code, r.Msg)
	}
	reloaded, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	p := reloaded.PrefsOf()
	if p.LibrarySort != "DateLastContentAdded" {
		t.Fatalf("library_sort 没落盘: %q", p.LibrarySort)
	}
	if p.LibrarySortByView["lib_anime"] != "DateLastContentAdded" || p.LibrarySortByView["lib_movie"] != "CommunityRating" {
		t.Fatalf("library_sort_by_view 没落盘: %+v", p.LibrarySortByView)
	}
	// 非法排序值必须拒绝且保留原值
	bad := call(t, 612, "prefs.setPrefs", map[string]any{"library_sort": "InvalidSort"})
	if bad.OK {
		t.Fatalf("非法排序值应该被拒绝")
	}
	if got := config.Current().PrefsOf().LibrarySort; got != "DateLastContentAdded" {
		t.Fatalf("非法值不应覆盖原排序, 实得 %q", got)
	}
}

func TestSetUpdateSettings校验代理与忽略版本与清除失败日志(t *testing.T) {
	setup(t)

	// 非法代理 URL 必须拒绝
	for _, bad := range []string{
		"ftp://proxy.example.com",
		"http://proxy.example.com",
		"https://user:pass@proxy.example.com",
		"https://proxy.example.com?x=1",
		"https://proxy.example.com#frag",
		"not-a-url",
	} {
		r := call(t, 701, "prefs.setUpdateSettings", map[string]any{"proxy": bad})
		if r.OK || r.Code != bus.EInvalid {
			t.Fatalf("非法代理 %q 应当被拒(E_INVALID), 实得 ok=%v code=%s msg=%s", bad, r.OK, r.Code, r.Msg)
		}
	}

	// 合法代理（带尾斜杠归一化）+ ignored_version 持久化
	r := call(t, 702, "prefs.setUpdateSettings", map[string]any{
		"proxy":           "https://gh-proxy.com/",
		"ignored_version": "v2.0.0-build105",
	})
	if !r.OK {
		t.Fatalf("合法更新设置保存失败: %s %s", r.Code, r.Msg)
	}
	reloaded, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	p := reloaded.PrefsOf()
	if p.UpdateProxy != "https://gh-proxy.com" {
		t.Fatalf("代理未归一化或未落盘: %q", p.UpdateProxy)
	}
	if p.UpdateIgnoredVersion != "v2.0.0-build105" {
		t.Fatalf("ignored_version 未落盘: %q", p.UpdateIgnoredVersion)
	}

	// 模拟 last-update-error.json 存在，getUpdateSettings 应返回它，clear_last_error 后清除
	if err := os.MkdirAll(paths.UpdateDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	errFile := paths.UpdateDir() + string(os.PathSeparator) + "last-update-error.json"
	if err := os.WriteFile(errFile, []byte(`{"message":"覆盖失败","target_tag":"v2.0.0-build105","rolled_back":true}`), 0o644); err != nil {
		t.Fatal(err)
	}
	g := call(t, 703, "prefs.getUpdateSettings", nil)
	if !g.OK {
		t.Fatalf("getUpdateSettings 失败: %s", g.Msg)
	}
	if g.Data["ignored_version"] != "v2.0.0-build105" {
		t.Fatalf("getUpdateSettings 缺 ignored_version: %v", g.Data)
	}
	if g.Data["last_update_error"] == nil || g.Data["last_update_error"] == "" {
		t.Fatalf("getUpdateSettings 缺 last_update_error: %v", g.Data)
	}

	// 清除忽略与失败标记，并恢复直连
	if r := call(t, 704, "prefs.setUpdateSettings", map[string]any{
		"proxy":            "",
		"ignored_version":  "",
		"clear_last_error": true,
	}); !r.OK {
		t.Fatalf("清除更新设置失败: %s", r.Msg)
	}
	if system.ReadLastUpdateError() != "" {
		t.Fatalf("clear_last_error 未删除失败标记")
	}
	if got := config.Current().PrefsOf(); got.UpdateProxy != "" || got.UpdateIgnoredVersion != "" {
		t.Fatalf("清空代理与忽略版本未生效: %+v", got)
	}
}
