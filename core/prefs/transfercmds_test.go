package prefs

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"linplayer/core/config"
)

func TestBackupExport_SettingsOnlyReturnsWarningAndStrippedSecrets(t *testing.T) {
	setup(t)
	err := config.Current().Update(func(c *config.AppConfig) error {
		c.AccountList = []config.Account{{Server: "https://emby.example", Token: "tok-1", UserID: "u1", UserName: "alice"}}
		c.SyncTrakt = json.RawMessage(`{"access_token":"trakt-tok","refresh_token":"trakt-ref"}`)
		c.SyncBangumi = json.RawMessage(`{"access_token":"bgm-tok","refresh_token":"bgm-ref"}`)
		c.SetProxyConf(config.ProxyConfig{Type: "http", Host: "127.0.0.1", Port: 7890, Username: "u", Password: "p", ProxyMedia: true})
		p := config.DefaultPrefs()
		p.CalendarUnlockOrder = "order-123"
		ai := config.DefaultAITranslatePrefs()
		ai.APIKey = "sk-secret"
		p.AITranslate = &ai
		_ = c.SetPrefs(p)
		c.DanmakuSources = json.RawMessage(`[{"id":"uhd-builtin","name":"UHD","api_url":"https://u.example/api/v1/danmu/tok"}]`)
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}

	r := call(t, 9101, "prefs.backupExport", map[string]any{
		"accounts": false,
		"settings": true,
	})
	if !r.OK {
		t.Fatalf("backupExport 失败: %s %s", r.Code, r.Msg)
	}
	warning, _ := r.Data["warning"].(string)
	if warning == "" {
		t.Fatal("withAccounts=false 时也必须返回 warning")
	}
	stripped, _ := r.Data["stripped_secrets"].([]any)
	if len(stripped) != 6 {
		t.Fatalf("期望剥离 6 类敏感凭据，实得 %v", stripped)
	}
	content, _ := r.Data["content"].(string)
	for _, secret := range []string{"trakt-tok", "bgm-tok", "sk-secret", "order-123", "/api/v1/danmu/"} {
		if strings.Contains(content, secret) {
			t.Fatalf("导出的内容中残留敏感值 %q", secret)
		}
	}

	// withAccounts=true 返回敏感警示且不剥离
	rFull := call(t, 9102, "prefs.backupExport", map[string]any{
		"accounts": true,
		"settings": true,
	})
	if !rFull.OK {
		t.Fatalf("full backupExport 失败: %s %s", rFull.Code, rFull.Msg)
	}
	fullWarn, _ := rFull.Data["warning"].(string)
	fullStripped, _ := rFull.Data["stripped_secrets"].([]any)
	if !strings.Contains(fullWarn, "凭据") || len(fullStripped) != 0 {
		t.Fatalf("完整导出返回异常: warning=%q stripped=%v", fullWarn, fullStripped)
	}
}

func TestBackupImport_RejectsOversizedFile(t *testing.T) {
	setup(t)
	bigPath := filepath.Join(t.TempDir(), "huge.lpbak")
	f, err := os.Create(bigPath)
	if err != nil {
		t.Fatal(err)
	}
	if err := f.Truncate(config.MaxBackupFileBytes + 1); err != nil {
		_ = f.Close()
		t.Fatal(err)
	}
	_ = f.Close()

	r := call(t, 9103, "prefs.backupPreview", map[string]any{"path": bigPath})
	if r.OK {
		t.Fatal("超过 16MB 的备份文件应当被拒收")
	}
}

func TestBackupImport_PreviewAndSectionsAndAnchorActive(t *testing.T) {
	setup(t)
	err := config.Current().Update(func(c *config.AppConfig) error {
		zero := 0
		c.Active = &zero
		c.Theme = "dark"
		c.CompanionEnabled = true
		c.AccountList = []config.Account{{Server: "https://keep.example", Token: "t1", UserID: "u1", UserName: "keep", Name: "保留服"}}
		c.Prefs = json.RawMessage(`{"default_speed":1.25,"sub_scale":1.0}`)
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}

	// 构造一份含 1 个新账号与主题/偏好/代理的备份
	other := &config.AppConfig{
		Theme:            "light",
		CompanionEnabled: false,
		AccountList:      []config.Account{{Server: "https://new.example", Token: "t2", UserID: "u2", UserName: "new", Name: "新服"}},
		Prefs:            json.RawMessage(`{"sub_scale":2.0}`),
		Proxy:            json.RawMessage(`{"type":"http","host":"127.0.0.1","port":8888,"proxy_media":true}`),
	}
	data, err := config.EncodeBackup(other, 1700000000, true, true)
	if err != nil {
		t.Fatal(err)
	}

	prev := call(t, 9104, "prefs.backupPreview", map[string]any{"content": string(data)})
	if !prev.OK {
		t.Fatalf("backupPreview 失败: %s %s", prev.Code, prev.Msg)
	}
	if prev.Data["has_accounts"] != true || prev.Data["accounts"] != float64(1) {
		t.Fatalf("preview 账号字段异常: %+v", prev.Data)
	}
	names, _ := prev.Data["account_names"].([]any)
	if len(names) != 1 || names[0] != "新服" {
		t.Fatalf("preview account_names 异常: %+v", names)
	}
	for _, k := range []string{"has_prefs", "has_proxy", "has_companion", "has_theme"} {
		if prev.Data[k] != true {
			t.Fatalf("preview %s 应为 true，实得 %+v", k, prev.Data)
		}
	}

	// 仅导入账号与偏好，不导入主题/遥控器/代理
	imp := call(t, 9105, "prefs.backupImport", map[string]any{
		"content":  string(data),
		"accounts": true,
		"settings": true,
		"sections": map[string]any{
			"theme":     false,
			"companion": false,
			"proxy":     false,
		},
	})
	if !imp.OK {
		t.Fatalf("backupImport 失败: %s %s", imp.Code, imp.Msg)
	}
	if imp.Data["imported"] != float64(1) || imp.Data["total"] != float64(2) || imp.Data["settings_restored"] != true {
		t.Fatalf("import 返回异常: %+v", imp.Data)
	}

	snap := config.Snapshot()
	if snap.ActiveAccount() == nil || snap.ActiveAccount().Server != "https://keep.example" {
		t.Fatalf("Active 锚定失败: %+v", snap.ActiveAccount())
	}
	if snap.Theme != "dark" || !snap.CompanionEnabled {
		t.Fatalf("未勾选的 theme/companion 不应被覆盖: theme=%q companion=%v", snap.Theme, snap.CompanionEnabled)
	}
	if snap.ProxyConf().Enabled() {
		t.Fatalf("未勾选的 proxy 不应被覆盖: %+v", snap.ProxyConf())
	}
	if snap.PrefsOf().SubScale != 2.0 || snap.PrefsOf().DefaultSpeed != 1.25 {
		t.Fatalf("prefs 未执行字段级 merge: %+v", snap.PrefsOf())
	}
}
