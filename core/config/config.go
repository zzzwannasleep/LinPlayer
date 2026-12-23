// Package config 读写 AppConfig。
//
// ★★ 这个包存在的**全部理由**是一条真故障:
//
//	Rust 版有三个字段没标 serde(default) —— 配置文件里少任意一个,整份 JSON
//	反序列化失败 → load() 的 .ok() 把错误吞掉 → unwrap_or_default() 退回空配置
//	→ **用户所有服务器账号一次性消失,而且不报错。**
//
// Go 的 encoding/json 在「缺字段」这件事上天然宽松(缺了就是零值),
// 所以那个具体的坑不存在。**但反过来的坑存在,而且一模一样致命:**
// 解析失败时如果我们也「退回默认值继续跑」,下一次保存就把用户的配置覆盖没了。
//
// 所以本包的硬规矩:
//  1. 文件不存在 = 新装,返回空配置,**这是唯一允许返回空配置的情形**
//  2. 文件存在但解析失败 = **返回错误,绝不返回空配置**;调用方必须让它冒到用户面前
//  3. 保存必须是原子的(SPEC §14.2):写临时文件 + rename,不许就地截断重写
package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"reflect"
	"strings"
	"sync"

	"linplayer/core/fsx"
	"linplayer/core/paths"
)

// AppConfig 与 config.json 的顶层结构对齐。
//
// 已接入业务的配置字段均为强类型（或因避免循环依赖以 json.RawMessage 承载）；
// 未声明的未来/第三方顶层键通过 unknown 原样透传。
// 所有已声明的顶层 JSON 键均由 configTypedKeys 通过反射自动收集并从 unknown 中剔除，
// 确保带 omitempty 的字段被清空后绝不会在 Save()/Load() 时从 unknown 复活。
type AppConfig struct {
	DeviceID string `json:"device_id"`
	Active   *int   `json:"active"`
	Theme    string `json:"theme"`

	/* LastExePath 上一次跑起来时 exe 在哪。**只用来判「程序挪窝了没有」** ——
	   绿色包解压到哪算哪,挪一次文件夹桌面上那个快捷方式就指坏了
	   (用户 2026-09-12)。见 system.RepairShortcutsIfMoved。 */
	LastExePath string `json:"last_exe_path,omitempty"`

	CompanionEnabled bool `json:"companion_enabled"`

	// AccountList 服务器账号表。**已接强类型**,但每条账号内部没接的键仍原样透传
	// (见 account.go 的 Account.rest)。
	AccountList []Account `json:"accounts"`

	// 以下字段均已接入对应业务模块（prefs / danmaku / proxy / sync），
	// 为避免包间循环依赖在此保留 json.RawMessage 承载。
	// 因 configTypedKeys 排除了全部已声明顶层键，清空为 nil 后保存不会复活。
	Prefs          json.RawMessage `json:"prefs,omitempty"`
	DanmakuSources json.RawMessage `json:"danmaku_sources,omitempty"`
	Proxy          json.RawMessage `json:"proxy,omitempty"`
	// SyncTrakt / SyncBangumi / SyncDucklog 宿主里连接的同步账号(追剧日历用;同步插件经宿主借用,D365)。
	SyncTrakt   json.RawMessage `json:"sync_trakt,omitempty"`
	SyncBangumi json.RawMessage `json:"sync_bangumi,omitempty"`
	SyncDucklog json.RawMessage `json:"sync_ducklog,omitempty"`

	// 实例级并发锁：mu 保护字段与 unknown 读写；writeMu 串行化落盘，防止旧快照回盖新状态。
	mu      sync.RWMutex
	writeMu sync.Mutex

	// 未知字段的兜底。仅保存不在 configTypedKeys 里的真正未知键。
	unknown map[string]json.RawMessage
}

// configTypedKeys 通过反射提取 AppConfig 上所有带 json tag 的顶层键名（与 prefsTypedKeys 同构）。
// 绝不能通过「marshal 零值」收集，否则 omitempty 字段在零值时会漏掉并在清空后从 unknown 复活。
var configTypedKeys = func() map[string]bool {
	m := map[string]bool{}
	t := reflect.TypeOf(AppConfig{})
	for i := 0; i < t.NumField(); i++ {
		tag := t.Field(i).Tag.Get("json")
		if tag == "" || tag == "-" {
			continue
		}
		if idx := strings.IndexByte(tag, ','); idx >= 0 {
			tag = tag[:idx]
		}
		if tag != "" {
			m[tag] = true
		}
	}
	return m
}()

// ErrCorrupt 表示配置文件存在但读不出来。
// **调用方绝不能把它当成「没有配置」处理**,见包注释。
var ErrCorrupt = errors.New("配置文件存在但解析失败")

// ErrNotLoaded 表示配置尚未通过 Load() 从磁盘加载，拒绝通过包级 Update 写入，避免空配置覆盘。
var ErrNotLoaded = errors.New("配置尚未加载，拒绝写入")

var (
	mu      sync.RWMutex
	current *AppConfig
)

func defaults() *AppConfig {
	return &AppConfig{
		CompanionEnabled: true, // 默认开:关着的话「遥控器」每次要先在电视上打开,等于没有
		unknown:          map[string]json.RawMessage{},
	}
}

// Load 读配置。返回的错误必须冒到用户面前,不许吞。
func Load() (*AppConfig, error) {
	p := paths.ConfigFile()
	b, err := os.ReadFile(p)
	if errors.Is(err, os.ErrNotExist) {
		c := defaults()
		mu.Lock()
		current = c
		mu.Unlock()
		return c, nil // 新装。**这是唯一允许返回空配置的情形**
	}
	if err != nil {
		return nil, fmt.Errorf("读配置失败 %s: %w", p, err)
	}

	// 先按 map 解一遍，只保留不在 configTypedKeys 里的真正未知键
	raw := map[string]json.RawMessage{}
	if err := json.Unmarshal(b, &raw); err != nil {
		// ★ 不返回空配置。返回空配置 = 下次保存把用户的账号全覆盖掉
		return nil, fmt.Errorf("%w: %s: %v", ErrCorrupt, p, err)
	}
	c := defaults()
	if err := json.Unmarshal(b, c); err != nil {
		return nil, fmt.Errorf("%w: %s: %v", ErrCorrupt, p, err)
	}
	c.unknown = map[string]json.RawMessage{}
	for k, v := range raw {
		if !configTypedKeys[k] {
			c.unknown[k] = v
		}
	}

	mu.Lock()
	current = c
	mu.Unlock()
	return c, nil
}

// marshalLocked 将当前配置与未知键合并并序列化为缩进 JSON。调用方必须至少持有 c.mu.RLock()。
func (c *AppConfig) marshalLocked() ([]byte, error) {
	// 把强类型字段序列化回去,再合并进未知键 map —— 未来/第三方键因此不会丢,
	// 同时跳过 configTypedKeys，彻底杜绝 omitempty 字段清空后从 unknown 复活。
	typed, err := json.Marshal(c)
	if err != nil {
		return nil, err
	}
	merged := map[string]json.RawMessage{}
	for k, v := range c.unknown {
		if !configTypedKeys[k] {
			merged[k] = v
		}
	}
	var overlay map[string]json.RawMessage
	if err := json.Unmarshal(typed, &overlay); err != nil {
		return nil, err
	}
	for k, v := range overlay {
		merged[k] = v
	}
	return json.MarshalIndent(merged, "", "  ")
}

// Save 线程安全原子写（SPEC §14.2 / §3.4）：持 writeMu 串行落盘、持读锁序列化，经 fsx.WriteFileAtomic 写入。
//
// ★ 不许就地截断重写。断电 / 进程被杀在截断之后写入之前,配置文件就是 0 字节,
// 而 0 字节的 JSON 解析失败 —— 按本包的规矩会变成 ErrCorrupt,用户进不去。
func (c *AppConfig) Save() error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()

	c.mu.RLock()
	out, err := c.marshalLocked()
	c.mu.RUnlock()
	if err != nil {
		return err
	}
	return fsx.WriteFileAtomic(paths.ConfigFile(), out, 0o600)
}

// Update 在事务互斥锁保护下修改配置并原子落盘（锁序：writeMu → mu），
// 防止多协程并发丢写或旧快照回盖新状态。
// 注意：fn 内部不要再调用 c.Save()/c.Update()/c.Snapshot()，否则会死锁。
func (c *AppConfig) Update(fn func(*AppConfig) error) error {
	if fn == nil {
		return nil
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()

	c.mu.Lock()
	if err := fn(c); err != nil {
		c.mu.Unlock()
		return err
	}
	out, err := c.marshalLocked()
	c.mu.Unlock()
	if err != nil {
		return err
	}
	return fsx.WriteFileAtomic(paths.ConfigFile(), out, 0o600)
}

// Update 在全局已加载配置上执行线程安全的事务更新并原子落盘。
// 若配置尚未通过 Load() 加载，返回 ErrNotLoaded。
func Update(fn func(*AppConfig) error) error {
	mu.RLock()
	c := current
	mu.RUnlock()
	if c == nil {
		return ErrNotLoaded
	}
	return c.Update(fn)
}

// Snapshot 返回当前配置的深拷贝副本（含独立零值锁），调用方可安全跨协程只读使用。
func (c *AppConfig) Snapshot() *AppConfig {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.snapshotLocked()
}

// Snapshot 返回全局已加载配置的深拷贝副本；未加载时返回默认值副本。
func Snapshot() *AppConfig {
	return Current().Snapshot()
}

func (c *AppConfig) snapshotLocked() *AppConfig {
	out := &AppConfig{
		DeviceID:         c.DeviceID,
		Active:           cloneIntPtr(c.Active),
		Theme:            c.Theme,
		LastExePath:      c.LastExePath,
		CompanionEnabled: c.CompanionEnabled,
		Prefs:            cloneRaw(c.Prefs),
		DanmakuSources:   cloneRaw(c.DanmakuSources),
		Proxy:            cloneRaw(c.Proxy),
		SyncTrakt:        cloneRaw(c.SyncTrakt),
		SyncBangumi:      cloneRaw(c.SyncBangumi),
		SyncDucklog:      cloneRaw(c.SyncDucklog),
		unknown:          cloneRawMap(c.unknown),
	}
	if c.AccountList != nil {
		out.AccountList = make([]Account, len(c.AccountList))
		for i, a := range c.AccountList {
			out.AccountList[i] = cloneAccount(a)
		}
	}
	return out
}

func cloneRaw(b json.RawMessage) json.RawMessage {
	if b == nil {
		return nil
	}
	out := make(json.RawMessage, len(b))
	copy(out, b)
	return out
}

func cloneRawMap(m map[string]json.RawMessage) map[string]json.RawMessage {
	if m == nil {
		return nil
	}
	out := make(map[string]json.RawMessage, len(m))
	for k, v := range m {
		out[k] = cloneRaw(v)
	}
	return out
}

func cloneStringPtr(p *string) *string {
	if p == nil {
		return nil
	}
	v := *p
	return &v
}

func cloneIntPtr(p *int) *int {
	if p == nil {
		return nil
	}
	v := *p
	return &v
}

func cloneAccount(a Account) Account {
	out := a
	out.Remark = cloneStringPtr(a.Remark)
	out.IconURL = cloneStringPtr(a.IconURL)
	out.Password = cloneStringPtr(a.Password)
	if a.Lines != nil {
		out.Lines = make([]ServerLine, len(a.Lines))
		for i, l := range a.Lines {
			l.Remark = cloneStringPtr(l.Remark)
			out.Lines[i] = l
		}
	}
	out.rest = cloneRawMap(a.rest)
	return out
}

// Current 返回已加载的配置。没加载过返回默认值。
/*
Ready 配置**真的从盘上加载过**没有。

☠ Current() 在没加载过时回的是 defaults() —— 拿它 Save() 就是**把用户的账号
覆盖成空**。lp_init 里 RegisterAll 排在 config.Load 之前,任何在注册期起的后台活
只要写一次配置就会踩中(2026-09-12 实测:快捷方式体检把自检账号清空了)。
所以启动早期要写配置的代码,先问这一句。
*/
func Ready() bool {
	mu.RLock()
	defer mu.RUnlock()
	return current != nil
}

func Current() *AppConfig {
	mu.RLock()
	c := current
	mu.RUnlock()
	if c == nil {
		return defaults()
	}
	return c
}
