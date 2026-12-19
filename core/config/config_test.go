package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"sync"
	"testing"

	"linplayer/core/paths"
)

// realShapeFixture 是现有 config.json 的**形状**,值全部是占位符。
//
// ★ 红线:真配置里有服务器地址、账号、token。**夹具里一个真值都不许有**
// (AGENTS.md §3.1)。这份夹具只保证「键的形状一致」——
// 而 B1.6 要验的正是「少一个键不会把整份配置读没」。
const realShapeFixture = `{
  "device_id": "PLACEHOLDER-DEVICE-ID",
  "accounts": [
    {"name": "占位服务器", "base_url": "SERVER_URL_PLACEHOLDER", "token": "TOKEN_PLACEHOLDER",
     "user_id": "USER_PLACEHOLDER", "kind": "emby", "lines": [], "ext_domains": []}
  ],
  "active": 0,
  "prefs": {"audio_lang": null, "sub_lang": "chi", "sub_enabled": true,
            "version_regex": "", "sub_regex": "", "audio_regex": ""},
  "danmaku_sources": [],
  "proxy": {"type": "none", "host": "", "port": 0, "username": "", "password": "", "proxy_media": false},
  "sync_trakt": null,
  "sync_bangumi": null,
  "companion_enabled": true,
  "theme": "dark",
  "plugin_sources": [],
  "plugin_official_enabled": true
}`

func withTempRoot(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	paths.SetRoot(dir)
	return dir
}

func TestLoad_文件不存在时返回空配置且不报错(t *testing.T) {
	withTempRoot(t)
	c, err := Load()
	if err != nil {
		t.Fatalf("新装应当无错,得到 %v", err)
	}
	if !c.CompanionEnabled {
		t.Fatalf("默认开的开关应当是 true")
	}
}

// ★★ 这条是本包存在的**全部理由**。
//
// Rust 版栽过:配置文件少一个字段 → 整份反序列化失败 → .ok() 吞掉 →
// unwrap_or_default() 退回空配置 → **用户所有账号一次性消失且不报错**。
// Go 侧缺字段不会失败,但「解析失败时退回空配置」这个错误一模一样致命:
// 下一次保存就把用户的配置覆盖没了。
func TestLoad_文件坏了必须报错而不是返回空配置(t *testing.T) {
	dir := withTempRoot(t)
	if err := os.WriteFile(filepath.Join(dir, "config.json"), []byte(`{"accounts": [`), 0o644); err != nil {
		t.Fatal(err)
	}
	c, err := Load()
	if err == nil {
		t.Fatal("坏文件必须报错")
	}
	if !errors.Is(err, ErrCorrupt) {
		t.Fatalf("应当是 ErrCorrupt,得到 %v", err)
	}
	if c != nil {
		t.Fatal("★ 绝不能返回一个可用的空配置 —— 那会在下次保存时覆盖掉用户的账号")
	}
}

func TestLoad_读得出现有形状的配置(t *testing.T) {
	dir := withTempRoot(t)
	if err := os.WriteFile(filepath.Join(dir, "config.json"), []byte(realShapeFixture), 0o644); err != nil {
		t.Fatal(err)
	}
	c, err := Load()
	if err != nil {
		t.Fatalf("读现有形状的配置不该出错: %v", err)
	}
	if c.DeviceID != "PLACEHOLDER-DEVICE-ID" {
		t.Fatalf("device_id 读错了: %q", c.DeviceID)
	}
	if c.Active == nil || *c.Active != 0 {
		t.Fatalf("active 读错了: %v", c.Active)
	}
	if c.Theme != "dark" {
		t.Fatalf("theme 读错了: %q", c.Theme)
	}
	if len(c.AccountList) == 0 {
		t.Fatal("accounts 应当读得出来,而不是丢掉")
	}
}

// 缺字段不许让整份配置作废 —— 这正是 Rust 版那条注释在讲的事。
func TestLoad_缺字段只丢那一个字段(t *testing.T) {
	dir := withTempRoot(t)
	if err := os.WriteFile(filepath.Join(dir, "config.json"),
		[]byte(`{"theme":"light"}`), 0o644); err != nil {
		t.Fatal(err)
	}
	c, err := Load()
	if err != nil {
		t.Fatalf("缺字段不该报错: %v", err)
	}
	if c.Theme != "light" {
		t.Fatalf("在的那个字段要读到: %q", c.Theme)
	}
}

// ★ 保存不许把「还没移植的功能」的配置抹掉。
// 否则用户看到的是「升级之后我的 XX 设置没了」。
func TestSave_未接的字段原样保留(t *testing.T) {
	dir := withTempRoot(t)
	p := filepath.Join(dir, "config.json")
	if err := os.WriteFile(p, []byte(realShapeFixture), 0o644); err != nil {
		t.Fatal(err)
	}
	c, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	c.Theme = "light"
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}

	b, _ := os.ReadFile(p)
	var m map[string]json.RawMessage
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatalf("保存后的文件必须是合法 JSON: %v", err)
	}
	for _, k := range []string{"accounts", "prefs", "proxy", "danmaku_sources",
		"plugin_sources", "sync_trakt", "sync_bangumi"} {
		if _, ok := m[k]; !ok {
			t.Fatalf("★ 保存把还没移植的键 %q 抹掉了", k)
		}
	}
	if !strings.Contains(string(b), "TOKEN_PLACEHOLDER") {
		t.Fatal("★ accounts 里的内容被吃掉了")
	}
	var got AppConfig
	_ = json.Unmarshal(b, &got)
	if got.Theme != "light" {
		t.Fatalf("改动没落盘: %q", got.Theme)
	}
}

// 原子写:保存过程中不许出现「文件已被截断但还没写完」的窗口。
// 这里只能验最终状态 + 没有残留临时文件 + 权限 0600（非 Windows）。
func TestSave_原子写不留临时文件(t *testing.T) {
	dir := withTempRoot(t)
	c, _ := Load()
	c.Theme = "dark"
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}
	if runtime.GOOS != "windows" {
		st, err := os.Stat(paths.ConfigFile())
		if err != nil {
			t.Fatal(err)
		}
		if st.Mode().Perm() != 0o600 {
			t.Fatalf("config.json 权限应为 0600，实得 %o", st.Mode().Perm())
		}
	}
	ents, _ := os.ReadDir(dir)
	for _, e := range ents {
		if strings.HasPrefix(e.Name(), ".config-") || strings.HasPrefix(e.Name(), ".tmp-") {
			t.Fatalf("留下了临时文件 %s", e.Name())
		}
	}
}

// S-2: 反射收集的 configTypedKeys 与 accountTypedKeys 必须与结构体 JSON tag 严格一致。
func TestTypedKeysMatchesStructTags(t *testing.T) {
	assertExactJSONTags(t, "AppConfig", reflect.TypeOf(AppConfig{}), configTypedKeys)
	assertExactJSONTags(t, "Account", reflect.TypeOf(Account{}), accountTypedKeys)
}

func assertExactJSONTags(t *testing.T, name string, typ reflect.Type, got map[string]bool) {
	t.Helper()
	want := map[string]bool{}
	for i := 0; i < typ.NumField(); i++ {
		tag := typ.Field(i).Tag.Get("json")
		if tag == "" || tag == "-" {
			continue
		}
		if idx := strings.IndexByte(tag, ','); idx >= 0 {
			tag = tag[:idx]
		}
		if tag != "" {
			want[tag] = true
		}
	}
	for k := range want {
		if !got[k] {
			t.Errorf("%s 字段 json tag %q 缺失于 typedKeys", name, k)
		}
	}
	for k := range got {
		if !want[k] {
			t.Errorf("%s typedKeys 含多余键 %q（结构体已无对应 json tag）", name, k)
		}
	}
}

// S-2: 清空 omitempty 顶层字段后 Save + Load 必须保持空值，绝不从 unknown 复活；
// 同时真正未知的未来字段（如 future_key）必须原样保留。
func TestAppConfig_ClearOmitEmptyDoesNotResurrect(t *testing.T) {
	dir := withTempRoot(t)
	initial := `{
  "device_id": "dev-1",
  "theme": "dark",
  "last_exe_path": "C:\\old\\linplayer.exe",
  "companion_enabled": true,
  "accounts": [],
  "prefs": {"sub_enabled": false},
  "danmaku_sources": [{"id": "custom", "url": "https://dm.example"}],
  "proxy": {"type": "http", "host": "127.0.0.1", "port": 7890},
  "sync_trakt": {"access_token": "tok-t"},
  "sync_bangumi": {"access_token": "tok-b"},
  "future_key": {"nested": [1, 2, 3], "flag": true}
}`
	if err := os.WriteFile(filepath.Join(dir, "config.json"), []byte(initial), 0o600); err != nil {
		t.Fatal(err)
	}
	c, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if c.LastExePath == "" || len(c.SyncTrakt) == 0 || len(c.SyncBangumi) == 0 ||
		len(c.Proxy) == 0 || len(c.DanmakuSources) == 0 || len(c.Prefs) == 0 {
		t.Fatalf("前提不成立: 初始字段未完整加载")
	}

	// 清空全部 omitempty 顶层字段
	c.LastExePath = ""
	c.SyncTrakt = nil
	c.SyncBangumi = nil
	c.Proxy = nil
	c.DanmakuSources = nil
	c.Prefs = nil
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}

	// 重新从盘加载校验
	reloaded, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if reloaded.LastExePath != "" {
		t.Fatalf("last_exe_path 复活了: %q", reloaded.LastExePath)
	}
	if reloaded.SyncTrakt != nil {
		t.Fatalf("sync_trakt 复活了: %s", reloaded.SyncTrakt)
	}
	if reloaded.SyncBangumi != nil {
		t.Fatalf("sync_bangumi 复活了: %s", reloaded.SyncBangumi)
	}
	if reloaded.Proxy != nil {
		t.Fatalf("proxy 复活了: %s", reloaded.Proxy)
	}
	if reloaded.DanmakuSources != nil {
		t.Fatalf("danmaku_sources 复活了: %s", reloaded.DanmakuSources)
	}
	if reloaded.Prefs != nil {
		t.Fatalf("prefs 复活了: %s", reloaded.Prefs)
	}

	// 验证磁盘 JSON 确实不包含已清空键，且 future_key 原样保留
	rawBytes, err := os.ReadFile(filepath.Join(dir, "config.json"))
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]json.RawMessage
	if err := json.Unmarshal(rawBytes, &m); err != nil {
		t.Fatal(err)
	}
	for _, k := range []string{"last_exe_path", "sync_trakt", "sync_bangumi", "proxy", "danmaku_sources", "prefs"} {
		if _, exists := m[k]; exists {
			t.Fatalf("已清空键 %q 仍残留在磁盘 JSON 中: %s", k, m[k])
		}
	}
	fk, ok := m["future_key"]
	if !ok {
		t.Fatal("未知字段 future_key 被丢弃")
	}
	var gotFK struct {
		Nested []int `json:"nested"`
		Flag   bool  `json:"flag"`
	}
	if err := json.Unmarshal(fk, &gotFK); err != nil || !gotFK.Flag || len(gotFK.Nested) != 3 {
		t.Fatalf("未知字段 future_key 内容损坏: %s", fk)
	}
}

// S-8: 并发 Update / Save / Snapshot 在 -race 下零竞态、无丢写、无旧快照回盖。
func TestConfig_ConcurrentUpdateSaveSnapshot(t *testing.T) {
	withTempRoot(t)
	c, err := Load()
	if err != nil {
		t.Fatal(err)
	}

	const workers = 16
	const iters = 10
	var wg sync.WaitGroup
	errCh := make(chan error, workers*iters*2)

	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for i := 0; i < iters; i++ {
				if err := Update(func(cfg *AppConfig) error {
					p := cfg.PrefsOf()
					key := fmt.Sprintf("w%d_i%d", id, i)
					p.SourceLines = map[string]string{}
					// 读取现有 map 并追加（全在写锁事务内）
					existing := cfg.PrefsOf().SourceLines
					for k, v := range existing {
						p.SourceLines[k] = v
					}
					p.SourceLines[key] = "line"
					return cfg.SetPrefs(p)
				}); err != nil {
					errCh <- err
					return
				}
				// 并发只读快照 + 修改副本不得污染内部状态
				snap := Snapshot()
				snap.Theme = "mutated-copy"
				_ = snap.PrefsOf()
			}
		}(w)
	}
	for s := 0; s < 4; s++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < iters; i++ {
				if err := c.Save(); err != nil {
					errCh <- err
					return
				}
			}
		}()
	}

	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("并发操作失败: %v", err)
	}

	reloaded, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if reloaded.Theme == "mutated-copy" {
		t.Fatal("修改 Snapshot 副本污染了内部配置")
	}
	gotCount := len(reloaded.PrefsOf().SourceLines)
	if gotCount != workers*iters {
		t.Fatalf("并发 Update 丢写: want=%d got=%d", workers*iters, gotCount)
	}
}

func TestConfig_UpdateBeforeLoadReturnsError(t *testing.T) {
	dir := withTempRoot(t)
	cfgPath := filepath.Join(dir, "config.json")
	orig := `{"accounts":[{"server":"https://keep.example","token":"t","user_id":"u"}]}`
	if err := os.WriteFile(cfgPath, []byte(orig), 0o600); err != nil {
		t.Fatal(err)
	}
	mu.Lock()
	prev := current
	current = nil
	mu.Unlock()
	defer func() {
		mu.Lock()
		current = prev
		mu.Unlock()
	}()

	err := Update(func(c *AppConfig) error {
		c.Theme = "light"
		return nil
	})
	if !errors.Is(err, ErrNotLoaded) {
		t.Fatalf("未加载时 Update 应返回 ErrNotLoaded，实得 %v", err)
	}
	after, _ := os.ReadFile(cfgPath)
	if string(after) != orig {
		t.Fatalf("未加载时 Update 不得覆盖磁盘配置: %s", after)
	}
}

func TestConfig_UpdateErrorDoesNotPersist(t *testing.T) {
	withTempRoot(t)
	c, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	c.Theme = "dark"
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}
	sentinel := errors.New("boom")
	if err := c.Update(func(cfg *AppConfig) error {
		return sentinel
	}); !errors.Is(err, sentinel) {
		t.Fatalf("应原样透传回调错误，实得 %v", err)
	}
	reloaded, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if reloaded.Theme != "dark" {
		t.Fatalf("失败的 Update 不应改变已落盘状态: %q", reloaded.Theme)
	}
}
