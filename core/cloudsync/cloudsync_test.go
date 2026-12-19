package cloudsync

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/paths"
)

// ---------------------------------------------------------------- 内存 WebDAV Mock 服务器

type mockDAVObject struct {
	data        []byte
	contentType string
	etag        string
}

type mockWebDAV struct {
	mu          sync.Mutex
	server      *httptest.Server
	dirs        map[string]bool
	files       map[string]mockDAVObject
	seq         int
	disableETag bool
	requireAuth bool
	username    string
	password    string
	// beforePut 钩子用于模拟并发写导致的 HTTP 412 冲突
	beforePut func(path string, req *http.Request, d *mockWebDAV) (injectedStatus int)
	putCount  map[string]int
}

func newMockWebDAV() *mockWebDAV {
	d := &mockWebDAV{
		dirs:     map[string]bool{"/": true},
		files:    map[string]mockDAVObject{},
		putCount: map[string]int{},
	}
	d.server = httptest.NewServer(http.HandlerFunc(d.serveHTTP))
	return d
}

func (d *mockWebDAV) close() { d.server.Close() }

func (d *mockWebDAV) url() string { return d.server.URL }

func (d *mockWebDAV) nextETag() string {
	d.seq++
	return fmt.Sprintf(`"etag-%d"`, d.seq)
}

func (d *mockWebDAV) serveHTTP(w http.ResponseWriter, r *http.Request) {
	if d.requireAuth {
		u, p, ok := r.BasicAuth()
		if !ok || u != d.username || p != d.password {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
	}
	p := r.URL.Path
	switch r.Method {
	case "PROPFIND":
		w.Header().Set("Content-Type", "application/xml; charset=utf-8")
		w.WriteHeader(http.StatusMultiStatus)
		_, _ = w.Write([]byte(`<multistatus/>`))

	case "MKCOL":
		d.mu.Lock()
		clean := strings.TrimRight(p, "/")
		if clean == "" {
			clean = "/"
		}
		if d.dirs[clean] {
			d.mu.Unlock()
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		d.dirs[clean] = true
		d.mu.Unlock()
		w.WriteHeader(http.StatusCreated)

	case http.MethodHead:
		d.mu.Lock()
		obj, ok := d.files[p]
		noETag := d.disableETag
		d.mu.Unlock()
		if !ok {
			if p == "/" {
				w.WriteHeader(http.StatusOK)
				return
			}
			w.WriteHeader(http.StatusNotFound)
			return
		}
		if !noETag && obj.etag != "" {
			w.Header().Set("ETag", obj.etag)
		}
		w.WriteHeader(http.StatusOK)

	case http.MethodGet:
		d.mu.Lock()
		obj, ok := d.files[p]
		noETag := d.disableETag
		d.mu.Unlock()
		if !ok {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		if !noETag && obj.etag != "" {
			w.Header().Set("ETag", obj.etag)
		}
		if obj.contentType != "" {
			w.Header().Set("Content-Type", obj.contentType)
		}
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(obj.data)

	case http.MethodPut:
		body, _ := io.ReadAll(r.Body)
		if d.beforePut != nil {
			if st := d.beforePut(p, r, d); st != 0 {
				w.WriteHeader(st)
				return
			}
		}
		d.mu.Lock()
		defer d.mu.Unlock()
		ifMatch := strings.TrimSpace(r.Header.Get("If-Match"))
		cur, exists := d.files[p]
		if !d.disableETag && ifMatch != "" && exists && cur.etag != ifMatch {
			w.WriteHeader(http.StatusPreconditionFailed)
			return
		}
		etag := d.nextETag()
		d.files[p] = mockDAVObject{
			data:        append([]byte(nil), body...),
			contentType: r.Header.Get("Content-Type"),
			etag:        etag,
		}
		d.putCount[p]++
		if !d.disableETag {
			w.Header().Set("ETag", etag)
		}
		if exists {
			w.WriteHeader(http.StatusNoContent)
		} else {
			w.WriteHeader(http.StatusCreated)
		}

	case http.MethodDelete:
		d.mu.Lock()
		_, ok := d.files[p]
		delete(d.files, p)
		d.mu.Unlock()
		if !ok {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		w.WriteHeader(http.StatusNoContent)

	default:
		w.WriteHeader(http.StatusMethodNotAllowed)
	}
}

func (d *mockWebDAV) hasFile(sub string) bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	_, ok := d.files["/"+SyncRootPrefix+"/"+strings.TrimLeft(sub, "/")]
	return ok
}

func (d *mockWebDAV) getFile(sub string) ([]byte, bool) {
	d.mu.Lock()
	defer d.mu.Unlock()
	obj, ok := d.files["/"+SyncRootPrefix+"/"+strings.TrimLeft(sub, "/")]
	if !ok {
		return nil, false
	}
	return append([]byte(nil), obj.data...), true
}

func (d *mockWebDAV) listFiles(prefix string) []string {
	d.mu.Lock()
	defer d.mu.Unlock()
	var out []string
	full := "/" + SyncRootPrefix + "/" + strings.TrimLeft(prefix, "/")
	for k := range d.files {
		if strings.HasPrefix(k, full) {
			out = append(out, k)
		}
	}
	return out
}

// ---------------------------------------------------------------- 内存 DataAdapter

type memAdapter struct {
	mu          sync.Mutex
	deviceID    string
	data        map[string]map[string]json.RawMessage
	backupCount int
	backupDir   string
}

func newMemAdapter(deviceID, backupBase string) *memAdapter {
	return &memAdapter{
		deviceID:  deviceID,
		data:      map[string]map[string]json.RawMessage{},
		backupDir: backupBase,
	}
}

func (m *memAdapter) set(blob, key string, val any) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.data[blob] == nil {
		m.data[blob] = map[string]json.RawMessage{}
	}
	b, _ := json.Marshal(val)
	m.data[blob][key] = b
}

func (m *memAdapter) del(blob, key string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.data[blob] != nil {
		delete(m.data[blob], key)
	}
}

func (m *memAdapter) get(blob, key string) (string, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	b, ok := m.data[blob][key]
	if !ok {
		return "", false
	}
	return string(b), true
}

func (m *memAdapter) count(blob string) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return len(m.data[blob])
}

func (m *memAdapter) ExportBlob(blob string, _ Scopes) (map[string]json.RawMessage, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := map[string]json.RawMessage{}
	for k, v := range m.data[blob] {
		cp := make(json.RawMessage, len(v))
		copy(cp, v)
		out[k] = cp
	}
	return out, nil
}

func (m *memAdapter) ApplyBlob(blob string, active map[string]json.RawMessage, _ Scopes) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	dst := map[string]json.RawMessage{}
	for k, v := range active {
		cp := make(json.RawMessage, len(v))
		copy(cp, v)
		dst[k] = cp
	}
	m.data[blob] = dst
	return nil
}

func (m *memAdapter) BackupBeforeOverwrite() (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.backupCount++
	dir := filepath.Join(m.backupDir, "backups", fmt.Sprintf("pre-cloudsync-%d", time.Now().UnixNano()))
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	b, _ := json.Marshal(m.data)
	if err := os.WriteFile(filepath.Join(dir, "snapshot.json"), b, 0o600); err != nil {
		return "", err
	}
	return dir, nil
}

func (m *memAdapter) LocalIsEmpty() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return len(m.data["accounts"]) == 0 && len(m.data["history"]) == 0
}

func (m *memAdapter) DeviceMeta() DeviceInfo {
	return DeviceInfo{DeviceID: m.deviceID, Name: m.deviceID, Platform: "test", AppVersion: "1.0.0"}
}

func fastKDF() KDFParams {
	return KDFParams{Time: 1, MemoryKB: 8192, Threads: 1}
}

func strPtr(s string) *string { return &s }

// ---------------------------------------------------------------- 核心验收大测试（SPEC §9.1）

func TestCloudSync_E2EE_Tombstone_ETag_EmptyLocal(t *testing.T) {
	ctx := context.Background()

	// 1. E2EE 零知识加密、错口令拒解、篡改拒解、AAD 分片/版本绑定验证
	t.Run("E2EE_KeyCheck_Tamper_AAD", func(t *testing.T) {
		meta, mk, err := NewEncryptionMeta("correct-horse-battery", fastKDF())
		if err != nil {
			t.Fatalf("NewEncryptionMeta failed: %v", err)
		}
		if _, err := UnlockMasterKey("wrong-passphrase", meta); !errors.Is(err, ErrInvalidPassphrase) {
			t.Fatalf("expected ErrInvalidPassphrase, got %v", err)
		}
		unlocked, err := UnlockMasterKey("correct-horse-battery", meta)
		if err != nil {
			t.Fatalf("UnlockMasterKey failed: %v", err)
		}
		plain := []byte(`{"entries":{"k":{"hlc":"1000000000000:0001:a","deleted":false,"value":"v"}}}`)
		sealed, err := EncryptBlob(unlocked, CurrentSchemaVersion, "prefs", plain)
		if err != nil {
			t.Fatalf("EncryptBlob failed: %v", err)
		}
		if string(sealed[:4]) != MagicLPE1 || sealed[4] != FormatVersion {
			t.Fatalf("unexpected LPE1 header: %q", sealed[:5])
		}
		got, err := DecryptBlob(mk, CurrentSchemaVersion, "prefs", sealed)
		if err != nil || string(got) != string(plain) {
			t.Fatalf("DecryptBlob roundtrip mismatch: err=%v got=%s", err, got)
		}
		// 篡改密文任意一字节必须验签失败
		tampered := append([]byte(nil), sealed...)
		tampered[len(tampered)-1] ^= 0xFF
		if _, err := DecryptBlob(mk, CurrentSchemaVersion, "prefs", tampered); !errors.Is(err, ErrTamperedCiphertext) {
			t.Fatalf("expected ErrTamperedCiphertext on tamper, got %v", err)
		}
		// AAD 绑定分片名与 schema 版本
		if _, err := DecryptBlob(mk, CurrentSchemaVersion, "history", sealed); !errors.Is(err, ErrTamperedCiphertext) {
			t.Fatalf("expected ErrTamperedCiphertext on wrong blob AAD, got %v", err)
		}
		if _, err := DecryptBlob(mk, CurrentSchemaVersion+1, "prefs", sealed); !errors.Is(err, ErrTamperedCiphertext) {
			t.Fatalf("expected ErrTamperedCiphertext on wrong schema AAD, got %v", err)
		}

		// 本地凭据保护 roundtrip
		prot, err := ProtectLocalSecret("my-secret-pass")
		if err != nil {
			t.Fatalf("ProtectLocalSecret failed: %v", err)
		}
		if strings.Contains(prot, "my-secret-pass") {
			t.Fatalf("protected secret leaked plaintext: %s", prot)
		}
		unprot, err := UnprotectLocalSecret(prot)
		if err != nil || unprot != "my-secret-pass" {
			t.Fatalf("UnprotectLocalSecret mismatch: err=%v got=%q", err, unprot)
		}
	})

	// 2. HLC 全序、history 60s 平局保护、source_links 边级合并 + Tombstone、90 天 GC
	t.Run("HLC_Merge_HistoryTie_SourceLinks_TombstoneGC", func(t *testing.T) {
		if CompareHLC("0000000001000:0001:devA", "0000000001000:0002:devA") >= 0 {
			t.Fatalf("expected counter tiebreak")
		}
		if CompareHLC("0000000001000:0002:deva", "0000000001000:0002:devb") >= 0 {
			t.Fatalf("expected deviceID tiebreak")
		}
		clk := NewClock("devA")
		clk.SetNowFunc(func() int64 { return 1_700_000_000_000 })
		h1 := clk.Now()
		h2 := clk.Now()
		if CompareHLC(h1, h2) >= 0 {
			t.Fatalf("expected monotonic HLC: %s vs %s", h1, h2)
		}
		// Observe 未来时钟必须推进本地
		hRemote := (HLC{WallMs: 1_700_000_010_000, Counter: 5, DeviceID: "devB"}).Format()
		h3 := clk.Observe(hRemote)
		if CompareHLC(h3, hRemote) <= 0 {
			t.Fatalf("expected Observe to advance past remote: %s vs %s", h3, hRemote)
		}

		// history 60s 内平局：Played=true 优先于较新 HLC 的 false
		lEnv := NewEnvelope()
		rEnv := NewEnvelope()
		_ = lEnv.SetEntry("rec1", map[string]any{"played": true, "last_position_ticks": 100}, "1700000000000:0001:deva")
		_ = rEnv.SetEntry("rec1", map[string]any{"played": false, "last_position_ticks": 500}, "1700000020000:0001:devb")
		mres := MergeEnvelopes(lEnv, rEnv, "history")
		if !strings.Contains(string(mres.Merged.Entries["rec1"].Value), `"played":true`) {
			t.Fatalf("expected played=true to win within 60s tie window: %s", mres.Merged.Entries["rec1"].Value)
		}

		// history 60s 内均未看完：较大进度胜出
		_ = lEnv.SetEntry("rec2", map[string]any{"played": false, "last_position_ticks": 900}, "1700000000000:0001:deva")
		_ = rEnv.SetEntry("rec2", map[string]any{"played": false, "last_position_ticks": 300}, "1700000015000:0001:devb")
		mres2 := MergeEnvelopes(lEnv, rEnv, "history")
		if !strings.Contains(string(mres2.Merged.Entries["rec2"].Value), `900`) {
			t.Fatalf("expected larger progress ticks to win within 60s: %s", mres2.Merged.Entries["rec2"].Value)
		}

		// source_links 边级并集 + tombstone
		lk1, nf1, nt1, _ := LinkEdgeKey("s2#2", "s1#1")
		lk2, nf2, nt2, _ := LinkEdgeKey("s1#1", "s3#3")
		slL := NewEnvelope()
		slR := NewEnvelope()
		_ = slL.SetEntry(lk1, SourceLinkEdge{From: nf1, To: nt1}, "1700000000000:0001:deva")
		slR.SetTombstone(lk1, "1700000090000:0001:devb")
		_ = slR.SetEntry(lk2, SourceLinkEdge{From: nf2, To: nt2}, "1700000090000:0002:devb")
		slRes := MergeSourceLinks(slL, slR)
		if !slRes.Merged.Entries[lk1].Deleted {
			t.Fatalf("expected edge tombstone to win for %s", lk1)
		}
		if slRes.Merged.Entries[lk2].Deleted || !strings.Contains(string(slRes.Merged.Entries[lk2].Value), "s3#3") {
			t.Fatalf("expected edge %s to be preserved in union", lk2)
		}

		// 90 天 Tombstone GC：未满足活跃设备水位时绝不删除
		gcEnv := NewEnvelope()
		oldWall := int64(1_700_000_000_000)
		nowMs := oldWall + (95 * 24 * time.Hour).Milliseconds()
		gcEnv.SetTombstone("old", (HLC{WallMs: oldWall, Counter: 1, DeviceID: "deva"}).Format())
		if removed := TombstoneGC(&gcEnv, nowMs, oldWall-1000, DefaultTombstoneMaxAge); removed != 0 {
			t.Fatalf("should NOT GC when active device sync watermark is older than tombstone")
		}
		if removed := TombstoneGC(&gcEnv, nowMs, oldWall+1000, DefaultTombstoneMaxAge); removed != 1 {
			t.Fatalf("expected 1 tombstone GC'd, got %d", removed)
		}
	})

	// 3. A 删除 + B 离线同步不复活
	t.Run("Tombstone_NoResurrection_BetweenTwoDevices", func(t *testing.T) {
		dav := newMockWebDAV()
		defer dav.close()
		now := int64(1_750_000_000_000)

		dirA := t.TempDir()
		adA := newMemAdapter("devA", dirA)
		adA.set("history", "ep1", map[string]any{"title": "E1", "played": false, "last_position_ticks": 100})
		adA.set("history", "ep2", map[string]any{"title": "E2", "played": false, "last_position_ticks": 200})
		engA := NewEngine(filepath.Join(dirA, "state.json"), adA)
		engA.SetKDFParams(fastKDF())
		engA.SetNowFunc(func() int64 { return now })
		if _, _, err := engA.SetConfig(ctx, SetConfigParams{
			Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("sync-pass-123"),
		}); err != nil {
			t.Fatalf("engA SetConfig: %v", err)
		}
		if _, err := engA.SyncNow(ctx, false); err != nil {
			t.Fatalf("engA initial SyncNow: %v", err)
		}

		// B 首次接入必须先经过 needs_initial_choice → merge
		dirB := t.TempDir()
		adB := newMemAdapter("devB", dirB)
		engB := NewEngine(filepath.Join(dirB, "state.json"), adB)
		engB.SetKDFParams(fastKDF())
		engB.SetNowFunc(func() int64 { return now + 1000 })
		_, sum, err := engB.SetConfig(ctx, SetConfigParams{
			Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("sync-pass-123"),
		})
		if err != nil {
			t.Fatalf("engB SetConfig: %v", err)
		}
		if sum == nil || !sum.Exists || engB.Status().State != StateNeedsInitialChoice {
			t.Fatalf("expected needs_initial_choice for B, got state=%s sum=%+v", engB.Status().State, sum)
		}
		if _, err := engB.ResolveInitial(ctx, InitialMerge); err != nil {
			t.Fatalf("engB ResolveInitial merge: %v", err)
		}
		if adB.count("history") != 2 {
			t.Fatalf("expected B to receive 2 history entries, got %d", adB.count("history"))
		}

		// A 在更晚时间删除 ep1（生成 tombstone），同时 B 离线修改 ep2
		now += 120_000
		adA.del("history", "ep1")
		engA.MarkDirty("history")
		if _, err := engA.SyncNow(ctx, false); err != nil {
			t.Fatalf("engA delete sync: %v", err)
		}

		// B 离线只改了 ep2，仍保有本地旧的 ep1 → 同步后 ep1 必须被删除且不复活！
		now += 10_000
		adB.set("history", "ep2", map[string]any{"title": "E2", "played": true, "last_position_ticks": 999})
		engB.MarkDirty("history")
		if _, err := engB.SyncNow(ctx, false); err != nil {
			t.Fatalf("engB sync after A delete: %v", err)
		}
		if _, exists := adB.get("history", "ep1"); exists {
			t.Fatalf("ep1 was resurrected on B after A deleted it!")
		}
		if v, ok := adB.get("history", "ep2"); !ok || !strings.Contains(v, `"played":true`) {
			t.Fatalf("expected B's ep2 update preserved, got %q", v)
		}

		// A 再同步应收到 B 的 ep2 更新，且 ep1 依然不存在
		now += 10_000
		if _, err := engA.SyncNow(ctx, false); err != nil {
			t.Fatalf("engA final sync: %v", err)
		}
		if _, exists := adA.get("history", "ep1"); exists {
			t.Fatalf("ep1 was resurrected on A!")
		}
		if v, ok := adA.get("history", "ep2"); !ok || !strings.Contains(v, `"played":true`) {
			t.Fatalf("expected A to receive B's ep2 update, got %q", v)
		}
	})

	// 4. 双端并发写触发 HTTP 412 → 自动重拉取重合并重试，零丢数据
	t.Run("ConcurrentWrite_412Retry_ZeroDataLoss", func(t *testing.T) {
		dav := newMockWebDAV()
		defer dav.close()
		now := int64(1_760_000_000_000)

		dirA := t.TempDir()
		adA := newMemAdapter("devA", dirA)
		adA.set("prefs", "theme", "dark")
		engA := NewEngine(filepath.Join(dirA, "state.json"), adA)
		engA.SetKDFParams(fastKDF())
		engA.SetNowFunc(func() int64 { return now })
		_, _, _ = engA.SetConfig(ctx, SetConfigParams{Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("p123456")})
		if _, err := engA.SyncNow(ctx, false); err != nil {
			t.Fatalf("engA init: %v", err)
		}

		dirB := t.TempDir()
		adB := newMemAdapter("devB", dirB)
		engB := NewEngine(filepath.Join(dirB, "state.json"), adB)
		engB.SetKDFParams(fastKDF())
		engB.SetNowFunc(func() int64 { return now + 100 })
		_, _, _ = engB.SetConfig(ctx, SetConfigParams{Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("p123456")})
		if _, err := engB.ResolveInitial(ctx, InitialMerge); err != nil {
			t.Fatalf("engB init merge: %v", err)
		}

		// 双方各自修改不同键
		now += 5000
		adA.set("prefs", "lang", "zh")
		adB.set("prefs", "speed", 1.5)
		engA.MarkDirty("prefs")
		engB.MarkDirty("prefs")

		// 在 A 第一次 PUT manifest.json 瞬间让 B 抢先提交，强制触发 412！
		var injectMu sync.Mutex
		injected := false
		dav.beforePut = func(p string, r *http.Request, d *mockWebDAV) int {
			if p != "/"+SyncRootPrefix+"/manifest.json" || r.Header.Get("If-Match") == "" {
				return 0
			}
			injectMu.Lock()
			if injected {
				injectMu.Unlock()
				return 0
			}
			injected = true
			injectMu.Unlock()

			// 异步让 B 抢先写入 manifest（此时 injected=true，B 的 PUT 不会再次触发注入）
			doneB := make(chan error, 1)
			go func() {
				_, err := engB.SyncNow(ctx, false)
				doneB <- err
			}()
			<-doneB
			return http.StatusPreconditionFailed
		}

		if _, err := engA.SyncNow(ctx, false); err != nil {
			t.Fatalf("engA SyncNow after 412 should recover, got: %v", err)
		}
		if _, ok := adA.get("prefs", "lang"); !ok {
			t.Fatalf("A lost its own pref 'lang' after 412 retry")
		}
		if _, ok := adA.get("prefs", "speed"); !ok {
			t.Fatalf("A did not merge B's pref 'speed' after 412 retry")
		}
	})

	// 5. 空本地接入非空云端：强制 needs_initial_choice 及 prefer_remote / prefer_local
	t.Run("EmptyLocal_InitialChoice_BackupAndArchive", func(t *testing.T) {
		dav := newMockWebDAV()
		defer dav.close()

		dirCloud := t.TempDir()
		adCloud := newMemAdapter("cloudSeed", dirCloud)
		adCloud.set("accounts", "https://emby.example", map[string]string{"name": "Main"})
		adCloud.set("history", "h1", map[string]any{"title": "Movie", "played": true})
		engSeed := NewEngine(filepath.Join(dirCloud, "state.json"), adCloud)
		engSeed.SetKDFParams(fastKDF())
		scopes := DefaultScopes()
		scopes.Accounts = true
		_, _, _ = engSeed.SetConfig(ctx, SetConfigParams{
			Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("seed-pass"), Scopes: &scopes,
		})
		if _, err := engSeed.SyncNow(ctx, false); err != nil {
			t.Fatalf("seed sync failed: %v", err)
		}

		// 空本地接入，直接调 SyncNow 也绝不允许静默覆盖云端！
		dirNew := t.TempDir()
		adNew := newMemAdapter("newDev", dirNew)
		engNew := NewEngine(filepath.Join(dirNew, "state.json"), adNew)
		engNew.SetKDFParams(fastKDF())
		_, _, _ = engNew.SetConfig(ctx, SetConfigParams{
			Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("seed-pass"), Scopes: &scopes,
		})
		st, err := engNew.SyncNow(ctx, false)
		if !errors.Is(err, ErrNeedsInitialChoice) || st.State != StateNeedsInitialChoice {
			t.Fatalf("expected ErrNeedsInitialChoice, got state=%s err=%v", st.State, err)
		}
		if st.RemoteSummary == nil || st.RemoteSummary.AccountCount != 1 || st.RemoteSummary.HistoryCount != 1 {
			t.Fatalf("unexpected remote summary: %+v", st.RemoteSummary)
		}

		// 选择 prefer_remote（先备份本地到 backups/pre-cloudsync-*）
		if _, err := engNew.ResolveInitial(ctx, InitialPreferRemote); err != nil {
			t.Fatalf("prefer_remote failed: %v", err)
		}
		if adNew.backupCount != 1 {
			t.Fatalf("expected local backup before prefer_remote, got %d", adNew.backupCount)
		}
		if adNew.count("accounts") != 1 || adNew.count("history") != 1 {
			t.Fatalf("expected cloud data pulled to new device")
		}

		// 另一台本地选择 prefer_local → 云端必须归档 manifest.bak.<ts>.json
		dirOver := t.TempDir()
		adOver := newMemAdapter("overDev", dirOver)
		adOver.set("prefs", "theme", "light")
		engOver := NewEngine(filepath.Join(dirOver, "state.json"), adOver)
		engOver.SetKDFParams(fastKDF())
		_, _, _ = engOver.SetConfig(ctx, SetConfigParams{
			Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("seed-pass"), Scopes: &scopes,
		})
		if _, err := engOver.ResolveInitial(ctx, InitialPreferLocal); err != nil {
			t.Fatalf("prefer_local failed: %v", err)
		}
		if baks := dav.listFiles("manifest.bak."); len(baks) == 0 {
			t.Fatalf("expected archived manifest.bak.<ts>.json on prefer_local")
		}
	})

	// 6. 远端高版本 schema_version 只读拒写
	t.Run("HighSchemaVersion_ReadOnlyRefuseWrite", func(t *testing.T) {
		dav := newMockWebDAV()
		defer dav.close()

		futureManifest := Manifest{
			SchemaVersion:       99,
			MinCompatibleSchema: 99,
			Revision:            7,
			UpdatedBy:           "future-client",
			Blobs:               map[string]BlobMeta{},
		}
		raw, _ := json.Marshal(futureManifest)
		dav.mu.Lock()
		dav.files["/"+SyncRootPrefix+"/manifest.json"] = mockDAVObject{data: raw, etag: `"future-7"`, contentType: "application/json"}
		dav.mu.Unlock()

		dir := t.TempDir()
		ad := newMemAdapter("cur", dir)
		ad.set("prefs", "k", "v")
		eng := NewEngine(filepath.Join(dir, "state.json"), ad)
		eng.SetKDFParams(fastKDF())
		_, sum, _ := eng.SetConfig(ctx, SetConfigParams{Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("pass")})
		if sum == nil || !sum.SchemaTooHigh {
			t.Fatalf("expected SchemaTooHigh in summary, got %+v", sum)
		}
		if _, err := eng.SyncNow(ctx, true); !errors.Is(err, ErrSchemaTooHigh) {
			t.Fatalf("expected ErrSchemaTooHigh, got %v", err)
		}
		// 确保远端 manifest 未被覆写
		after, _ := dav.getFile("manifest.json")
		if string(after) != string(raw) {
			t.Fatalf("remote high-schema manifest was modified!")
		}
	})

	// 7. 无 ETag 服务器降级告警 + 口令更换 + 鉴权错误与退避重置
	t.Run("NoETagWarning_ChangePassphrase_AuthBackoff", func(t *testing.T) {
		dav := newMockWebDAV()
		defer dav.close()
		dav.disableETag = true

		dir := t.TempDir()
		ad := newMemAdapter("dev1", dir)
		ad.set("prefs", "a", 1)
		eng := NewEngine(filepath.Join(dir, "state.json"), ad)
		eng.SetKDFParams(fastKDF())
		_, _, _ = eng.SetConfig(ctx, SetConfigParams{Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("old-pass")})
		st, err := eng.SyncNow(ctx, false)
		if err != nil {
			t.Fatalf("sync without ETag failed: %v", err)
		}
		if st.ETagSupported || st.Warning != WarnETagUnsupported {
			t.Fatalf("expected %s warning, got etag=%v warn=%q", WarnETagUnsupported, st.ETagSupported, st.Warning)
		}

		// 口令更换
		if err := eng.ChangePassphrase(ctx, "wrong", "new-pass"); !errors.Is(err, ErrInvalidPassphrase) {
			t.Fatalf("expected ErrInvalidPassphrase on wrong old pass, got %v", err)
		}
		if err := eng.ChangePassphrase(ctx, "old-pass", "new-pass"); err != nil {
			t.Fatalf("ChangePassphrase failed: %v", err)
		}
		// 新设备用新口令可正常解开
		dir2 := t.TempDir()
		ad2 := newMemAdapter("dev2", dir2)
		eng2 := NewEngine(filepath.Join(dir2, "state.json"), ad2)
		eng2.SetKDFParams(fastKDF())
		_, _, _ = eng2.SetConfig(ctx, SetConfigParams{Enabled: true, Endpoint: dav.url(), Passphrase: strPtr("new-pass")})
		if _, err := eng2.ResolveInitial(ctx, InitialMerge); err != nil {
			t.Fatalf("eng2 unlock with new passphrase failed: %v", err)
		}
		if v, ok := ad2.get("prefs", "a"); !ok || v != "1" {
			t.Fatalf("expected pref a=1 after passphrase rotation, got %q", v)
		}

		// 401 鉴权错误与 ResetBackoff
		dav.requireAuth = true
		dav.username = "u"
		dav.password = "p"
		if err := eng.TestConnectionErr(ctx); !IsAuthError(err) {
			t.Fatalf("expected 401 auth error, got %v", err)
		}
		rst := eng.ResetBackoff()
		if rst.BackoffNextRetryAt != 0 {
			t.Fatalf("expected backoff reset to 0, got %d", rst.BackoffNextRetryAt)
		}
	})
}

func (e *Engine) TestConnectionErr(ctx context.Context) error {
	_, err := e.TestConnection(ctx, e.state.Endpoint, "bad", strPtr("wrong"), nil)
	return err
}

func TestRealDataAdapter_ExcludesSecretsAndLocalKeys(t *testing.T) {
	tmp := t.TempDir()
	paths.SetRoot(tmp)
	if _, err := config.Load(); err != nil {
		t.Fatalf("config.Load: %v", err)
	}
	err := config.Update(func(c *config.AppConfig) error {
		c.Prefs = json.RawMessage(`{
			"theme": "dark",
			"ui_font": "C:\\Fonts\\a.ttf",
			"screenshot_dir": "D:\\Shots",
			"external_player": "C:\\mpv.exe",
			"window_w": 1920,
			"dev_mode": true,
			"calendar_unlock_order": "ORDER-SECRET-123",
			"ai_translate": {"provider": "openai", "api_key": "sk-secret-abc", "model": "gpt-4o-mini"}
		}`)
		c.DanmakuSources = json.RawMessage(`[
			{"id": "uhd-builtin", "url": "https://uhd/api/v1/danmu/secret-token"},
			{"id": "custom-1", "url": "https://danmu.example"}
		]`)
		return nil
	})
	if err != nil {
		t.Fatalf("config.Update: %v", err)
	}

	ad := &realDataAdapter{}
	scopes := DefaultScopes()

	prefs, err := ad.ExportBlob("prefs", scopes)
	if err != nil {
		t.Fatalf("ExportBlob prefs: %v", err)
	}
	for _, banned := range []string{"ui_font", "screenshot_dir", "external_player", "window_w", "dev_mode", "calendar_unlock_order"} {
		if _, ok := prefs[banned]; ok {
			t.Fatalf("local/secret key %q leaked into prefs blob", banned)
		}
	}
	if strings.Contains(string(prefs["ai_translate"]), "sk-secret-abc") {
		t.Fatalf("ai api_key leaked into prefs blob when Credentials=false")
	}

	dm, err := ad.ExportBlob("danmaku_sources", scopes)
	if err != nil {
		t.Fatalf("ExportBlob danmaku_sources: %v", err)
	}
	if _, ok := dm["uhd-builtin"]; ok {
		t.Fatalf("uhd-builtin leaked into danmaku_sources blob")
	}
	if _, ok := dm["custom-1"]; !ok {
		t.Fatalf("expected custom-1 in danmaku_sources blob")
	}

	creds, err := ad.ExportBlob("credentials", scopes)
	if err != nil || len(creds) != 0 {
		t.Fatalf("expected empty credentials blob when disabled, got %+v err=%v", creds, err)
	}
}

func TestBusCommands_RegisteredAndRedacted(t *testing.T) {
	// 确保命令注册无 panic 且 GetConfig 绝不泄露密码/口令
	cmds := bus.Commands()
	has := map[string]bool{}
	for _, c := range cmds {
		has[c] = true
	}
	if !has["sync.webdavGetConfig"] {
		RegisterCommands()
		cmds = bus.Commands()
		for _, c := range cmds {
			has[c] = true
		}
	}
	for _, required := range []string{
		"sync.webdavGetConfig",
		"sync.webdavSetConfig",
		"sync.webdavTest",
		"sync.webdavResolveInitial",
		"sync.webdavSyncNow",
		"sync.webdavStatus",
		"sync.webdavChangePassphrase",
		"sync.webdavDisable",
		"sync.webdavDisconnect",
		"sync.webdavResetBackoff",
	} {
		if !has[required] {
			t.Fatalf("missing required Bus command: %s", required)
		}
	}

	out, err := bus.Invoke(context.Background(), "sync.webdavGetConfig", nil)
	if err != nil {
		t.Fatalf("sync.webdavGetConfig failed: %v", err)
	}
	raw, _ := json.Marshal(out)
	if strings.Contains(string(raw), `"password"`) || strings.Contains(string(raw), `"passphrase"`) {
		t.Fatalf("GetConfig exposed secret fields: %s", raw)
	}
}
