package config

//
// 备份与还原 —— 一个文件装走「服务器 + 设置」,PC 和手机互通(用户 2026-09-08)。
//
// 容器**就是** transfer.go 那个 Richasy/Rodel CommonConfig 容器,一个字节都没改:
// `{from, version, export_time, configs[], _key}`。备份文件只是把它写成明文 JSON
// (不 gzip、不加前缀,因为文件不用塞进二维码),另外多挂一个
// `linplayer_settings` 段装我们自己的设置。
//
// ★ **另起一套格式是最容易的错**。共用容器换来的是:任何已经能读 CommonConfig
//   的第三方播放器,把我们的备份文件当配置文件喂进去就能拿到服务器和凭据 ——
//   它只要无视那个多出来的 `linplayer_settings` 键。格式文档见
//   docs/backup-format.md。
//
// ☠ **文件里带着 token 和密码**,而加密是混淆级(密钥随文件走)。
//   UI 必须显示这句警示 —— 用户会把备份文件发到群里。

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	"regexp"
	"strings"
)

// backupSettingsKey 设置段挂在容器里的键名。
//
// ★ 名字带 `linplayer` 前缀是**故意**的:第三方实现按未知键忽略处理,
// 前缀让它一眼看出这是谁家的扩展,不会去猜。
const backupSettingsKey = "linplayer_settings"

// backupSettings 备份里带走的设置。
//
// ☠ **device_id 和 active 不在里面,这是有理由的**:
//   - device_id 是这台机器的身份。两台机器顶着同一个 id 连同一台 Emby,
//     会话会互相踢掉,而报出来的是「一登录另一台就掉线」,谁也想不到是备份带的。
//   - active 是账号列表的**下标**。导入是合并不是覆盖,合并之后同一个下标
//     指的不是同一台服务器了。
//
// Theme / CompanionEnabled 使用指针类型，区分「字段未携带」与「显式设为 false/空串」，
// 防止老备份缺少 companion_enabled 时静默关掉电视扫码遥控。
type backupSettings struct {
	Theme            *string         `json:"theme,omitempty"`
	CompanionEnabled *bool           `json:"companion_enabled,omitempty"`
	Prefs            json.RawMessage `json:"prefs,omitempty"`
	DanmakuSources   json.RawMessage `json:"danmaku_sources,omitempty"`
	Proxy            json.RawMessage `json:"proxy,omitempty"`
	SyncTrakt        json.RawMessage `json:"sync_trakt,omitempty"`
	SyncBangumi      json.RawMessage `json:"sync_bangumi,omitempty"`
	SyncDucklog      json.RawMessage `json:"sync_ducklog,omitempty"`
}

// BackupSections 细粒度导入勾选项。未传字段默认跟随 legacy 的 accounts/settings 布尔。
type BackupSections struct {
	Accounts       *bool `json:"accounts,omitempty"`
	Prefs          *bool `json:"prefs,omitempty"`
	DanmakuSources *bool `json:"danmaku_sources,omitempty"`
	Proxy          *bool `json:"proxy,omitempty"`
	SyncAccounts   *bool `json:"sync_accounts,omitempty"`
	Companion      *bool `json:"companion,omitempty"`
	Theme          *bool `json:"theme,omitempty"`
}

func (s BackupSections) resolve(withAccounts, withSettings bool) resolvedSections {
	pick := func(p *bool, def bool) bool {
		if p != nil {
			return *p
		}
		return def
	}
	return resolvedSections{
		accounts:       pick(s.Accounts, withAccounts),
		prefs:          pick(s.Prefs, withSettings),
		danmakuSources: pick(s.DanmakuSources, withSettings),
		proxy:          pick(s.Proxy, withSettings),
		syncAccounts:   pick(s.SyncAccounts, withSettings),
		companion:      pick(s.Companion, withSettings),
		theme:          pick(s.Theme, withSettings),
	}
}

type resolvedSections struct {
	accounts       bool
	prefs          bool
	danmakuSources bool
	proxy          bool
	syncAccounts   bool
	companion      bool
	theme          bool
}

var (
	uhdDanmuPathRe   = regexp.MustCompile(`(?i)/api/v1/danmu/[^/?#]+`)
	secretKeyCheckRe = regexp.MustCompile(`(?i)"(access_token|refresh_token|api_key|calendar_unlock_order)"\s*:\s*"[^"]+"`)
)

// isNonEmptyJSON 判断原始 JSON 在去除空白后是否非空且不为 null。
func isNonEmptyJSON(raw json.RawMessage) bool {
	trimmed := bytes.TrimSpace(raw)
	return len(trimmed) > 0 && !bytes.Equal(trimmed, []byte("null"))
}

// hasURLCredential 判断弹幕源 URL 是否携带 query 凭据参数或 userinfo。
func hasURLCredential(rawURL string) bool {
	s := strings.TrimSpace(rawURL)
	if s == "" {
		return false
	}
	if uhdDanmuPathRe.MatchString(s) {
		return true
	}
	u, err := url.Parse(s)
	if err != nil {
		return false
	}
	if u.User != nil {
		return true
	}
	q := u.Query()
	for k, vals := range q {
		lk := strings.ToLower(k)
		if lk == "token" || lk == "key" || lk == "api_key" || lk == "authorization" {
			for _, v := range vals {
				if strings.TrimSpace(v) != "" {
					return true
				}
			}
		}
	}
	return false
}

// SanitizeSettingsForShare 在「仅导出设置」时彻底剥离 6 类敏感凭据，
// 返回脱敏后的设置与实际被剥离的凭据类别列表：
//  1. trakt_token
//  2. bangumi_token
//  3. proxy_credentials
//  4. ai_api_key
//  5. calendar_unlock_order
//  6. uhd_danmaku_token
func SanitizeSettingsForShare(st backupSettings) (backupSettings, []string) {
	out := st
	var stripped []string

	// ① Trakt Token
	if isNonEmptyJSON(out.SyncTrakt) {
		out.SyncTrakt = nil
		stripped = append(stripped, "trakt_token")
	}
	if isNonEmptyJSON(out.SyncDucklog) {
		out.SyncDucklog = nil
		stripped = append(stripped, "ducklog_token")
	}

	// ② Bangumi Token
	if isNonEmptyJSON(out.SyncBangumi) {
		out.SyncBangumi = nil
		stripped = append(stripped, "bangumi_token")
	}

	// ③ 代理账密（保留非敏感 type / host / port / proxy_media）
	if isNonEmptyJSON(out.Proxy) {
		var pm map[string]json.RawMessage
		if json.Unmarshal(out.Proxy, &pm) == nil && pm != nil {
			removed := false
			for _, k := range []string{"username", "password"} {
				if raw, ok := pm[k]; ok && isNonEmptyJSON(raw) {
					var s string
					if json.Unmarshal(raw, &s) == nil && s != "" {
						pm[k] = json.RawMessage(`""`)
						removed = true
					}
				}
			}
			if removed {
				if nb, err := json.Marshal(pm); err == nil {
					out.Proxy = nb
				}
				stripped = append(stripped, "proxy_credentials")
			}
		}
	}

	// ④ AI API Key 与 ⑤ 爱发电订单号
	if isNonEmptyJSON(out.Prefs) {
		var pm map[string]json.RawMessage
		if json.Unmarshal(out.Prefs, &pm) == nil && pm != nil {
			prefsChanged := false

			if rawAI, ok := pm["ai_translate"]; ok && isNonEmptyJSON(rawAI) {
				var aiMap map[string]json.RawMessage
				if json.Unmarshal(rawAI, &aiMap) == nil && aiMap != nil {
					if rawKey, ok := aiMap["api_key"]; ok && isNonEmptyJSON(rawKey) {
						var k string
						if json.Unmarshal(rawKey, &k) == nil && strings.TrimSpace(k) != "" {
							delete(aiMap, "api_key")
							if nb, err := json.Marshal(aiMap); err == nil {
								pm["ai_translate"] = nb
							}
							prefsChanged = true
							stripped = append(stripped, "ai_api_key")
						}
					}
				}
			}

			if rawOrder, ok := pm["calendar_unlock_order"]; ok && isNonEmptyJSON(rawOrder) {
				var order string
				if json.Unmarshal(rawOrder, &order) == nil && strings.TrimSpace(order) != "" {
					delete(pm, "calendar_unlock_order")
					prefsChanged = true
					stripped = append(stripped, "calendar_unlock_order")
				} else if err := json.Unmarshal(rawOrder, &order); err != nil {
					delete(pm, "calendar_unlock_order")
					prefsChanged = true
					stripped = append(stripped, "calendar_unlock_order")
				}
			}

			if prefsChanged {
				if nb, err := json.Marshal(pm); err == nil {
					out.Prefs = nb
				}
			}
		}
	}

	// ⑥ UHD 弹幕源 URL Token 或带凭据的内置/自定义源
	if isNonEmptyJSON(out.DanmakuSources) {
		var arr []json.RawMessage
		if json.Unmarshal(out.DanmakuSources, &arr) == nil && arr != nil {
			kept := make([]json.RawMessage, 0, len(arr))
			removed := false
			for _, item := range arr {
				var m map[string]any
				if json.Unmarshal(item, &m) != nil || m == nil {
					kept = append(kept, item)
					continue
				}
				id, _ := m["id"].(string)
				apiURL, _ := m["api_url"].(string)
				tok, _ := m["token"].(string)
				appSecret, _ := m["app_secret"].(string)
				if id == "uhd-builtin" || hasURLCredential(apiURL) || strings.TrimSpace(tok) != "" || strings.TrimSpace(appSecret) != "" {
					removed = true
					continue
				}
				kept = append(kept, item)
			}
			if removed {
				if nb, err := json.Marshal(kept); err == nil {
					out.DanmakuSources = nb
				}
				stripped = append(stripped, "uhd_danmaku_token")
			}
		}
	}

	return out, stripped
}

// VerifyNoLeakedSecrets 对「仅导出设置」的输出 JSON 执行二次断言扫描，
// 防止未来新增敏感字段漏改导致意外外泄。
func VerifyNoLeakedSecrets(payload []byte) error {
	if m := secretKeyCheckRe.FindSubmatch(payload); len(m) > 1 {
		return fmt.Errorf("导出脱敏自检失败：检测到残留敏感字段 %s", string(m[1]))
	}
	if uhdDanmuPathRe.Match(payload) {
		return fmt.Errorf("导出脱敏自检失败：检测到残留 /api/v1/danmu/ 令牌路径")
	}
	return nil
}

// EncodeBackup 出一份备份文件的内容。
//
// `withAccounts=false` = 只备份设置,不带任何凭据 —— 想把自己的设置发给别人时用的
// 那一档。没有这一档的话,「分享我的设置」这件事只能靠手抄。
func EncodeBackup(c *AppConfig, exportTimeUnix int64, withAccounts, withSettings bool) ([]byte, error) {
	b, _, err := EncodeBackupWithReport(c, exportTimeUnix, withAccounts, withSettings)
	return b, err
}

// EncodeBackupWithReport 出一份备份文件内容，并返回被自动剥离的敏感凭据类别。
func EncodeBackupWithReport(c *AppConfig, exportTimeUnix int64, withAccounts, withSettings bool) ([]byte, []string, error) {
	snap := c.Snapshot()
	accounts := snap.AccountList
	if !withAccounts {
		accounts = nil
	}
	container := buildContainer(accounts, exportTimeUnix)
	var stripped []string
	if withSettings {
		theme := snap.Theme
		companion := snap.CompanionEnabled
		st := backupSettings{
			Theme:            &theme,
			CompanionEnabled: &companion,
			Prefs:            snap.Prefs,
			DanmakuSources:   snap.DanmakuSources,
			Proxy:            snap.Proxy,
			SyncTrakt:        snap.SyncTrakt,
			SyncBangumi:      snap.SyncBangumi,
			SyncDucklog:      snap.SyncDucklog,
		}
		if !withAccounts {
			st, stripped = SanitizeSettingsForShare(st)
		}
		b, err := json.Marshal(st)
		if err != nil {
			return nil, nil, err
		}
		container[backupSettingsKey] = json.RawMessage(b)
	}
	// 缩进过的:备份文件是用户会打开看一眼的东西,压成一行没有任何好处。
	out, err := json.MarshalIndent(container, "", "  ")
	if err != nil {
		return nil, nil, err
	}
	if !withAccounts {
		if err := VerifyNoLeakedSecrets(out); err != nil {
			return nil, nil, err
		}
	}
	return out, stripped, nil
}

// BackupPreview 导入前先看清楚要还原什么。
type BackupPreview struct {
	From            string   `json:"from"`
	ExportTime      int64    `json:"export_time"`
	Accounts        int      `json:"accounts"`
	HasAccounts     bool     `json:"has_accounts"`
	AccountNames    []string `json:"account_names,omitempty"`
	SkippedAccounts int      `json:"skipped_accounts,omitempty"`
	HasSettings     bool     `json:"has_settings"`
	HasPrefs        bool     `json:"has_prefs"`
	HasDanmaku      bool     `json:"has_danmaku"`
	HasProxy        bool     `json:"has_proxy"`
	HasSyncAccounts bool     `json:"has_sync_accounts"`
	HasCompanion    bool     `json:"has_companion"`
	HasTheme        bool     `json:"has_theme"`
	Warnings        []string `json:"warnings,omitempty"`
}

// DecodeBackup 解一份备份文件。
//
// ★ **也认二维码那种字符串**:用户把出码时复制的那段文本存成了 .txt 再来导入,
// 这是完全会发生的事,而报「不是备份文件」帮不了他。
func DecodeBackup(raw []byte) (map[string]any, error) {
	if s := strings.TrimSpace(string(raw)); strings.HasPrefix(s, transferPrefix) {
		accounts, skipped, err := DecodeTransferWithStats(s)
		if err != nil {
			return nil, err
		}
		container := buildContainer(accounts, 0)
		// 保留原始二维码载荷中的跳过计数，以便 preview/import 上报损坏条目数。
		if skipped > 0 {
			arr, _ := container["configs"].([]any)
			for i := 0; i < skipped; i++ {
				arr = append(arr, "")
			}
			container["configs"] = arr
		}
		return container, nil
	}
	var container map[string]any
	if err := json.Unmarshal(raw, &container); err != nil {
		return nil, fmt.Errorf("这不是一份备份文件(JSON 都解不开)")
	}
	if _, ok := container["configs"]; !ok {
		if _, ok := container[backupSettingsKey]; !ok {
			return nil, fmt.Errorf("这不是一份备份文件(既没有 configs 也没有设置段)")
		}
	}
	return container, nil
}

// PreviewBackup 只读不写,给导入确认框用。
func PreviewBackup(container map[string]any) BackupPreview {
	accounts, skipped := accountsFromContainerWithStats(container)
	p := BackupPreview{
		Accounts:        len(accounts),
		HasAccounts:     len(accounts) > 0,
		SkippedAccounts: skipped,
	}
	if len(accounts) > 0 {
		limit := len(accounts)
		if limit > 10 {
			limit = 10
		}
		p.AccountNames = make([]string, 0, limit)
		for i := 0; i < limit; i++ {
			name := strings.TrimSpace(accounts[i].DisplayName())
			if name == "" {
				name = "(未命名服务器)"
			}
			p.AccountNames = append(p.AccountNames, name)
		}
	}
	p.From, _ = container["from"].(string)
	if v, ok := container["export_time"].(float64); ok {
		p.ExportTime = int64(v)
	}
	if skipped > 0 {
		p.Warnings = append(p.Warnings, fmt.Sprintf("检测到 %d 条无法解密或已损坏的账号条目，导入时将自动跳过。", skipped))
	}
	if raw, ok := container[backupSettingsKey]; ok && raw != nil {
		p.HasSettings = true
		if b, err := json.Marshal(raw); err == nil {
			var st backupSettings
			if json.Unmarshal(b, &st) == nil {
				p.HasPrefs = isNonEmptyJSON(st.Prefs)
				p.HasDanmaku = isNonEmptyJSON(st.DanmakuSources)
				p.HasProxy = isNonEmptyJSON(st.Proxy)
				p.HasSyncAccounts = isNonEmptyJSON(st.SyncTrakt) || isNonEmptyJSON(st.SyncBangumi) || isNonEmptyJSON(st.SyncDucklog)
				p.HasCompanion = st.CompanionEnabled != nil
				p.HasTheme = st.Theme != nil && *st.Theme != ""
				if p.HasSyncAccounts {
					p.Warnings = append(p.Warnings, "该备份包含第三方同步账号令牌（Trakt / Bangumi），导入后将覆盖对应已连接状态。")
				}
			}
		}
	}
	return p
}

// ApplyBackupResult 一次备份合并导入的详细结果。
type ApplyBackupResult struct {
	Imported         int
	Skipped          int
	SettingsRestored bool
}

// ApplyBackup 把备份写回配置。**调用方负责 Save。**
//
// 返回 (导入的账号数, 有没有还原设置)。
func ApplyBackup(c *AppConfig, container map[string]any, withAccounts, withSettings bool) (int, bool) {
	res := ApplyBackupWithSections(c, container, withAccounts, withSettings, BackupSections{})
	return res.Imported, res.SettingsRestored
}

// ApplyBackupWithSections 支持细粒度 sections 勾选的安全合并导入。**调用方负责 Save。**
func ApplyBackupWithSections(c *AppConfig, container map[string]any, withAccounts, withSettings bool, sections BackupSections) ApplyBackupResult {
	sec := sections.resolve(withAccounts, withSettings)
	var res ApplyBackupResult

	if sec.accounts {
		incoming, skipped := accountsFromContainerWithStats(container)
		res.Imported = len(incoming)
		res.Skipped = skipped

		hadActive := c.Active != nil
		prevActiveCanon := ""
		if a := c.ActiveAccount(); a != nil {
			prevActiveCanon = a.CanonicalKey()
		}

		// ★★ **原位合并不是覆盖**(同 configImportQr):保留本地元数据、线路与 rest 扩展键，
		//   并按 CanonicalKey 锚定当前活跃账号避免下标漂移。
		c.AccountList = MergeAccounts(c.AccountList, incoming)
		anchorActiveByCanonical(c, prevActiveCanon, hadActive)
	}

	raw, ok := container[backupSettingsKey]
	if !ok || raw == nil {
		return res
	}
	if !sec.prefs && !sec.danmakuSources && !sec.proxy && !sec.syncAccounts && !sec.companion && !sec.theme {
		return res
	}
	b, err := json.Marshal(raw)
	if err != nil {
		return res
	}
	var st backupSettings
	if json.Unmarshal(b, &st) != nil {
		return res
	}

	restoredAny := false
	if sec.theme && st.Theme != nil && *st.Theme != "" {
		c.Theme = *st.Theme
		restoredAny = true
	}
	if sec.companion && st.CompanionEnabled != nil {
		c.CompanionEnabled = *st.CompanionEnabled
		restoredAny = true
	}
	assignIfValid := func(dst *json.RawMessage, src json.RawMessage) {
		if isNonEmptyJSON(src) {
			*dst = cloneRaw(src)
			restoredAny = true
		}
	}
	if sec.danmakuSources {
		assignIfValid(&c.DanmakuSources, st.DanmakuSources)
	}
	if sec.proxy {
		assignIfValid(&c.Proxy, st.Proxy)
	}
	if sec.syncAccounts {
		assignIfValid(&c.SyncTrakt, st.SyncTrakt)
		assignIfValid(&c.SyncBangumi, st.SyncBangumi)
		assignIfValid(&c.SyncDucklog, st.SyncDucklog)
	}
	if sec.prefs && isNonEmptyJSON(st.Prefs) {
		c.Prefs = mergePrefsJSON(c.Prefs, dropDeadPaths(st.Prefs))
		restoredAny = true
	}

	res.SettingsRestored = restoredAny
	return res
}

// mergePrefsJSON 在现有 Prefs JSON 上做键级合并，避免旧备份或精简备份抹掉本机字段与未知键。
// 若 incoming 为非法 JSON 对象，安全忽略并保留本地 existing。
func mergePrefsJSON(existing, incoming json.RawMessage) json.RawMessage {
	var incMap map[string]json.RawMessage
	if json.Unmarshal(incoming, &incMap) != nil || incMap == nil {
		return cloneRaw(existing)
	}
	baseMap := map[string]json.RawMessage{}
	if isNonEmptyJSON(existing) {
		if json.Unmarshal(existing, &baseMap) != nil || baseMap == nil {
			baseMap = map[string]json.RawMessage{}
		}
	}
	for k, v := range incMap {
		if !isNonEmptyJSON(v) {
			continue
		}
		baseMap[k] = cloneRaw(v)
	}
	out, err := json.Marshal(baseMap)
	if err != nil {
		return cloneRaw(existing)
	}
	return out
}

// machineLocalPathKeys 偏好里存**这台机器的绝对路径**的那几个键。
var machineLocalPathKeys = []string{"ui_font", "screenshot_dir", "external_player"}

/*
dropDeadPaths 摘掉指向不存在路径的那几个偏好。

	☠ 备份跨设备走的时候,这三个键装的是**另一台机器上的路径**。原样还原的表现:
	界面字体静默回落系统字体(还好)、截图按下去报一个路径错(莫名其妙)、
	外部播放器点了没反应(最难查,因为设置页上明明写着一个路径)。

	★ 判据是「路径还在不在」而不是「是不是跨设备」:还原到**同一台机器**
	(备份的主要用途)时路径都在,一个都不摘。
*/
func dropDeadPaths(prefs json.RawMessage) json.RawMessage {
	var m map[string]json.RawMessage
	if json.Unmarshal(prefs, &m) != nil {
		return prefs
	}
	changed := false
	for _, k := range machineLocalPathKeys {
		raw, ok := m[k]
		if !ok {
			continue
		}
		var p string
		if json.Unmarshal(raw, &p) != nil || strings.TrimSpace(p) == "" {
			continue
		}
		if _, err := os.Stat(p); err != nil {
			delete(m, k)
			changed = true
		}
	}
	if !changed {
		return prefs
	}
	b, err := json.Marshal(m)
	if err != nil {
		return prefs
	}
	return b
}
