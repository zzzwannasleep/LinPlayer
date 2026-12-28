package cloudsync

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
)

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
