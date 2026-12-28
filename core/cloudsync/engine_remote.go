package cloudsync

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
)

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
