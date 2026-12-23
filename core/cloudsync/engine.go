package cloudsync

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/emby"
	"linplayer/core/fsx"
	"linplayer/core/history"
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

// SetConfigParams 是 sync.webdavSetConfig 的入参。
type SetConfigParams struct {
	Enabled    bool    `json:"enabled"`
	Endpoint   string  `json:"endpoint"`
	Username   string  `json:"username"`
	Password   *string `json:"password,omitempty"`
	Passphrase *string `json:"passphrase,omitempty"`
	WifiOnly   *bool   `json:"wifi_only,omitempty"`
	Scopes     *Scopes `json:"scopes,omitempty"`
}

// SetConfig 保存 WebDAV 同步配置，必要时探测远端是否已存在同步库以强制触发三选一引导。
func (e *Engine) SetConfig(ctx context.Context, p SetConfigParams) (PublicConfig, *RemoteSummary, error) {
	var normEndpoint string
	var warning string
	if p.Enabled || strings.TrimSpace(p.Endpoint) != "" {
		var err error
		normEndpoint, err = NormalizeEndpoint(p.Endpoint)
		if err != nil {
			return e.GetConfig(), nil, err
		}
		if IsInsecureHTTP(normEndpoint) {
			warning = WarnInsecureHTTP
		}
	}

	e.mu.Lock()
	endpointChanged := normEndpoint != "" && normEndpoint != e.state.Endpoint
	prevPassEnc := e.state.PasswordEnc
	prevPhraseEnc := e.state.PassphraseEnc

	if normEndpoint != "" {
		e.state.Endpoint = normEndpoint
	}
	e.state.Username = strings.TrimSpace(p.Username)
	if p.Password != nil {
		if *p.Password == "" {
			e.state.PasswordEnc = ""
		} else {
			enc, err := ProtectLocalSecret(*p.Password)
			if err != nil {
				e.mu.Unlock()
				return e.GetConfig(), nil, err
			}
			e.state.PasswordEnc = enc
		}
	}
	if p.Passphrase != nil {
		if *p.Passphrase == "" {
			e.state.PassphraseEnc = ""
		} else {
			enc, err := ProtectLocalSecret(*p.Passphrase)
			if err != nil {
				e.mu.Unlock()
				return e.GetConfig(), nil, err
			}
			e.state.PassphraseEnc = enc
		}
	}
	if p.WifiOnly != nil {
		e.state.WifiOnly = *p.WifiOnly
	}
	if p.Scopes != nil {
		e.state.Scopes = *p.Scopes
	}
	e.state.Enabled = p.Enabled
	if endpointChanged {
		e.state.Initialized = false
		e.state.NeedsInitial = false
		e.state.LastManifestETag = ""
		e.state.LastRevision = 0
		e.state.BlobSHA256 = map[string]string{}
		e.remoteSummary = nil
	}
	e.state.Warning = warning
	e.state.LastError = ""
	if !p.Enabled {
		e.state.LastState = StateDisabled
		e.state.NeedsInitial = false
		_ = e.saveStateLocked()
		e.emitStatusLocked(true)
		e.mu.Unlock()
		return e.GetConfig(), nil, nil
	}
	if e.state.PassphraseEnc == "" {
		e.state.PasswordEnc = prevPassEnc
		e.state.PassphraseEnc = prevPhraseEnc
		e.state.Enabled = false
		e.mu.Unlock()
		return e.GetConfig(), nil, errors.New("启用云同步必须设置加密口令（不支持明文上传）")
	}
	e.state.LastState = StateIdle
	if err := e.saveStateLocked(); err != nil {
		e.mu.Unlock()
		return e.GetConfig(), nil, err
	}
	hasEndpoint := e.state.Endpoint != ""
	e.mu.Unlock()

	// 首次启用或切换 endpoint 时探测远端 manifest.json —— 若已存在，强制进入 needs_initial_choice！
	var summary *RemoteSummary
	if ctx != nil && hasEndpoint {
		s, err := e.probeRemote(ctx)
		if err == nil && s != nil && s.Exists {
			e.mu.Lock()
			e.remoteSummary = s
			e.state.ETagSupported = s.ETagSupported
			if !s.ETagSupported {
				e.state.Warning = WarnETagUnsupported
			}
			if s.SchemaTooHigh {
				e.state.LastState = StateError
				e.state.LastError = ErrSchemaTooHigh.Error()
			} else if !e.state.Initialized {
				e.state.NeedsInitial = true
				e.state.LastState = StateNeedsInitialChoice
			}
			_ = e.saveStateLocked()
			e.emitStatusLocked(true)
			e.mu.Unlock()
			summary = s
		}
	}

	return e.GetConfig(), summary, nil
}

// TestConnection 执行 PROPFIND 连通性测试并探测远端 manifest.json 与 ETag 支持情况。
func (e *Engine) TestConnection(ctx context.Context, endpoint, username string, password, passphrase *string) (map[string]any, error) {
	norm, err := NormalizeEndpoint(endpoint)
	if err != nil {
		return nil, err
	}
	e.mu.Lock()
	pw := ""
	if password != nil {
		pw = *password
	} else if e.state.PasswordEnc != "" && norm == e.state.Endpoint {
		pw, _ = UnprotectLocalSecret(e.state.PasswordEnc)
	}
	pp := ""
	if passphrase != nil {
		pp = *passphrase
	} else if e.state.PassphraseEnc != "" && norm == e.state.Endpoint {
		pp, _ = UnprotectLocalSecret(e.state.PassphraseEnc)
	}
	e.mu.Unlock()

	client, err := NewWebDAVClient(norm, username, pw)
	if err != nil {
		return nil, err
	}
	if err := client.PropfindTest(ctx); err != nil {
		return nil, err
	}
	sum, err := e.inspectManifest(ctx, client, pp)
	if err != nil && !IsNotFound(err) {
		return nil, err
	}
	if sum == nil {
		sum = &RemoteSummary{Exists: false, ETagSupported: true}
	}
	res := map[string]any{
		"ok":                    true,
		"endpoint":              norm,
		"manifest_exists":       sum.Exists,
		"etag_supported":        sum.ETagSupported,
		"insecure_http_warning": IsInsecureHTTP(norm),
		"remote_summary":        sum,
	}
	if IsInsecureHTTP(norm) {
		res["warning"] = WarnInsecureHTTP
	} else if sum.Exists && !sum.ETagSupported {
		res["warning"] = WarnETagUnsupported
	}
	return res, nil
}

func (e *Engine) newClientLocked() (*WebDAVClient, string, error) {
	if e.state.Endpoint == "" {
		return nil, "", errors.New("未配置 WebDAV 地址")
	}
	pw, err := UnprotectLocalSecret(e.state.PasswordEnc)
	if err != nil {
		return nil, "", fmt.Errorf("解密本地 WebDAV 密码失败: %w", err)
	}
	pp, err := UnprotectLocalSecret(e.state.PassphraseEnc)
	if err != nil {
		return nil, "", fmt.Errorf("解密本地同步口令失败: %w", err)
	}
	c, err := NewWebDAVClient(e.state.Endpoint, e.state.Username, pw)
	if err != nil {
		return nil, "", err
	}
	return c, pp, nil
}

func (e *Engine) probeRemote(ctx context.Context) (*RemoteSummary, error) {
	e.mu.Lock()
	client, pp, err := e.newClientLocked()
	e.mu.Unlock()
	if err != nil {
		return nil, err
	}
	return e.inspectManifest(ctx, client, pp)
}

func (e *Engine) inspectManifest(ctx context.Context, client *WebDAVClient, passphrase string) (*RemoteSummary, error) {
	data, etag, err := client.Get(ctx, "manifest.json")
	if err != nil {
		if IsNotFound(err) {
			return &RemoteSummary{Exists: false, ETagSupported: true}, nil
		}
		return nil, err
	}
	var m Manifest
	if err := json.Unmarshal(data, &m); err != nil {
		return nil, fmt.Errorf("远端 manifest.json 解析失败: %w", err)
	}
	sum := &RemoteSummary{
		Exists:        true,
		SchemaVersion: m.SchemaVersion,
		SchemaTooHigh: m.SchemaVersion > CurrentSchemaVersion,
		Revision:      m.Revision,
		UpdatedAtMs:   m.UpdatedAtMs,
		UpdatedBy:     m.UpdatedBy,
		DeviceCount:   len(m.Devices),
		ETagSupported: etag != "",
	}
	if sum.DeviceCount == 0 && m.UpdatedBy != "" {
		sum.DeviceCount = 1
	}
	for k := range m.Blobs {
		sum.BlobNames = append(sum.BlobNames, k)
	}
	sort.Strings(sum.BlobNames)
	if pm, ok := m.Blobs["prefs"]; ok {
		sum.PrefsUpdatedAtMs = pm.UpdatedAtMs
	}
	if !sum.SchemaTooHigh && passphrase != "" {
		if mk, uerr := UnlockMasterKey(passphrase, m.Encryption); uerr == nil {
			if meta, ok := m.Blobs["accounts"]; ok && meta.SHA256 != "" {
				if env, derr := e.downloadAndDecryptBlob(ctx, client, mk, m.SchemaVersion, "accounts"); derr == nil {
					sum.AccountCount = countActiveEntries(env)
				}
			}
			if meta, ok := m.Blobs["history"]; ok && meta.SHA256 != "" {
				if env, derr := e.downloadAndDecryptBlob(ctx, client, mk, m.SchemaVersion, "history"); derr == nil {
					sum.HistoryCount = countActiveEntries(env)
				}
			}
		}
	}
	return sum, nil
}

func countActiveEntries(env Envelope) int {
	n := 0
	for _, v := range env.Entries {
		if !v.Deleted {
			n++
		}
	}
	return n
}

func (e *Engine) downloadAndDecryptBlob(ctx context.Context, client *WebDAVClient, mk []byte, schema int, blob string) (Envelope, error) {
	rel := blobRemotePath(blob)
	sealed, _, err := client.Get(ctx, rel)
	if err != nil {
		return Envelope{}, err
	}
	plain, err := DecryptBlob(mk, schema, blob, sealed)
	if err != nil {
		return Envelope{}, err
	}
	var env Envelope
	if err := json.Unmarshal(plain, &env); err != nil {
		return Envelope{}, fmt.Errorf("分片 %s 解密后 JSON 解析失败: %w", blob, err)
	}
	if env.Entries == nil {
		env.Entries = map[string]Entry{}
	}
	return env, nil
}

func blobRemotePath(blob string) string {
	switch blob {
	case "plugins_manifest":
		return "plugins/manifest.enc"
	default:
		return "blobs/" + blob + ".enc"
	}
}

func enabledBlobs(s Scopes) []string {
	var out []string
	if s.Accounts {
		out = append(out, "accounts")
	}
	if s.Prefs {
		out = append(out, "prefs")
	}
	if s.Credentials {
		out = append(out, "credentials")
	}
	if s.Danmaku {
		out = append(out, "danmaku_sources")
	}
	if s.History {
		out = append(out, "history")
	}
	if s.Sources {
		out = append(out, "sources")
	}
	if s.HiddenResume {
		out = append(out, "hidden_resume")
	}
	if s.TVBox {
		out = append(out, "tvbox")
	}
	if s.Plugins {
		out = append(out, "plugins_manifest")
	}
	return out
}

// ResolveInitial 处理首次接入非空云端库的三选一抉择（SPEC §4.5.3）。
func (e *Engine) ResolveInitial(ctx context.Context, mode string) (SyncStatus, error) {
	e.syncMu.Lock()
	defer e.syncMu.Unlock()

	switch mode {
	case InitialMerge:
		return e.syncLocked(ctx, true, "merge")
	case InitialPullOverride, InitialPreferRemote:
		return e.syncLocked(ctx, true, "pull_overwrite")
	case InitialPushOverride, InitialPreferLocal:
		return e.syncLocked(ctx, true, "push_overwrite")
	default:
		return e.Status(), fmt.Errorf("未知的首次同步模式: %q", mode)
	}
}

// SyncNow 立即执行一轮双向同步（无视防抖与退避）。
func (e *Engine) SyncNow(ctx context.Context, forceFull bool) (SyncStatus, error) {
	e.syncMu.Lock()
	defer e.syncMu.Unlock()
	return e.syncLocked(ctx, forceFull, "")
}

func (e *Engine) syncLocked(ctx context.Context, forceFull bool, initialMode string) (SyncStatus, error) {
	e.mu.Lock()
	if !e.state.Enabled {
		st := e.statusLocked()
		e.mu.Unlock()
		return st, nil
	}
	client, passphrase, err := e.newClientLocked()
	if err != nil {
		e.recordErrorLocked(err, false)
		st := e.statusLocked()
		e.mu.Unlock()
		return st, err
	}
	scopes := e.state.Scopes
	deviceID := e.state.DeviceID
	initialized := e.state.Initialized
	kdfParams := e.kdfParams
	e.state.LastState = StateChecking
	e.state.LastError = ""
	e.emitStatusLocked(true)
	e.mu.Unlock()

	if passphrase == "" {
		err := errors.New("未设置同步加密口令")
		e.mu.Lock()
		e.recordErrorLocked(err, false)
		st := e.statusLocked()
		e.mu.Unlock()
		return st, err
	}

	if err := client.EnsureDirs(ctx); err != nil {
		e.mu.Lock()
		e.recordErrorLocked(err, !IsAuthError(err))
		st := e.statusLocked()
		e.mu.Unlock()
		return st, err
	}

	for attempt := 0; attempt <= maxETagConflictRetry; attempt++ {
		done, status, err := e.syncOnceAttempt(ctx, client, passphrase, scopes, deviceID, initialized, kdfParams, forceFull, initialMode)
		if done {
			return status, err
		}
		// 412 ETag 冲突：重新拉取并合并后重试
		initialMode = "" // 仅首次执行归档/备份动作，重试阶段按正常合并执行
		initialized = true
	}

	err = errors.New("同步冲突重试次数耗尽（412），请稍后重试")
	e.mu.Lock()
	e.recordErrorLocked(err, true)
	st := e.statusLocked()
	e.mu.Unlock()
	return st, err
}

func (e *Engine) syncOnceAttempt(
	ctx context.Context,
	client *WebDAVClient,
	passphrase string,
	scopes Scopes,
	deviceID string,
	initialized bool,
	kdfParams KDFParams,
	forceFull bool,
	initialMode string,
) (done bool, status SyncStatus, err error) {
	remoteRaw, remoteETag, getErr := client.Get(ctx, "manifest.json")
	remoteExists := getErr == nil
	if getErr != nil && !IsNotFound(getErr) {
		e.mu.Lock()
		e.recordErrorLocked(getErr, !IsAuthError(getErr))
		st := e.statusLocked()
		e.mu.Unlock()
		return true, st, getErr
	}

	var remoteManifest Manifest
	var mk []byte
	etagSupported := true

	if remoteExists {
		if err := json.Unmarshal(remoteRaw, &remoteManifest); err != nil {
			e.mu.Lock()
			e.recordErrorLocked(fmt.Errorf("远端 manifest.json 解析失败: %w", err), false)
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, err
		}
		// §1.3 / §4.6：未知高版本 Schema 只读拒写
		if remoteManifest.SchemaVersion > CurrentSchemaVersion {
			e.mu.Lock()
			e.recordErrorLocked(ErrSchemaTooHigh, false)
			e.remoteSummary = &RemoteSummary{
				Exists:        true,
				SchemaVersion: remoteManifest.SchemaVersion,
				SchemaTooHigh: true,
				Revision:      remoteManifest.Revision,
				UpdatedAtMs:   remoteManifest.UpdatedAtMs,
				UpdatedBy:     remoteManifest.UpdatedBy,
				ETagSupported: remoteETag != "",
			}
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, ErrSchemaTooHigh
		}
		if remoteETag == "" {
			etagSupported = false
		}
		mk, err = UnlockMasterKey(passphrase, remoteManifest.Encryption)
		if err != nil {
			e.mu.Lock()
			e.recordErrorLocked(err, false)
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, err
		}

		// §4.5.3：首次接入已存在 manifest.json 且尚未由用户选择模式 → 严禁自动覆盖或静默推送！
		if !initialized && initialMode == "" {
			sum, _ := e.inspectManifest(ctx, client, passphrase)
			e.mu.Lock()
			e.state.NeedsInitial = true
			e.state.LastState = StateNeedsInitialChoice
			e.state.ETagSupported = etagSupported
			if !etagSupported {
				e.state.Warning = WarnETagUnsupported
			}
			e.remoteSummary = sum
			_ = e.saveStateLocked()
			e.emitStatusLocked(true)
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, ErrNeedsInitialChoice
		}
	} else {
		// 远端尚无同步库，初始化新库
		meta, derivedMK, nerr := NewEncryptionMeta(passphrase, kdfParams)
		if nerr != nil {
			e.mu.Lock()
			e.recordErrorLocked(nerr, false)
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, nerr
		}
		mk = derivedMK
		remoteManifest = Manifest{
			SchemaVersion:       CurrentSchemaVersion,
			MinCompatibleSchema: 1,
			Encryption:          meta,
			Revision:            0,
			Blobs:               map[string]BlobMeta{},
			Devices:             map[string]int64{},
		}
	}

	// 快速短路：远端 revision 未变化且本地无脏分片
	e.mu.Lock()
	localRev := e.state.LastRevision
	hasDirty := len(e.dirtyBlobs) > 0
	e.mu.Unlock()
	if remoteExists && initialMode == "" && !forceFull && !hasDirty && initialized && remoteManifest.Revision == localRev {
		e.mu.Lock()
		e.state.LastState = StateIdle
		e.state.LastManifestETag = remoteETag
		e.state.ETagSupported = etagSupported
		e.state.BackoffStep = 0
		e.state.NextRetryAt = 0
		e.state.LastSyncAt = e.nowFn()
		if !etagSupported {
			e.state.Warning = WarnETagUnsupported
		}
		_ = e.saveStateLocked()
		e.emitStatusLocked(false)
		st := e.statusLocked()
		e.mu.Unlock()
		return true, st, nil
	}

	e.mu.Lock()
	e.state.LastState = StateMerging
	e.emitStatusLocked(true)
	e.mu.Unlock()

	now := e.nowFn()

	// 以云端为准：先本地快照备份再覆盖
	if initialMode == "pull_overwrite" {
		if _, berr := e.adapter.BackupBeforeOverwrite(); berr != nil {
			e.mu.Lock()
			e.recordErrorLocked(fmt.Errorf("覆盖前备份本地数据失败: %w", berr), false)
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, berr
		}
		for _, blob := range enabledBlobs(scopes) {
			if _, ok := remoteManifest.Blobs[blob]; !ok {
				continue
			}
			rEnv, derr := e.downloadAndDecryptBlob(ctx, client, mk, remoteManifest.SchemaVersion, blob)
			if derr != nil {
				e.mu.Lock()
				e.recordErrorLocked(derr, false)
				st := e.statusLocked()
				e.mu.Unlock()
				return true, st, derr
			}
			if aerr := e.applyEnvelopeToLocal(blob, rEnv, scopes); aerr != nil {
				e.mu.Lock()
				e.recordErrorLocked(aerr, false)
				st := e.statusLocked()
				e.mu.Unlock()
				return true, st, aerr
			}
			e.mu.Lock()
			e.state.Envelopes[blob] = rEnv.Clone()
			e.state.BlobSyncAt[blob] = now
			e.state.BlobSHA256[blob] = remoteManifest.Blobs[blob].SHA256
			e.mu.Unlock()
		}
		e.mu.Lock()
		e.state.Initialized = true
		e.state.NeedsInitial = false
		e.state.LastRevision = remoteManifest.Revision
		e.state.LastManifestETag = remoteETag
		e.state.LastSyncAt = now
		e.state.LastState = StateIdle
		e.state.LastError = ""
		e.state.ETagSupported = etagSupported
		e.state.BackoffStep = 0
		e.state.NextRetryAt = 0
		e.remoteSummary = nil
		if !etagSupported {
			e.state.Warning = WarnETagUnsupported
		}
		e.dirtyBlobs = map[string]bool{}
		_ = e.saveStateLocked()
		e.emitStatusLocked(true)
		st := e.statusLocked()
		e.mu.Unlock()
		_ = e.uploadDeviceInfo(ctx, client, now)
		return true, st, nil
	}

	// 以本地为准：先归档远端旧 manifest.json 为 manifest.bak.<ts>.json
	if initialMode == "push_overwrite" && remoteExists {
		bakName := fmt.Sprintf("manifest.bak.%d.json", now)
		if _, berr := client.Put(ctx, bakName, remoteRaw, "application/json", ""); berr != nil {
			e.mu.Lock()
			e.recordErrorLocked(fmt.Errorf("归档云端旧 manifest 失败: %w", berr), !IsAuthError(berr))
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, berr
		}
	}

	blobsToUpload := map[string][]byte{}
	blobsMeta := make(map[string]BlobMeta, len(remoteManifest.Blobs))
	for k, v := range remoteManifest.Blobs {
		blobsMeta[k] = v
	}
	nextEnvs := map[string]Envelope{}
	needManifestCommit := !remoteExists || initialMode == "push_overwrite"

	// 计算最小活跃设备同步水位供 Tombstone 90 天 GC 使用
	minDevSync := int64(0)
	for _, ts := range remoteManifest.Devices {
		if ts > 0 && (minDevSync == 0 || ts < minDevSync) {
			minDevSync = ts
		}
	}
	if minDevSync == 0 || (now > 0 && now < minDevSync) {
		minDevSync = now
	}

	var allTombstones []TombstoneRef

	for _, blob := range enabledBlobs(scopes) {
		localEnv, err := e.buildLocalEnvelope(blob, scopes)
		if err != nil {
			e.mu.Lock()
			e.recordErrorLocked(err, false)
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, err
		}

		var merged Envelope
		uploadThis := false

		if initialMode == "push_overwrite" {
			merged = localEnv
			uploadThis = true
		} else if rMeta, inRemote := remoteManifest.Blobs[blob]; inRemote {
			e.mu.Lock()
			knownSHA := e.state.BlobSHA256[blob]
			e.mu.Unlock()
			var rEnv Envelope
			if forceFull || !initialized || knownSHA != rMeta.SHA256 || initialMode == "merge" {
				rEnv, err = e.downloadAndDecryptBlob(ctx, client, mk, remoteManifest.SchemaVersion, blob)
				if err != nil {
					e.mu.Lock()
					e.recordErrorLocked(err, false)
					st := e.statusLocked()
					e.mu.Unlock()
					return true, st, err
				}
				for _, rv := range rEnv.Entries {
					e.clock.Observe(rv.HLC)
				}
			} else {
				e.mu.Lock()
				rEnv = e.state.Envelopes[blob].Clone()
				e.mu.Unlock()
			}
			mres := MergeEnvelopes(localEnv, rEnv, blob)
			merged = mres.Merged
			if mres.NeedApply {
				if err := e.applyEnvelopeToLocal(blob, merged, scopes); err != nil {
					e.mu.Lock()
					e.recordErrorLocked(err, false)
					st := e.statusLocked()
					e.mu.Unlock()
					return true, st, err
				}
			}
			if mres.NeedUpload {
				uploadThis = true
			}
		} else {
			merged = localEnv
			if len(merged.Entries) > 0 {
				uploadThis = true
			}
		}

		// 执行 90 天 Tombstone GC（仅当所有活跃设备水位均晚于墓碑）
		if removed := TombstoneGC(&merged, now, minDevSync, DefaultTombstoneMaxAge); removed > 0 {
			uploadThis = true
		}
		for k, ent := range merged.Entries {
			if ent.Deleted {
				h, _ := ParseHLC(ent.HLC)
				allTombstones = append(allTombstones, TombstoneRef{
					Blob:        blob,
					Key:         k,
					HLC:         ent.HLC,
					DeletedAtMs: h.WallMs,
				})
			}
		}

		nextEnvs[blob] = merged.Clone()

		if uploadThis {
			plain, merr := json.Marshal(merged)
			if merr != nil {
				e.mu.Lock()
				e.recordErrorLocked(merr, false)
				st := e.statusLocked()
				e.mu.Unlock()
				return true, st, merr
			}
			sealed, eerr := EncryptBlob(mk, CurrentSchemaVersion, blob, plain)
			if eerr != nil {
				e.mu.Lock()
				e.recordErrorLocked(eerr, false)
				st := e.statusLocked()
				e.mu.Unlock()
				return true, st, eerr
			}
			blobsToUpload[blob] = sealed
			blobsMeta[blob] = BlobMeta{
				SHA256:      SHA256Hex(sealed),
				Bytes:       len(sealed),
				HLC:         e.clock.Now(),
				UpdatedAtMs: now,
			}
			needManifestCommit = true
		}
	}

	var finalRev int64 = remoteManifest.Revision
	var finalETag = remoteETag

	if needManifestCommit {
		e.mu.Lock()
		e.state.LastState = StateUploading
		e.emitStatusLocked(true)
		e.mu.Unlock()

		// 同步集中 tombstone 索引归档（可选辅助文件）
		if len(allTombstones) > 0 {
			tbEnv := NewEnvelope()
			hlc := e.clock.Now()
			for _, ref := range allTombstones {
				_ = tbEnv.SetEntry(ref.Blob+":"+ref.Key, ref, hlc)
			}
			if tbPlain, merr := json.Marshal(tbEnv); merr == nil {
				if tbSealed, eerr := EncryptBlob(mk, CurrentSchemaVersion, "tombstones", tbPlain); eerr == nil {
					_, _ = client.Put(ctx, "blobs/tombstones.enc", tbSealed, "application/octet-stream", "")
				}
			}
		}

		// 先上传各变更密文分片
		for blob, sealed := range blobsToUpload {
			if _, uerr := client.Put(ctx, blobRemotePath(blob), sealed, "application/octet-stream", ""); uerr != nil {
				e.mu.Lock()
				e.recordErrorLocked(uerr, !IsAuthError(uerr))
				st := e.statusLocked()
				e.mu.Unlock()
				return true, st, uerr
			}
		}

		// 不支持 ETag 时：写前二次校验远端 manifest revision
		if remoteExists && !etagSupported {
			if checkRaw, _, cerr := client.Get(ctx, "manifest.json"); cerr == nil {
				var checkM Manifest
				if json.Unmarshal(checkRaw, &checkM) == nil && checkM.Revision != remoteManifest.Revision {
					return false, SyncStatus{}, nil
				}
			}
		}

		devices := map[string]int64{}
		for k, v := range remoteManifest.Devices {
			devices[k] = v
		}
		devices[deviceID] = now

		nextManifest := Manifest{
			SchemaVersion:       CurrentSchemaVersion,
			MinCompatibleSchema: 1,
			Encryption:          remoteManifest.Encryption,
			Revision:            remoteManifest.Revision + 1,
			UpdatedAtMs:         now,
			UpdatedBy:           deviceID,
			Blobs:               blobsMeta,
			Devices:             devices,
		}
		mBytes, merr := json.MarshalIndent(nextManifest, "", "  ")
		if merr != nil {
			e.mu.Lock()
			e.recordErrorLocked(merr, false)
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, merr
		}

		ifMatch := ""
		if remoteExists && etagSupported {
			ifMatch = remoteETag
		}
		newETag, perr := client.Put(ctx, "manifest.json", mBytes, "application/json", ifMatch)
		if perr != nil {
			if IsPreconditionFailed(perr) {
				// 触发 412 重拉取重合并
				return false, SyncStatus{}, nil
			}
			e.mu.Lock()
			e.recordErrorLocked(perr, !IsAuthError(perr))
			st := e.statusLocked()
			e.mu.Unlock()
			return true, st, perr
		}
		if newETag == "" {
			etagSupported = false
			// 降级回读校验竞争写入
			if readRaw, _, rerr := client.Get(ctx, "manifest.json"); rerr == nil {
				var readM Manifest
				if json.Unmarshal(readRaw, &readM) == nil &&
					(readM.UpdatedBy != nextManifest.UpdatedBy || readM.Revision != nextManifest.Revision) {
					return false, SyncStatus{}, nil
				}
			}
		}
		finalRev = nextManifest.Revision
		finalETag = newETag
	}

	_ = e.uploadDeviceInfo(ctx, client, now)

	e.mu.Lock()
	for blob, env := range nextEnvs {
		e.state.Envelopes[blob] = env
		e.state.BlobSyncAt[blob] = now
		if meta, ok := blobsMeta[blob]; ok {
			e.state.BlobSHA256[blob] = meta.SHA256
		}
	}
	e.state.Initialized = true
	e.state.NeedsInitial = false
	e.state.LastRevision = finalRev
	e.state.LastManifestETag = finalETag
	e.state.LastSyncAt = now
	e.state.LastState = StateIdle
	e.state.LastError = ""
	e.state.ETagSupported = etagSupported
	e.state.BackoffStep = 0
	e.state.NextRetryAt = 0
	e.remoteSummary = nil
	if !etagSupported {
		e.state.Warning = WarnETagUnsupported
	} else if IsInsecureHTTP(e.state.Endpoint) {
		e.state.Warning = WarnInsecureHTTP
	} else {
		e.state.Warning = ""
	}
	if _, uploadedHist := blobsToUpload["history"]; uploadedHist {
		e.lastHistPush = now
	}
	e.dirtyBlobs = map[string]bool{}
	_ = e.saveStateLocked()
	e.emitStatusLocked(true)
	st := e.statusLocked()
	e.mu.Unlock()
	return true, st, nil
}

func (e *Engine) uploadDeviceInfo(ctx context.Context, client *WebDAVClient, now int64) error {
	info := e.adapter.DeviceMeta()
	e.mu.Lock()
	if info.DeviceID == "" {
		info.DeviceID = e.state.DeviceID
	}
	if info.Platform == "" {
		info.Platform = e.platform
	}
	if info.AppVersion == "" {
		info.AppVersion = e.appVersion
	}
	e.mu.Unlock()
	info.LastSyncAt = now
	b, err := json.MarshalIndent(info, "", "  ")
	if err != nil {
		return err
	}
	_, err = client.Put(ctx, "devices/"+ShortDeviceID(info.DeviceID)+".json", b, "application/json", "")
	return err
}

func (e *Engine) buildLocalEnvelope(blob string, scopes Scopes) (Envelope, error) {
	items, err := e.adapter.ExportBlob(blob, scopes)
	if err != nil {
		return Envelope{}, err
	}
	e.mu.Lock()
	prev := e.state.Envelopes[blob].Clone()
	e.mu.Unlock()

	env := prev
	if env.Entries == nil {
		env.Entries = map[string]Entry{}
	}

	// 新增或内容变更的键：推进 HLC
	for k, raw := range items {
		comp := compactJSON(raw)
		old, exists := env.Entries[k]
		if !exists || old.Deleted || !bytes.Equal(compactJSON(old.Value), comp) {
			env.Entries[k] = Entry{
				HLC:     e.clock.Now(),
				Deleted: false,
				Value:   append(json.RawMessage(nil), comp...),
			}
		}
	}

	// 之前存在且未删除、但本地当前已消失的键：生成 Tombstone（deleted: true, value: null）！
	for k, old := range env.Entries {
		if old.Deleted {
			continue
		}
		if _, stillPresent := items[k]; !stillPresent {
			env.SetTombstone(k, e.clock.Now())
		}
	}

	return env, nil
}

func (e *Engine) applyEnvelopeToLocal(blob string, env Envelope, scopes Scopes) error {
	active := make(map[string]json.RawMessage, len(env.Entries))
	for k, ent := range env.Entries {
		if !ent.Deleted && len(bytes.TrimSpace(ent.Value)) > 0 && !bytes.Equal(bytes.TrimSpace(ent.Value), []byte("null")) {
			active[k] = ent.Value
		}
	}
	return e.adapter.ApplyBlob(blob, active, scopes)
}

func (e *Engine) recordErrorLocked(err error, retryable bool) {
	e.state.LastState = StateError
	e.state.LastError = err.Error()
	if retryable {
		step := e.state.BackoffStep
		if step >= len(backoffSchedule) {
			step = len(backoffSchedule) - 1
		}
		delay := backoffSchedule[step]
		e.state.NextRetryAt = e.nowFn() + delay.Milliseconds()
		if e.state.BackoffStep < len(backoffSchedule)-1 {
			e.state.BackoffStep++
		}
	}
	_ = e.saveStateLocked()
	e.emitStatusLocked(true)
}

// ChangePassphrase 验证旧口令并重加密全量云端分片（SPEC §4.3 / §4.7）。
func (e *Engine) ChangePassphrase(ctx context.Context, oldPass, newPass string) error {
	e.syncMu.Lock()
	defer e.syncMu.Unlock()

	if oldPass == "" || newPass == "" {
		return errors.New("旧口令与新口令均不能为空")
	}
	e.mu.Lock()
	client, _, err := e.newClientLocked()
	kdfParams := e.kdfParams
	deviceID := e.state.DeviceID
	e.mu.Unlock()
	if err != nil {
		return err
	}

	raw, etag, err := client.Get(ctx, "manifest.json")
	if err != nil {
		return err
	}
	var m Manifest
	if err := json.Unmarshal(raw, &m); err != nil {
		return err
	}
	if m.SchemaVersion > CurrentSchemaVersion {
		return ErrSchemaTooHigh
	}
	oldMK, err := UnlockMasterKey(oldPass, m.Encryption)
	if err != nil {
		return err
	}
	newMeta, newMK, err := NewEncryptionMeta(newPass, kdfParams)
	if err != nil {
		return err
	}
	now := e.nowFn()
	newBlobs := make(map[string]BlobMeta, len(m.Blobs))
	for blob := range m.Blobs {
		rel := blobRemotePath(blob)
		sealed, _, gerr := client.Get(ctx, rel)
		if gerr != nil {
			return gerr
		}
		plain, derr := DecryptBlob(oldMK, m.SchemaVersion, blob, sealed)
		if derr != nil {
			return derr
		}
		reSealed, eerr := EncryptBlob(newMK, CurrentSchemaVersion, blob, plain)
		if eerr != nil {
			return eerr
		}
		if _, perr := client.Put(ctx, rel, reSealed, "application/octet-stream", ""); perr != nil {
			return perr
		}
		newBlobs[blob] = BlobMeta{
			SHA256:      SHA256Hex(reSealed),
			Bytes:       len(reSealed),
			HLC:         e.clock.Now(),
			UpdatedAtMs: now,
		}
	}
	nextM := m
	nextM.SchemaVersion = CurrentSchemaVersion
	nextM.Encryption = newMeta
	nextM.Revision = m.Revision + 1
	nextM.UpdatedAtMs = now
	nextM.UpdatedBy = deviceID
	nextM.Blobs = newBlobs
	mBytes, err := json.MarshalIndent(nextM, "", "  ")
	if err != nil {
		return err
	}
	newETag, err := client.Put(ctx, "manifest.json", mBytes, "application/json", etag)
	if err != nil {
		return err
	}
	encNew, err := ProtectLocalSecret(newPass)
	if err != nil {
		return err
	}
	e.mu.Lock()
	e.state.PassphraseEnc = encNew
	e.state.LastRevision = nextM.Revision
	e.state.LastManifestETag = newETag
	for b, meta := range newBlobs {
		e.state.BlobSHA256[b] = meta.SHA256
	}
	_ = e.saveStateLocked()
	e.mu.Unlock()
	return nil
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

// ---------------------------------------------------------------- 默认真实存储适配器

type realDataAdapter struct{}

var prefsLocalOnlyKeys = map[string]bool{
	"ui_font":          true,
	"screenshot_dir":   true,
	"external_player":  true,
	"window_w":         true,
	"window_h":         true,
	"window_max":       true,
	"last_exe_path":    true,
	"theme_failed":     true,
	"dev_mode":         true,
}

func (a *realDataAdapter) DeviceMeta() DeviceInfo {
	snap := config.Snapshot()
	host, _ := os.Hostname()
	if host == "" {
		host = "LinPlayer"
	}
	return DeviceInfo{
		DeviceID: snap.DeviceID,
		Name:     host,
	}
}

func (a *realDataAdapter) LocalIsEmpty() bool {
	snap := config.Snapshot()
	if len(snap.AccountList) > 0 {
		return false
	}
	return len(history.Shared().LoadAll()) == 0
}

func (a *realDataAdapter) BackupBeforeOverwrite() (string, error) {
	ts := time.Now().Format("20060102-150405")
	dir := filepath.Join(paths.Root(), "backups", "pre-cloudsync-"+ts)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	files := []string{
		paths.ConfigFile(),
		paths.HistoryFile(),
		paths.HiddenResumeFile(),
		filepath.Join(paths.Root(), "source_favorites.json"),
		filepath.Join(paths.Root(), "source_links.json"),
	}
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			continue
		}
		_ = fsx.WriteFileAtomic(filepath.Join(dir, filepath.Base(f)), b, 0o600)
	}
	return dir, nil
}

func (a *realDataAdapter) ExportBlob(blob string, scopes Scopes) (map[string]json.RawMessage, error) {
	out := map[string]json.RawMessage{}
	snap := config.Snapshot()

	switch blob {
	case "accounts":
		for _, acc := range snap.AccountList {
			k := config.CanonicalServer(acc.Server)
			if k == "" {
				continue
			}
			b, err := json.Marshal(acc)
			if err == nil {
				out[k] = b
			}
		}

	case "prefs":
		if len(bytes.TrimSpace(snap.Prefs)) > 0 {
			m := map[string]json.RawMessage{}
			if err := json.Unmarshal(snap.Prefs, &m); err == nil {
				for k, v := range m {
					if prefsLocalOnlyKeys[k] {
						continue
					}
					if k == "calendar_unlock_order" && !scopes.Credentials {
						continue
					}
					if k == "ai_translate" && !scopes.Credentials {
						v = stripAIKey(v)
					}
					out[k] = v
				}
			}
		}

	case "credentials":
		if !scopes.Credentials {
			return out, nil
		}
		if len(bytes.TrimSpace(snap.Proxy)) > 0 && !bytes.Equal(bytes.TrimSpace(snap.Proxy), []byte("null")) {
			out["proxy"] = snap.Proxy
		}
		if len(bytes.TrimSpace(snap.SyncTrakt)) > 0 && !bytes.Equal(bytes.TrimSpace(snap.SyncTrakt), []byte("null")) {
			out["sync_trakt"] = snap.SyncTrakt
		}
		if len(bytes.TrimSpace(snap.SyncBangumi)) > 0 && !bytes.Equal(bytes.TrimSpace(snap.SyncBangumi), []byte("null")) {
			out["sync_bangumi"] = snap.SyncBangumi
		}
		if len(bytes.TrimSpace(snap.SyncDucklog)) > 0 && !bytes.Equal(bytes.TrimSpace(snap.SyncDucklog), []byte("null")) {
			out["sync_ducklog"] = snap.SyncDucklog
		}
		if len(bytes.TrimSpace(snap.Prefs)) > 0 {
			m := map[string]json.RawMessage{}
			if json.Unmarshal(snap.Prefs, &m) == nil {
				if v, ok := m["calendar_unlock_order"]; ok {
					out["calendar_unlock_order"] = v
				}
				if aiRaw, ok := m["ai_translate"]; ok {
					aiMap := map[string]json.RawMessage{}
					if json.Unmarshal(aiRaw, &aiMap) == nil {
						if k, has := aiMap["api_key"]; has {
							out["ai_api_key"] = k
						}
					}
				}
			}
		}

	case "danmaku_sources":
		if len(bytes.TrimSpace(snap.DanmakuSources)) > 0 {
			var list []map[string]any
			if err := json.Unmarshal(snap.DanmakuSources, &list); err == nil {
				for _, item := range list {
					id, _ := item["id"].(string)
					if id == "" || id == "uhd-builtin" {
						continue
					}
					b, err := json.Marshal(item)
					if err == nil {
						out[id] = b
					}
				}
			}
		}

	case "history":
		for _, rec := range history.Shared().LoadAll() {
			if rec.RecordID == "" {
				continue
			}
			b, err := json.Marshal(rec)
			if err == nil {
				out[rec.RecordID] = b
			}
		}

	case "hidden_resume":
		if b, err := os.ReadFile(paths.HiddenResumeFile()); err == nil && len(bytes.TrimSpace(b)) > 0 {
			var m map[string]map[string]int64
			if json.Unmarshal(b, &m) == nil {
				for sc, items := range m {
					for k, ts := range items {
						raw, _ := json.Marshal(ts)
						out[sc+"|"+k] = raw
					}
				}
			}
		}

	case "sources":
		if b, err := os.ReadFile(filepath.Join(paths.Root(), "source_favorites.json")); err == nil && len(bytes.TrimSpace(b)) > 0 {
			var favs []json.RawMessage
			if json.Unmarshal(b, &favs) == nil {
				for _, f := range favs {
					var probe struct {
						ServerID string         `json:"server_id"`
						Item     map[string]any `json:"item"`
					}
					if json.Unmarshal(f, &probe) == nil && probe.ServerID != "" {
						id, _ := probe.Item["id"].(string)
						if id != "" {
							out["fav:"+probe.ServerID+"#"+id] = f
						}
					}
				}
			}
		}
		if b, err := os.ReadFile(filepath.Join(paths.Root(), "source_links.json")); err == nil && len(bytes.TrimSpace(b)) > 0 {
			var links []SourceLinkEdge
			if json.Unmarshal(b, &links) == nil {
				for _, l := range links {
					if key, nf, nt, ok := LinkEdgeKey(l.From, l.To); ok {
						raw, _ := json.Marshal(SourceLinkEdge{From: nf, To: nt})
						out[key] = raw
					}
				}
			}
		}

	case "tvbox":
		if b, err := os.ReadFile(filepath.Join(paths.Root(), "tvbox.json")); err == nil && len(bytes.TrimSpace(b)) > 0 {
			m := map[string]json.RawMessage{}
			if json.Unmarshal(b, &m) == nil {
				for k, v := range m {
					if k == "parsers" || k == "parses" {
						continue // SPEC §4.1：不同步解析接口列表
					}
					out[k] = v
				}
			}
		}
	}

	return out, nil
}

func (a *realDataAdapter) ApplyBlob(blob string, active map[string]json.RawMessage, scopes Scopes) error {
	switch blob {
	case "accounts":
		return config.Update(func(c *config.AppConfig) error {
			activeServer := ""
			if c.Active != nil && *c.Active >= 0 && *c.Active < len(c.AccountList) {
				activeServer = config.CanonicalServer(c.AccountList[*c.Active].Server)
			}
			var list []config.Account
			keys := make([]string, 0, len(active))
			for k := range active {
				keys = append(keys, k)
			}
			sort.Strings(keys)
			for _, k := range keys {
				var acc config.Account
				if err := json.Unmarshal(active[k], &acc); err == nil && acc.Server != "" {
					list = append(list, acc)
				}
			}
			c.AccountList = list
			// 锚定 c.Active，避免跨端同步后下标漂移
			if activeServer != "" {
				found := false
				for i, acc := range c.AccountList {
					if config.CanonicalServer(acc.Server) == activeServer {
						idx := i
						c.Active = &idx
						found = true
						break
					}
				}
				if !found {
					if len(c.AccountList) > 0 {
						idx := 0
						c.Active = &idx
					} else {
						c.Active = nil
					}
				}
			} else if len(c.AccountList) > 0 && c.Active == nil {
				idx := 0
				c.Active = &idx
			}
			return nil
		})

	case "prefs":
		return config.Update(func(c *config.AppConfig) error {
			cur := map[string]json.RawMessage{}
			if len(bytes.TrimSpace(c.Prefs)) > 0 {
				_ = json.Unmarshal(c.Prefs, &cur)
			}
			for k, v := range active {
				if prefsLocalOnlyKeys[k] {
					continue
				}
				if k == "ai_translate" && !scopes.Credentials {
					// 保留本机已有 API Key
					cur[k] = mergeAIKeepLocalKey(cur[k], v)
					continue
				}
				cur[k] = v
			}
			b, err := json.Marshal(cur)
			if err != nil {
				return err
			}
			c.Prefs = b
			return nil
		})

	case "credentials":
		if !scopes.Credentials {
			return nil
		}
		return config.Update(func(c *config.AppConfig) error {
			if v, ok := active["proxy"]; ok {
				c.Proxy = v
			}
			if v, ok := active["sync_trakt"]; ok {
				c.SyncTrakt = v
			}
			if v, ok := active["sync_bangumi"]; ok {
				c.SyncBangumi = v
			}
			if v, ok := active["sync_ducklog"]; ok {
				c.SyncDucklog = v
			}
			cur := map[string]json.RawMessage{}
			if len(bytes.TrimSpace(c.Prefs)) > 0 {
				_ = json.Unmarshal(c.Prefs, &cur)
			}
			changed := false
			if v, ok := active["calendar_unlock_order"]; ok {
				cur["calendar_unlock_order"] = v
				changed = true
			}
			if v, ok := active["ai_api_key"]; ok {
				aiMap := map[string]json.RawMessage{}
				if oldAI, has := cur["ai_translate"]; has {
					_ = json.Unmarshal(oldAI, &aiMap)
				}
				aiMap["api_key"] = v
				if b, err := json.Marshal(aiMap); err == nil {
					cur["ai_translate"] = b
					changed = true
				}
			}
			if changed {
				if b, err := json.Marshal(cur); err == nil {
					c.Prefs = b
				}
			}
			return nil
		})

	case "danmaku_sources":
		return config.Update(func(c *config.AppConfig) error {
			var list []json.RawMessage
			keys := make([]string, 0, len(active))
			for k := range active {
				if k != "uhd-builtin" {
					keys = append(keys, k)
				}
			}
			sort.Strings(keys)
			for _, k := range keys {
				list = append(list, active[k])
			}
			b, err := json.Marshal(list)
			if err != nil {
				return err
			}
			c.DanmakuSources = b
			return nil
		})

	case "history":
		var recs []history.Record
		for _, raw := range active {
			var r history.Record
			if err := json.Unmarshal(raw, &r); err == nil && r.RecordID != "" {
				recs = append(recs, r)
			}
		}
		store := history.Shared()
		existing := store.LoadAll()
		keep := make(map[string]bool, len(recs))
		for _, r := range recs {
			keep[r.RecordID] = true
		}
		for _, e := range existing {
			if !keep[e.RecordID] {
				_ = store.DeleteRecord(e.RecordID)
			}
		}
		if len(recs) > 0 {
			return store.SaveRecords(recs)
		}
		return nil

	case "hidden_resume":
		out := map[string]map[string]int64{}
		for ck, raw := range active {
			idx := strings.LastIndexByte(ck, '|')
			if idx <= 0 {
				continue
			}
			sc := ck[:idx]
			itemK := ck[idx+1:]
			var ts int64
			if err := json.Unmarshal(raw, &ts); err != nil {
				continue
			}
			if out[sc] == nil {
				out[sc] = map[string]int64{}
			}
			out[sc][itemK] = ts
		}
		b, err := json.MarshalIndent(out, "", "  ")
		if err != nil {
			return err
		}
		if err := fsx.WriteFileAtomic(paths.HiddenResumeFile(), b, 0o600); err != nil {
			return err
		}
		emby.LoadHiddenResume()
		return nil

	case "sources":
		var favs []json.RawMessage
		var links []SourceLinkEdge
		for k, raw := range active {
			switch {
			case strings.HasPrefix(k, "fav:"):
				favs = append(favs, raw)
			case strings.HasPrefix(k, "link:"):
				var l SourceLinkEdge
				if err := json.Unmarshal(raw, &l); err == nil && l.From != "" && l.To != "" {
					links = append(links, l)
				}
			}
		}
		if favs == nil {
			favs = []json.RawMessage{}
		}
		if links == nil {
			links = []SourceLinkEdge{}
		}
		if fb, err := json.Marshal(favs); err == nil {
			if err := fsx.WriteFileAtomic(filepath.Join(paths.Root(), "source_favorites.json"), fb, 0o644); err != nil {
				return err
			}
		}
		if lb, err := json.Marshal(links); err == nil {
			if err := fsx.WriteFileAtomic(filepath.Join(paths.Root(), "source_links.json"), lb, 0o644); err != nil {
				return err
			}
		}
		return nil

	case "tvbox":
		p := filepath.Join(paths.Root(), "tvbox.json")
		cur := map[string]json.RawMessage{}
		if b, err := os.ReadFile(p); err == nil && len(bytes.TrimSpace(b)) > 0 {
			_ = json.Unmarshal(b, &cur)
		}
		for k, v := range active {
			if k == "parsers" || k == "parses" {
				continue
			}
			cur[k] = v
		}
		b, err := json.MarshalIndent(cur, "", "  ")
		if err != nil {
			return err
		}
		return fsx.WriteFileAtomic(p, b, 0o644)
	}

	return nil
}

func stripAIKey(raw json.RawMessage) json.RawMessage {
	m := map[string]json.RawMessage{}
	if err := json.Unmarshal(raw, &m); err != nil {
		return raw
	}
	delete(m, "api_key")
	b, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return b
}

func mergeAIKeepLocalKey(localRaw, remoteRaw json.RawMessage) json.RawMessage {
	rm := map[string]json.RawMessage{}
	if err := json.Unmarshal(remoteRaw, &rm); err != nil {
		return remoteRaw
	}
	lm := map[string]json.RawMessage{}
	if len(bytes.TrimSpace(localRaw)) > 0 {
		_ = json.Unmarshal(localRaw, &lm)
	}
	if key, ok := lm["api_key"]; ok {
		rm["api_key"] = key
	} else {
		delete(rm, "api_key")
	}
	b, err := json.Marshal(rm)
	if err != nil {
		return remoteRaw
	}
	return b
}
