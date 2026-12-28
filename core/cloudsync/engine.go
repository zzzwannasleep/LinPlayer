package cloudsync

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/fsx"
	"linplayer/core/paths"
)

// 同步状态机常量（SPEC §4.6）。
const (
	StateDisabled           = "disabled"
	StateIdle               = "idle"
	StateNeedsInitialChoice = "needs_initial_choice"
	StateChecking           = "checking"
	StateMerging            = "merging"
	StateUploading          = "uploading"
	StateError              = "error"
)

// 首次接入冲突处理模式（兼容 SPEC §4.7 与简写别名）。
const (
	InitialMerge        = "merge"
	InitialPullOverride = "pull_overwrite"
	InitialPushOverride = "push_overwrite"
	InitialPreferRemote = "prefer_remote"
	InitialPreferLocal  = "prefer_local"
)

// 警告码。
const (
	WarnETagUnsupported = "server_etag_unsupported"
	WarnInsecureHTTP    = "insecure_http_endpoint"
	WarnStaleDevice     = "stale_device_over_90d"
)

// 调度时间常量（SPEC §4.5.1）。
const (
	startupCheckDelay     = 3 * time.Second
	dirtyDebounceDelay    = 5 * time.Second
	playingHistoryMinGap  = 5 * time.Minute
	periodicCheckInterval = 15 * time.Minute
	maxETagConflictRetry  = 3
)

var backoffSchedule = []time.Duration{
	30 * time.Second,
	2 * time.Minute,
	10 * time.Minute,
	30 * time.Minute,
}

// ErrSchemaTooHigh 表示远端 manifest.json 的 schema_version 高于当前客户端上限。
var ErrSchemaTooHigh = errors.New("云端同步库 Schema 版本高于当前客户端支持上限，已进入只读保护模式，请升级客户端")

// ErrNeedsInitialChoice 表示首次接入非空云端库，等待用户三选一。
var ErrNeedsInitialChoice = errors.New("检测到云端已存在同步库，请先选择合并方式")

// Scopes 控制各数据域是否参与 WebDAV 同步（SPEC §4.1）。
type Scopes struct {
	Accounts     bool `json:"accounts"`      // 默认关
	Prefs        bool `json:"prefs"`         // 默认开
	Credentials  bool `json:"credentials"`   // 默认关（代理账密、Trakt/Bangumi Token、AI Key、订单号）
	Danmaku      bool `json:"danmaku"`       // 默认开（排除 uhd-builtin）
	History      bool `json:"history"`       // 默认开
	Sources      bool `json:"sources"`       // 默认开（收藏 + 换源链路）
	HiddenResume bool `json:"hidden_resume"` // 默认开
	TVBox        bool `json:"tvbox"`         // 默认开
	Plugins      bool `json:"plugins"`       // 默认开（清单/KV/data，永不含 secrets.bin/cache/）
}

// DefaultScopes 返回 SPEC §4.1 规定的默认同步范围。
func DefaultScopes() Scopes {
	return Scopes{
		Accounts:     false,
		Prefs:        true,
		Credentials:  false,
		Danmaku:      true,
		History:      true,
		Sources:      true,
		HiddenResume: true,
		TVBox:        true,
		Plugins:      true,
	}
}

// BlobMeta 对应 manifest.json 中单个分片的校验元信息。
type BlobMeta struct {
	SHA256      string `json:"sha256"`
	Bytes       int    `json:"bytes"`
	HLC         string `json:"hlc"`
	UpdatedAtMs int64  `json:"updated_at_ms"`
}

// Manifest 对应远端 /linplayer-sync/v1/manifest.json（SPEC §4.2）。
type Manifest struct {
	SchemaVersion       int                 `json:"schema_version"`
	MinCompatibleSchema int                 `json:"min_compatible_schema"`
	Encryption          EncryptionMeta      `json:"encryption"`
	Revision            int64               `json:"revision"`
	UpdatedAtMs         int64               `json:"updated_at_ms"`
	UpdatedBy           string              `json:"updated_by"`
	Blobs               map[string]BlobMeta `json:"blobs"`
	Devices             map[string]int64    `json:"devices,omitempty"`
}

// DeviceInfo 对应 devices/<device_id>.json。
type DeviceInfo struct {
	DeviceID   string `json:"device_id"`
	Name       string `json:"name"`
	Platform   string `json:"platform"`
	AppVersion string `json:"app_version"`
	LastSyncAt int64  `json:"last_sync_at"`
}

// PluginInstallHint 待在另一端提示安装的插件建议项。
type PluginInstallHint struct {
	ID      string `json:"id"`
	Source  string `json:"source,omitempty"`
	Version string `json:"version,omitempty"`
}

// RemoteSummary 供「首次三选一引导」与 sync.webdavTest 展示的远端摘要。
type RemoteSummary struct {
	Exists           bool     `json:"exists"`
	SchemaVersion    int      `json:"schema_version,omitempty"`
	SchemaTooHigh    bool     `json:"schema_too_high,omitempty"`
	Revision         int64    `json:"revision,omitempty"`
	UpdatedAtMs      int64    `json:"updated_at_ms,omitempty"`
	UpdatedBy        string   `json:"updated_by,omitempty"`
	AccountCount     int      `json:"account_count,omitempty"`
	HistoryCount     int      `json:"history_count,omitempty"`
	PrefsUpdatedAtMs int64    `json:"prefs_updated_at_ms,omitempty"`
	DeviceCount      int      `json:"device_count,omitempty"`
	ETagSupported    bool     `json:"etag_supported"`
	BlobNames        []string `json:"blob_names,omitempty"`
}

// LocalState 持久化于 <数据根>/cloudsync_state.json（敏感字段经 ProtectLocalSecret 加密）。
type LocalState struct {
	Enabled          bool                `json:"enabled"`
	Endpoint         string              `json:"endpoint"`
	Username         string              `json:"username"`
	PasswordEnc      string              `json:"password_enc,omitempty"`
	PassphraseEnc    string              `json:"passphrase_enc,omitempty"`
	WifiOnly         bool                `json:"wifi_only"`
	Scopes           Scopes              `json:"scopes"`
	DeviceID         string              `json:"device_id"`
	Initialized      bool                `json:"initialized"`
	NeedsInitial     bool                `json:"needs_initial"`
	LastManifestETag string              `json:"last_manifest_etag,omitempty"`
	LastRevision     int64               `json:"last_revision"`
	LastSyncAt       int64               `json:"last_sync_at"`
	LastState        string              `json:"last_state"`
	LastError        string              `json:"last_error,omitempty"`
	Warning          string              `json:"warning,omitempty"`
	ETagSupported    bool                `json:"etag_supported"`
	LastHLC          string              `json:"last_hlc,omitempty"`
	BlobSyncAt       map[string]int64    `json:"blob_sync_at,omitempty"`
	BlobSHA256       map[string]string   `json:"blob_sha256,omitempty"`
	BackoffStep      int                 `json:"backoff_step"`
	NextRetryAt      int64               `json:"next_retry_at"`
	PendingPlugins   []PluginInstallHint `json:"pending_plugins,omitempty"`
	// Envelopes 保留各域最近一次同步的 Envelope（含 Tombstone 与 HLC），确保离线删除不复活。
	Envelopes map[string]Envelope `json:"envelopes,omitempty"`
}

// PublicConfig 面向 UI/Bus 的脱敏配置（绝不返回密码与加密口令）。
type PublicConfig struct {
	Enabled            bool   `json:"enabled"`
	Endpoint           string `json:"endpoint"`
	Username           string `json:"username"`
	HasPassword        bool   `json:"has_password"`
	HasPassphrase      bool   `json:"has_passphrase"`
	WifiOnly           bool   `json:"wifi_only"`
	Scopes             Scopes `json:"scopes"`
	LastSyncAt         int64  `json:"last_sync_at"`
	LastState          string `json:"last_state"`
	LastError          string `json:"last_error,omitempty"`
	Warning            string `json:"warning,omitempty"`
	ETagSupported      bool   `json:"etag_supported"`
	NeedsInitialChoice bool   `json:"needs_initial_choice"`
}

// SyncStatus 面向 UI/Bus 的同步状态快照。
type SyncStatus struct {
	State              string              `json:"state"`
	Revision           int64               `json:"revision"`
	LastSyncAt         int64               `json:"last_sync_at"`
	LastError          string              `json:"last_error,omitempty"`
	Warning            string              `json:"warning,omitempty"`
	ETagSupported      bool                `json:"etag_supported"`
	NeedsInitialChoice bool                `json:"needs_initial_choice"`
	RemoteSummary      *RemoteSummary      `json:"remote_summary,omitempty"`
	BlobSyncAt         map[string]int64    `json:"blob_sync_at,omitempty"`
	PendingPlugins     []PluginInstallHint `json:"pending_plugins,omitempty"`
	StaleDeviceWarning bool                `json:"stale_device_warning,omitempty"`
	BackoffNextRetryAt int64               `json:"backoff_next_retry_at,omitempty"`
	WifiOnly           bool                `json:"wifi_only"`
	Initialized        bool                `json:"initialized"`
}

// DataAdapter 抽象本地各数据域的导出、应用与备份（默认实现对接 LinPlayer 真实存储，单测可注入内存实现）。
type DataAdapter interface {
	ExportBlob(blob string, scopes Scopes) (map[string]json.RawMessage, error)
	ApplyBlob(blob string, activeEntries map[string]json.RawMessage, scopes Scopes) error
	BackupBeforeOverwrite() (string, error)
	LocalIsEmpty() bool
	DeviceMeta() DeviceInfo
}

// Engine WebDAV 云端自动同步核心引擎。
type Engine struct {
	statePath string
	adapter   DataAdapter
	kdfParams KDFParams
	nowFn     func() int64

	mu            sync.Mutex // 保护 state 与内存运行态
	syncMu        sync.Mutex // 串行化同步轮次，防止并发重入
	state         LocalState
	clock         *Clock
	remoteSummary *RemoteSummary

	onWiFi        bool
	playing       bool
	lastHistPush  int64
	platform      string
	appVersion    string
	dirtyBlobs    map[string]bool
	debounceTimer *time.Timer
	bgCancel      context.CancelFunc
	bgStarted     bool
	lastEmitState string
	lastEmitErr   string
}

var (
	defaultOnce   sync.Once
	defaultEngine *Engine
)

// Default 返回全局默认同步引擎实例。
func Default() *Engine {
	defaultOnce.Do(func() {
		defaultEngine = NewEngine(filepath.Join(paths.Root(), "cloudsync_state.json"), &realDataAdapter{})
	})
	return defaultEngine
}

// NewEngine 构造一个独立同步引擎（供 Default 或单元测试使用）。
func NewEngine(statePath string, adapter DataAdapter) *Engine {
	if adapter == nil {
		adapter = &realDataAdapter{}
	}
	e := &Engine{
		statePath:  statePath,
		adapter:    adapter,
		kdfParams:  DefaultKDFParams(),
		nowFn:      func() int64 { return time.Now().UnixMilli() },
		onWiFi:     true,
		dirtyBlobs: map[string]bool{},
		state: LocalState{
			Scopes:        DefaultScopes(),
			LastState:     StateDisabled,
			ETagSupported: true,
			WifiOnly:      true,
			BlobSyncAt:    map[string]int64{},
			BlobSHA256:    map[string]string{},
			Envelopes:     map[string]Envelope{},
		},
	}
	e.loadState()
	if e.state.DeviceID == "" {
		e.state.DeviceID = generateDeviceID()
	}
	e.clock = NewClock(e.state.DeviceID)
	e.clock.SetNowFunc(e.nowFn)
	if e.state.LastHLC != "" {
		e.clock.Restore(e.state.LastHLC)
	}
	return e
}

// SetHostInfo 注入当前客户端平台与版本号（供 devices/<id>.json 上报）。
func (e *Engine) SetHostInfo(platform, version string) {
	e.mu.Lock()
	e.platform = strings.TrimSpace(platform)
	e.appVersion = strings.TrimSpace(version)
	e.mu.Unlock()
}

// SetKDFParams 覆盖新建云端库时的 KDF 参数（主要供单元测试提速使用）。
func (e *Engine) SetKDFParams(p KDFParams) {
	e.mu.Lock()
	e.kdfParams = p
	e.mu.Unlock()
}

// SetNowFunc 注入可控时钟（主要供单元测试使用）。
func (e *Engine) SetNowFunc(fn func() int64) {
	e.mu.Lock()
	if fn != nil {
		e.nowFn = fn
		e.clock.SetNowFunc(fn)
	}
	e.mu.Unlock()
}

// SetOnWiFi 由宿主网络监听更新当前是否处于 Wi-Fi 环境。
func (e *Engine) SetOnWiFi(on bool) {
	e.mu.Lock()
	e.onWiFi = on
	e.mu.Unlock()
}

// SetPlaying 更新播放状态，用于在播放期间抑制 history.enc 高频上传。
func (e *Engine) SetPlaying(playing bool) {
	e.mu.Lock()
	wasPlaying := e.playing
	e.playing = playing
	e.mu.Unlock()
	if wasPlaying && !playing {
		e.MarkDirty("history")
	}
}

func generateDeviceID() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return "dev-" + hex.EncodeToString(b)
}

func (e *Engine) loadState() {
	b, err := os.ReadFile(e.statePath)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			bus.Logf("warn", "cloudsync: 读取状态文件失败 %s: %v", e.statePath, err)
		}
		return
	}
	if len(bytes.TrimSpace(b)) == 0 {
		return
	}
	var loaded LocalState
	if err := json.Unmarshal(b, &loaded); err != nil {
		bak, berr := fsx.BackupCorruptFile(e.statePath)
		if berr != nil {
			bus.Logf("warn", "cloudsync: 状态文件损坏且备份失败 path=%s err=%v berr=%v", e.statePath, err, berr)
		} else {
			bus.Logf("warn", "cloudsync: 状态文件损坏，已备份至 %s err=%v", bak, err)
		}
		loaded = LocalState{
			Scopes:        DefaultScopes(),
			LastState:     StateDisabled,
			ETagSupported: true,
			WifiOnly:      true,
		}
	}
	if loaded.BlobSyncAt == nil {
		loaded.BlobSyncAt = map[string]int64{}
	}
	if loaded.BlobSHA256 == nil {
		loaded.BlobSHA256 = map[string]string{}
	}
	if loaded.Envelopes == nil {
		loaded.Envelopes = map[string]Envelope{}
	}
	if loaded.LastState == "" {
		if loaded.Enabled {
			loaded.LastState = StateIdle
		} else {
			loaded.LastState = StateDisabled
		}
	}
	e.state = loaded
}

func (e *Engine) saveStateLocked() error {
	e.state.LastHLC = e.clock.Current()
	b, err := json.MarshalIndent(e.state, "", "  ")
	if err != nil {
		return err
	}
	return fsx.WriteFileAtomic(e.statePath, b, 0o600)
}

func (e *Engine) emitStatusLocked(force bool) {
	if !force && e.state.LastState == e.lastEmitState && e.state.LastError == e.lastEmitErr {
		return
	}
	e.lastEmitState = e.state.LastState
	e.lastEmitErr = e.state.LastError
	st := e.statusLocked()
	bus.Emit("cloudsync.status", st, "cloudsync.status")
}

func (e *Engine) statusLocked() SyncStatus {
	bs := make(map[string]int64, len(e.state.BlobSyncAt))
	for k, v := range e.state.BlobSyncAt {
		bs[k] = v
	}
	var sum *RemoteSummary
	if e.remoteSummary != nil {
		cp := *e.remoteSummary
		sum = &cp
	}
	pp := append([]PluginInstallHint(nil), e.state.PendingPlugins...)
	return SyncStatus{
		State:              e.state.LastState,
		Revision:           e.state.LastRevision,
		LastSyncAt:         e.state.LastSyncAt,
		LastError:          e.state.LastError,
		Warning:            e.state.Warning,
		ETagSupported:      e.state.ETagSupported,
		NeedsInitialChoice: e.state.NeedsInitial,
		RemoteSummary:      sum,
		BlobSyncAt:         bs,
		PendingPlugins:     pp,
		StaleDeviceWarning: HasStaleDevice(e.state.LastSyncAt, e.nowFn()),
		BackoffNextRetryAt: e.state.NextRetryAt,
		WifiOnly:           e.state.WifiOnly,
		Initialized:        e.state.Initialized,
	}
}

// GetConfig 返回脱敏配置（绝不包含密码与加密口令）。
func (e *Engine) GetConfig() PublicConfig {
	e.mu.Lock()
	defer e.mu.Unlock()
	return PublicConfig{
		Enabled:            e.state.Enabled,
		Endpoint:           e.state.Endpoint,
		Username:           e.state.Username,
		HasPassword:        e.state.PasswordEnc != "",
		HasPassphrase:      e.state.PassphraseEnc != "",
		WifiOnly:           e.state.WifiOnly,
		Scopes:             e.state.Scopes,
		LastSyncAt:         e.state.LastSyncAt,
		LastState:          e.state.LastState,
		LastError:          e.state.LastError,
		Warning:            e.state.Warning,
		ETagSupported:      e.state.ETagSupported,
		NeedsInitialChoice: e.state.NeedsInitial,
	}
}

// Status 返回当前同步状态机快照。
func (e *Engine) Status() SyncStatus {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.statusLocked()
}

// Disable 关闭自动同步并停止后台定时任务；wipeLocalState 为 true 时同时清除本地凭据与同步缓存。
func (e *Engine) Disable(wipeLocalState bool) PublicConfig {
	e.mu.Lock()
	if e.debounceTimer != nil {
		e.debounceTimer.Stop()
		e.debounceTimer = nil
	}
	if wipeLocalState {
		devID := e.state.DeviceID
		e.state = LocalState{
			DeviceID:      devID,
			Scopes:        DefaultScopes(),
			LastState:     StateDisabled,
			ETagSupported: true,
			WifiOnly:      true,
			BlobSyncAt:    map[string]int64{},
			BlobSHA256:    map[string]string{},
			Envelopes:     map[string]Envelope{},
		}
		e.remoteSummary = nil
	} else {
		e.state.Enabled = false
		e.state.LastState = StateDisabled
		e.state.NeedsInitial = false
	}
	_ = e.saveStateLocked()
	e.emitStatusLocked(true)
	e.mu.Unlock()
	return e.GetConfig()
}

// ResetBackoff 立即重置网络错误退避计时器（例如用户开启/切换代理或网络恢复时调用）。
func (e *Engine) ResetBackoff() SyncStatus {
	e.mu.Lock()
	e.state.BackoffStep = 0
	e.state.NextRetryAt = 0
	if e.state.Enabled && e.state.LastState == StateError {
		e.state.LastState = StateIdle
	}
	_ = e.saveStateLocked()
	st := e.statusLocked()
	e.mu.Unlock()
	return st
}

// MarkDirty 标记本地数据域已变更，按 5s 防抖触发推送（播放期抑制 history 高频上传）。
func (e *Engine) MarkDirty(blobs ...string) {
	e.mu.Lock()
	if !e.state.Enabled || !e.state.Initialized || e.state.NeedsInitial {
		e.mu.Unlock()
		return
	}
	now := e.nowFn()
	scheduled := false
	for _, b := range blobs {
		if b == "history" && e.playing && now-e.lastHistPush < playingHistoryMinGap.Milliseconds() {
			continue
		}
		e.dirtyBlobs[b] = true
		scheduled = true
	}
	if !scheduled {
		e.mu.Unlock()
		return
	}
	if e.debounceTimer != nil {
		e.debounceTimer.Stop()
	}
	e.debounceTimer = time.AfterFunc(dirtyDebounceDelay, func() {
		e.triggerBackgroundSync()
	})
	e.mu.Unlock()
}

// Start 启动后台调度器：启动 3s 后轻量检查 + 每 15 分钟周期检查。
func (e *Engine) Start() {
	e.mu.Lock()
	if e.bgStarted {
		e.mu.Unlock()
		return
	}
	ctx, cancel := context.WithCancel(context.Background())
	e.bgCancel = cancel
	e.bgStarted = true
	e.mu.Unlock()

	go func() {
		select {
		case <-ctx.Done():
			return
		case <-time.After(startupCheckDelay):
			if config.Ready() {
				e.triggerBackgroundSync()
			}
		}
		ticker := time.NewTicker(periodicCheckInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				e.triggerBackgroundSync()
			}
		}
	}()
}

// Stop 停止后台调度器。
func (e *Engine) Stop() {
	e.mu.Lock()
	if e.debounceTimer != nil {
		e.debounceTimer.Stop()
		e.debounceTimer = nil
	}
	if e.bgCancel != nil {
		e.bgCancel()
		e.bgCancel = nil
	}
	e.bgStarted = false
	e.mu.Unlock()
}

func (e *Engine) triggerBackgroundSync() {
	e.mu.Lock()
	if !e.state.Enabled || e.state.NeedsInitial {
		e.mu.Unlock()
		return
	}
	if e.state.WifiOnly && !e.onWiFi {
		e.mu.Unlock()
		return
	}
	if e.state.NextRetryAt > 0 && e.nowFn() < e.state.NextRetryAt {
		e.mu.Unlock()
		return
	}
	e.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	_, _ = e.SyncNow(ctx, false)
}
