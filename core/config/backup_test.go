package config

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func backupCfg() *AppConfig {
	c := &AppConfig{
		DeviceID: "这台机器的身份", Theme: "dark", CompanionEnabled: true,
		AccountList: []Account{{
			Server: "https://例子.invalid", UserName: "u1",
			Token: "tok-1", UserID: "uid-1",
		}},
	}
	zero := 0
	c.Active = &zero
	p := DefaultPrefs()
	p.SubScale, p.DefaultSpeed = 1.6, 1.25
	_ = c.SetPrefs(p)
	return c
}

// ☠ **device_id 和 active 不许进备份**。两台机器顶着同一个 device_id 连同一台 Emby
// 会话会互相踢,而报出来的是「一登录另一台就掉线」—— 谁也想不到是备份带的。
func Test备份_不带机器身份(t *testing.T) {
	b, err := EncodeBackup(backupCfg(), 100, true, true)
	if err != nil {
		t.Fatalf("编码失败:%v", err)
	}
	s := string(b)
	if strings.Contains(s, "这台机器的身份") {
		t.Fatalf("备份里带上了 device_id:%s", s)
	}
	if strings.Contains(s, `"active"`) {
		t.Fatalf("备份里带上了 active 下标(合并之后它指的不是同一台服务器了):%s", s)
	}
}

// 容器**必须和二维码那条路一模一样** —— 第三方播放器的互通全靠这一点。
// 多出来的只能是 linplayer_settings 这一个键。
func Test备份_容器和二维码同一个形状(t *testing.T) {
	b, _ := EncodeBackup(backupCfg(), 100, true, true)
	var m map[string]any
	if json.Unmarshal(b, &m) != nil {
		t.Fatal("备份不是合法 JSON")
	}
	for _, k := range []string{"from", "version", "export_time", "configs", "_key"} {
		if _, ok := m[k]; !ok {
			t.Fatalf("缺 CommonConfig 容器的 %q 键,第三方就解不开了:%v", m, k)
		}
	}
	for k := range m {
		switch k {
		case "from", "version", "export_time", "configs", "_key", backupSettingsKey:
		default:
			t.Fatalf("多了一个第三方不认识的顶层键 %q", k)
		}
	}
	if m["from"] != transferClient {
		t.Fatalf("from 该是 %q,实得 %v", transferClient, m["from"])
	}
}

// 明文凭据**不许直接躺在文件里**。加密只是混淆级,但至少不能是明文。
func Test备份_凭据不是明文(t *testing.T) {
	b, _ := EncodeBackup(backupCfg(), 100, true, true)
	if strings.Contains(string(b), "tok-1") {
		t.Fatalf("token 明文躺在备份里了:%s", b)
	}
}

// 「只导设置不导账号」这一档要真的不带任何凭据 —— 它就是为「把设置发给别人」造的。
func Test备份_只导设置时一个账号都没有(t *testing.T) {
	b, _ := EncodeBackup(backupCfg(), 100, false, true)
	container, err := DecodeBackup(b)
	if err != nil {
		t.Fatalf("解不开:%v", err)
	}
	if p := PreviewBackup(container); p.Accounts != 0 {
		t.Fatalf("只导设置却带了 %d 个账号", p.Accounts)
	}
	if !PreviewBackup(container).HasSettings {
		t.Fatal("说好的设置没带上")
	}
}

// 一整圈:导出 → 解析 → 还原到一台干净的机器上。
func Test备份_导出再导入一圈下来值还在(t *testing.T) {
	b, _ := EncodeBackup(backupCfg(), 100, true, true)
	container, err := DecodeBackup(b)
	if err != nil {
		t.Fatalf("解不开:%v", err)
	}
	fresh := &AppConfig{DeviceID: "另一台机器"}
	n, restored := ApplyBackup(fresh, container, true, true)
	if n != 1 || !restored {
		t.Fatalf("还原结果不对:账号 %d 设置 %v", n, restored)
	}
	if fresh.DeviceID != "另一台机器" {
		t.Fatalf("还原把这台机器的 device_id 覆盖掉了:%q", fresh.DeviceID)
	}
	if len(fresh.AccountList) != 1 || fresh.AccountList[0].Token != "tok-1" {
		t.Fatalf("账号没还原回来:%+v", fresh.AccountList)
	}
	if fresh.Theme != "dark" || !fresh.CompanionEnabled {
		t.Fatalf("设置没还原回来:theme=%q companion=%v", fresh.Theme, fresh.CompanionEnabled)
	}
	if got := fresh.PrefsOf(); got.SubScale != 1.6 || got.DefaultSpeed != 1.25 {
		t.Fatalf("偏好没还原回来:%+v", got)
	}
}

// ☠ 导入是**合并不是覆盖**:这台机器上已经加好的服务器不许被抹掉。
func Test备份_导入是合并(t *testing.T) {
	b, _ := EncodeBackup(backupCfg(), 100, true, true)
	container, _ := DecodeBackup(b)
	mine := &AppConfig{AccountList: []Account{{Server: "https://我自己的.invalid", UserName: "me"}}}
	ApplyBackup(mine, container, true, true)
	if len(mine.AccountList) != 2 {
		t.Fatalf("合并之后该有 2 台,实得 %d:%+v", len(mine.AccountList), mine.AccountList)
	}
}

// 跨设备还原时,指向**另一台机器路径**的那几个偏好要摘掉。
// 留着的表现:设置页上明明写着一个外部播放器路径,点了没反应。
func Test备份_死路径要摘掉而活的要留下(t *testing.T) {
	alive := filepath.Join(t.TempDir(), "字体.ttf")
	if err := os.WriteFile(alive, []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	raw := json.RawMessage(`{"ui_font":` + quote(alive) +
		`,"external_player":"D:\\不存在的\\播放器.exe","default_speed":1.5}`)
	got := dropDeadPaths(raw)
	var m map[string]any
	if json.Unmarshal(got, &m) != nil {
		t.Fatalf("摘完不是合法 JSON:%s", got)
	}
	if _, ok := m["external_player"]; ok {
		t.Fatalf("指向不存在路径的 external_player 该摘掉:%s", got)
	}
	if m["ui_font"] != alive {
		t.Fatalf("路径还在的 ui_font 不该摘 —— 还原到同一台机器时它是对的:%s", got)
	}
	if m["default_speed"] != 1.5 {
		t.Fatalf("不相干的偏好被动了:%s", got)
	}
}

func quote(s string) string {
	b, _ := json.Marshal(s)
	return string(b)
}

// 用户把出码时复制的那段文本存成 .txt 再来导入 —— 这完全会发生,
// 而报「不是备份文件」帮不了他。
func Test备份_也认二维码那种字符串(t *testing.T) {
	qr := EncodeTransfer(backupCfg().AccountList, 100)
	container, err := DecodeBackup([]byte("  " + qr + "\n"))
	if err != nil {
		t.Fatalf("二维码文本该也认:%v", err)
	}
	if PreviewBackup(container).Accounts != 1 {
		t.Fatalf("从二维码文本里没解出账号")
	}
}

func TestEncodeBackup_SettingsOnlyStripsAll6Secrets(t *testing.T) {
	c := backupCfg()
	c.SyncTrakt = json.RawMessage(`{"access_token":"trakt-access-secret","refresh_token":"trakt-refresh-secret"}`)
	c.SyncBangumi = json.RawMessage(`{"access_token":"bgm-access-secret","refresh_token":"bgm-refresh-secret"}`)
	c.SetProxyConf(ProxyConfig{
		Type: "http", Host: "127.0.0.1", Port: 7890,
		Username: "proxy-user-secret", Password: "proxy-pass-secret", ProxyMedia: true,
	})
	p := DefaultPrefs()
	p.CalendarUnlockOrder = "afdian-order-secret-999"
	ai := DefaultAITranslatePrefs()
	ai.APIKey = "sk-ai-key-secret"
	p.AITranslate = &ai
	p.SubScale = 1.8
	_ = c.SetPrefs(p)
	c.DanmakuSources = json.RawMessage(`[
		{"id":"uhd-builtin","name":"UHD","api_url":"https://uhd.example/api/v1/danmu/uhd-tok-secret"},
		{"id":"custom-path","name":"Path","api_url":"https://danmu.example/api/v1/danmu/path-tok-secret"},
		{"id":"custom-query","name":"Query","api_url":"https://danmu.example/search?token=query-tok-secret"},
		{"id":"public","name":"公共源","api_url":"https://public.danmu.example"}
	]`)

	// 1. withAccounts=false：必须剥离全部 6 类凭据
	shareBytes, stripped, err := EncodeBackupWithReport(c, 100, false, true)
	if err != nil {
		t.Fatalf("仅设置导出失败: %v", err)
	}
	shareStr := string(shareBytes)
	for _, secret := range []string{
		"trakt-access-secret", "trakt-refresh-secret",
		"bgm-access-secret", "bgm-refresh-secret",
		"proxy-user-secret", "proxy-pass-secret",
		"sk-ai-key-secret",
		"afdian-order-secret-999",
		"uhd-builtin", "uhd-tok-secret", "path-tok-secret", "query-tok-secret",
		"/api/v1/danmu/",
	} {
		if strings.Contains(shareStr, secret) {
			t.Fatalf("仅导出设置泄露了敏感内容 %q:\n%s", secret, shareStr)
		}
	}
	// 非敏感设置必须保留
	if !strings.Contains(shareStr, `"127.0.0.1"`) || !strings.Contains(shareStr, `"https://public.danmu.example"`) || !strings.Contains(shareStr, `"sub_scale":1.8`) {
		// 缩进后 JSON 嵌套为字符串或对象，再解析校验
		var m map[string]any
		_ = json.Unmarshal(shareBytes, &m)
		stBytes, _ := json.Marshal(m[backupSettingsKey])
		var st backupSettings
		_ = json.Unmarshal(stBytes, &st)
		pc := ParseProxy(st.Proxy)
		if pc.Host != "127.0.0.1" || pc.Port != 7890 || pc.Username != "" || pc.Password != "" {
			t.Fatalf("代理脱敏结果异常: %+v", pc)
		}
		if !strings.Contains(string(st.DanmakuSources), "https://public.danmu.example") {
			t.Fatalf("公共弹幕源不应被误删: %s", st.DanmakuSources)
		}
		if !strings.Contains(string(st.Prefs), "1.8") {
			t.Fatalf("非敏感偏好 sub_scale 不应丢失: %s", st.Prefs)
		}
	}
	gotStripped := map[string]bool{}
	for _, k := range stripped {
		gotStripped[k] = true
	}
	for _, want := range []string{
		"trakt_token", "bangumi_token", "proxy_credentials",
		"ai_api_key", "calendar_unlock_order", "uhd_danmaku_token",
	} {
		if !gotStripped[want] {
			t.Fatalf("stripped_secrets 缺少 %q，实得 %v", want, stripped)
		}
	}

	// 2. withAccounts=true：完整保留凭据且 stripped 为空
	fullBytes, fullStripped, err := EncodeBackupWithReport(c, 100, true, true)
	if err != nil {
		t.Fatalf("完整导出失败: %v", err)
	}
	if len(fullStripped) != 0 {
		t.Fatalf("完整导出不应剥离凭据，实得 %v", fullStripped)
	}
	fullStr := string(fullBytes)
	for _, want := range []string{"trakt-access-secret", "bgm-access-secret", "sk-ai-key-secret", "afdian-order-secret-999"} {
		if !strings.Contains(fullStr, want) {
			t.Fatalf("完整导出缺少设置段凭据 %q", want)
		}
	}
}

func TestVerifyNoLeakedSecrets_DetectsLeak(t *testing.T) {
	bad := []byte(`{"linplayer_settings":{"sync_trakt":{"access_token":"leak"}}}`)
	if err := VerifyNoLeakedSecrets(bad); err == nil {
		t.Fatal("应当拦截残留的 access_token")
	}
	badDanmu := []byte(`{"api_url":"https://u.example/api/v1/danmu/abc123"}`)
	if err := VerifyNoLeakedSecrets(badDanmu); err == nil {
		t.Fatal("应当拦截残留的 /api/v1/danmu/ 路径")
	}
}

func TestApplyBackup_NoBlindOverwriteAndAnchorActive(t *testing.T) {
	remark := "本地主力"
	accA := Account{Server: "https://a.example", Token: "tok-a", UserID: "u1", UserName: "a", Name: "服A", Remark: &remark}
	accA.SetRestValue("uhd_mode", "anime")
	accB := Account{Server: "https://b.example", Token: "tok-b", UserID: "u2", UserName: "b", Name: "服B"}

	idxB := 1
	local := &AppConfig{
		Theme:            "dark",
		CompanionEnabled: true,
		AccountList:      []Account{accA, accB},
		Active:           &idxB,
		Prefs:            json.RawMessage(`{"default_speed":1.25,"local_only_key":"keep-me","sub_scale":1.5}`),
		DanmakuSources:   json.RawMessage(`[{"id":"d1","name":"D1","api_url":"https://d1.example"}]`),
		Proxy:            json.RawMessage(`{"type":"http","host":"127.0.0.1","port":7890}`),
		SyncTrakt:        json.RawMessage(`{"access_token":"keep-trakt"}`),
		SyncBangumi:      json.RawMessage(`{"access_token":"keep-bgm"}`),
	}

	// 构造一份旧/残缺备份：
	// - 缺 companion_enabled
	// - proxy / sync_trakt / sync_bangumi / danmaku_sources 显式为 JSON null
	// - prefs 仅含 sub_scale=2.0
	// - 账号列表包含同服（大小写+尾斜杠变体）且缺少 remark/uhd_mode，外加一台新服务器
	incA := Account{Server: "https://A.Example/", Token: "tok-a-new", UserID: "u1", UserName: "a-new"}
	incC := Account{Server: "https://c.example", Token: "tok-c", UserID: "u3", UserName: "c"}
	container := buildContainer([]Account{incA, incC}, 200)
	container[backupSettingsKey] = json.RawMessage(`{
		"prefs": {"sub_scale": 2.0},
		"proxy": null,
		"danmaku_sources": null,
		"sync_trakt": null,
		"sync_bangumi": null
	}`)

	p := PreviewBackup(container)
	if !p.HasAccounts || p.Accounts != 2 || len(p.AccountNames) != 2 {
		t.Fatalf("PreviewBackup 账号信息异常: %+v", p)
	}
	if !p.HasPrefs || p.HasProxy || p.HasDanmaku || p.HasSyncAccounts || p.HasCompanion || p.HasTheme {
		t.Fatalf("PreviewBackup 各段存在性异常: %+v", p)
	}

	res := ApplyBackupWithSections(local, container, true, true, BackupSections{})
	if res.Imported != 2 || !res.SettingsRestored {
		t.Fatalf("ApplyBackup 结果异常: %+v", res)
	}
	if !local.CompanionEnabled {
		t.Fatal("缺 companion_enabled 时不应静默关闭本地遥控器")
	}
	if local.Theme != "dark" {
		t.Fatalf("缺 theme 时不应覆盖本地主题: %q", local.Theme)
	}
	if !strings.Contains(string(local.Proxy), "7890") {
		t.Fatalf("JSON null 不应清空本地代理: %s", local.Proxy)
	}
	if !strings.Contains(string(local.SyncTrakt), "keep-trakt") || !strings.Contains(string(local.SyncBangumi), "keep-bgm") {
		t.Fatalf("JSON null 不应清空本地同步账号: trakt=%s bgm=%s", local.SyncTrakt, local.SyncBangumi)
	}
	if !strings.Contains(string(local.DanmakuSources), "https://d1.example") {
		t.Fatalf("JSON null 不应清空本地弹幕源: %s", local.DanmakuSources)
	}

	// Prefs 段级 merge：sub_scale 更新，local_only_key 与 default_speed 保留
	var prefsMap map[string]any
	if err := json.Unmarshal(local.Prefs, &prefsMap); err != nil {
		t.Fatal(err)
	}
	if prefsMap["sub_scale"] != 2.0 || prefsMap["default_speed"] != 1.25 || prefsMap["local_only_key"] != "keep-me" {
		t.Fatalf("Prefs 未执行字段级 merge: %s", local.Prefs)
	}

	// 账号原位合并与元数据/rest 保留 + Active 锚定
	if len(local.AccountList) != 3 {
		t.Fatalf("合并后应有 3 台账号，实得 %d", len(local.AccountList))
	}
	if local.ActiveAccount() == nil || local.ActiveAccount().Server != "https://b.example" {
		t.Fatalf("合并后 Active 锚定漂移: active=%v acc=%+v", local.Active, local.ActiveAccount())
	}
	gotA := local.AccountList[0]
	if gotA.Token != "tok-a-new" || gotA.Name != "服A" || gotA.Remark == nil || *gotA.Remark != "本地主力" {
		t.Fatalf("同服原位合并失败: %+v", gotA)
	}
	var uhdMode string
	_ = json.Unmarshal(gotA.RestValue("uhd_mode"), &uhdMode)
	if uhdMode != "anime" {
		t.Fatalf("旧备份缺少 uhd_mode 不应抹掉本地值，实得 %q", uhdMode)
	}
}

func TestApplyBackupWithSections_GranularSelection(t *testing.T) {
	local := &AppConfig{
		Theme:            "dark",
		CompanionEnabled: true,
		Prefs:            json.RawMessage(`{"sub_scale":1.0}`),
		Proxy:            json.RawMessage(`{"type":"none","proxy_media":true}`),
	}
	container := buildContainer(nil, 200)
	container[backupSettingsKey] = json.RawMessage(`{
		"theme": "light",
		"companion_enabled": false,
		"prefs": {"sub_scale": 2.0},
		"proxy": {"type": "http", "host": "10.0.0.1", "port": 8080}
	}`)

	onlyProxy := true
	off := false
	res := ApplyBackupWithSections(local, container, false, true, BackupSections{
		Theme:     &off,
		Companion: &off,
		Prefs:     &off,
		Proxy:     &onlyProxy,
	})
	if !res.SettingsRestored {
		t.Fatal("勾选了 proxy，SettingsRestored 应为 true")
	}
	if local.Theme != "dark" || !local.CompanionEnabled || !strings.Contains(string(local.Prefs), "1.0") {
		t.Fatalf("未勾选的段不应被修改: theme=%q companion=%v prefs=%s", local.Theme, local.CompanionEnabled, local.Prefs)
	}
	if !strings.Contains(string(local.Proxy), "10.0.0.1") {
		t.Fatalf("勾选的 proxy 应被导入: %s", local.Proxy)
	}
}
