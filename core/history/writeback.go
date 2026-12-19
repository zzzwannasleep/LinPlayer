package history

// 跨服务器进度回传持久化异步队列（SPEC §3.3 / S-3 / P2-1）。
//
// 核心约束：
//   - 落盘 <数据根>/writeback_queue.json（0600，fsx.WriteFileAtomic + 损坏 .bad.<ts> 备份）。
//   - 来源为 cross_server_writeback 的更新绝不再触发二次入队（防环）。
//   - 跨服匹配严格走 MatchRecordCrossServer（禁用 PUK），仅 ConfStrong 允许自动无人值守写回。
//   - 单目标服务器串行且间隔 >= 500ms，全局并发 <= 2。
//   - 401/403/404 视为永久失败；网络/超时/429/5xx 指数退避重试（5s/30s/2m/10m/30m，最多 5 次）。

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/emby"
	"linplayer/core/fsx"
	"linplayer/core/paths"
)

const (
	WritebackStatePending   = "pending"
	WritebackStateRunning   = "running"
	WritebackStateSucceeded = "succeeded"
	WritebackStateSkipped   = "skipped"
	WritebackStateFailed    = "failed"
	WritebackStateCancelled = "cancelled"

	maxWritebackRetries     = 5
	maxWritebackFinished    = 100
	maxWritebackConcurrency = 2
	minTargetServerInterval = 500 * time.Millisecond
)

var writebackBackoffs = []time.Duration{
	5 * time.Second,
	30 * time.Second,
	2 * time.Minute,
	10 * time.Minute,
	30 * time.Minute,
}

// WritebackTask 单条跨服进度回传任务。
type WritebackTask struct {
	TaskID        string  `json:"task_id"`
	IdemKey       string  `json:"idem_key"`
	SourceScope   string  `json:"source_scope"`
	TargetServer  string  `json:"target_server"` // canonical server
	TargetScope   string  `json:"target_scope"`
	RecordID      string  `json:"record_id"`
	CanonicalKey  string  `json:"canonical_key,omitempty"`
	Title         string  `json:"title"`
	Played        bool    `json:"played"`
	PositionTicks int64   `json:"position_ticks"`
	RuntimeTicks  *int64  `json:"run_time_ticks,omitempty"`
	State         string  `json:"state"` // pending | running | succeeded | skipped | failed | cancelled
	Attempts      int     `json:"attempts"`
	NextRetryAt   int64   `json:"next_retry_at"` // epoch ms
	LastError     string  `json:"last_error,omitempty"`
	CreatedAt     int64   `json:"created_at"`
	UpdatedAt     int64   `json:"updated_at"`
	SourceRecord  *Record `json:"source_record,omitempty"`
}

// WritebackStatus 对外状态快照（emby.writebackStatus）。
type WritebackStatus struct {
	Enabled         bool            `json:"enabled"`
	Pending         int             `json:"pending"`
	Running         int             `json:"running"`
	SucceededRecent int             `json:"succeeded_recent"`
	FailedRecent    int             `json:"failed_recent"`
	LastError       string          `json:"last_error,omitempty"`
	Items           []WritebackTask `json:"items"`
}

type writebackQueueDoc struct {
	SchemaVersion int             `json:"schema_version"`
	UpdatedAt     int64           `json:"updated_at"`
	Tasks         []WritebackTask `json:"tasks"`
}

// WritebackResolver 在目标服务器上查找与源记录匹配的候选条目（仅限 ConfStrong 自动写回）。
type WritebackResolver func(ctx context.Context, targetSess *emby.Session, src Record) (Candidate, Confidence, error)

// WritebackWriter 执行实际的目标服务器写回。
type WritebackWriter func(ctx context.Context, targetSess *emby.Session, item Candidate, played bool, posTicks int64) error

// WritebackQueue 持久化异步跨服回传队列。
type WritebackQueue struct {
	path   string
	store  *Store
	config func() *config.AppConfig

	resolver    WritebackResolver
	writer      WritebackWriter
	now         func() time.Time
	minInterval time.Duration
	backoffs    []time.Duration

	mu              sync.Mutex
	tasks           []WritebackTask
	loaded          bool
	lastTargetWrite map[string]time.Time
	targetLocks     map[string]*sync.Mutex
	seq             int64

	wake   chan struct{}
	stopCh chan struct{}
	ctx    context.Context
	cancel context.CancelFunc
	wg     sync.WaitGroup
	runMu  sync.Mutex
	runOn  bool
}

var (
	sharedWB   *WritebackQueue
	sharedWBMu sync.Mutex
)

// DefaultWritebackPath 返回跨服回传队列文件的默认落盘路径。
func DefaultWritebackPath() string {
	return filepath.Join(filepath.Dir(paths.HistoryFile()), "writeback_queue.json")
}

// NewWritebackQueue 创建一个跨服回传队列实例。
func NewWritebackQueue(path string, st *Store) *WritebackQueue {
	if st == nil {
		st = Default()
	}
	return &WritebackQueue{
		path:            path,
		store:           st,
		config:          config.Snapshot,
		resolver:        defaultWritebackResolver,
		writer:          defaultWritebackWriter,
		now:             time.Now,
		minInterval:     minTargetServerInterval,
		backoffs:        writebackBackoffs,
		lastTargetWrite: map[string]time.Time{},
		targetLocks:     map[string]*sync.Mutex{},
		wake:            make(chan struct{}, 1),
	}
}

// SharedWriteback 返回进程级跨服回传队列单例。
func SharedWriteback() *WritebackQueue {
	sharedWBMu.Lock()
	defer sharedWBMu.Unlock()
	if sharedWB == nil {
		sharedWB = NewWritebackQueue(DefaultWritebackPath(), Shared())
	}
	return sharedWB
}

// SetSharedWriteback 替换进程级回传队列（仅给测试用）。
func SetSharedWriteback(q *WritebackQueue) {
	sharedWBMu.Lock()
	defer sharedWBMu.Unlock()
	sharedWB = q
}

func (q *WritebackQueue) nowMs() int64 { return q.now().UnixMilli() }

func (q *WritebackQueue) loadLocked() {
	if q.loaded {
		return
	}
	q.loaded = true
	b, err := os.ReadFile(q.path)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			bus.Logf("warn", "读取 writeback_queue.json 失败 path=%s: %v", q.path, err)
		}
		q.tasks = []WritebackTask{}
		return
	}
	if len(bytes.TrimSpace(b)) == 0 {
		q.tasks = []WritebackTask{}
		return
	}
	var doc writebackQueueDoc
	if err := json.Unmarshal(b, &doc); err != nil {
		bak, berr := fsx.BackupCorruptFile(q.path)
		if berr != nil {
			bus.Logf("warn", "writeback_queue.json 损坏且备份失败 path=%s err=%v backup_err=%v", q.path, err, berr)
		} else {
			bus.Logf("warn", "writeback_queue.json 损坏，已备份至 %s err=%v", bak, err)
		}
		q.tasks = []WritebackTask{}
		return
	}
	if doc.Tasks == nil {
		doc.Tasks = []WritebackTask{}
	}
	// 崩溃/重启恢复：将遗留的 running 任务重置为 pending
	changed := false
	now := q.nowMs()
	for i := range doc.Tasks {
		if doc.Tasks[i].State == WritebackStateRunning {
			doc.Tasks[i].State = WritebackStatePending
			doc.Tasks[i].NextRetryAt = now
			doc.Tasks[i].UpdatedAt = now
			changed = true
		}
	}
	q.tasks = doc.Tasks
	if changed {
		_ = q.saveLocked()
	}
}

func (q *WritebackQueue) saveLocked() error {
	q.pruneLocked()
	doc := writebackQueueDoc{
		SchemaVersion: 1,
		UpdatedAt:     q.nowMs(),
		Tasks:         q.tasks,
	}
	if doc.Tasks == nil {
		doc.Tasks = []WritebackTask{}
	}
	b, err := json.MarshalIndent(doc, "", "  ")
	if err != nil {
		return err
	}
	return fsx.WriteFileAtomic(q.path, append(b, '\n'), 0o600)
}

func isWritebackFinished(state string) bool {
	switch state {
	case WritebackStateSucceeded, WritebackStateSkipped, WritebackStateFailed, WritebackStateCancelled:
		return true
	}
	return false
}

func (q *WritebackQueue) pruneLocked() {
	var active []WritebackTask
	var finished []WritebackTask
	for _, t := range q.tasks {
		if isWritebackFinished(t.State) {
			finished = append(finished, t)
		} else {
			active = append(active, t)
		}
	}
	if len(finished) > maxWritebackFinished {
		sort.SliceStable(finished, func(i, j int) bool {
			return finished[i].UpdatedAt > finished[j].UpdatedAt
		})
		finished = finished[:maxWritebackFinished]
	}
	out := make([]WritebackTask, 0, len(active)+len(finished))
	out = append(out, active...)
	out = append(out, finished...)
	sort.SliceStable(out, func(i, j int) bool {
		return out[i].UpdatedAt > out[j].UpdatedAt
	})
	q.tasks = out
}

func buildWritebackIdemKey(targetScope, canonicalKey string, played bool, posTicks int64) string {
	bucket := int64(0)
	if PositionToleranceTicks > 0 && posTicks > 0 {
		bucket = posTicks / PositionToleranceTicks
	}
	raw := fmt.Sprintf("%s|%s|%t|%d", targetScope, canonicalKey, played, bucket)
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:])
}

func (q *WritebackQueue) nextTaskIDLocked() string {
	q.seq++
	return fmt.Sprintf("wb-%d-%d", q.nowMs(), q.seq)
}

func (q *WritebackQueue) signalWake() {
	select {
	case q.wake <- struct{}{}:
	default:
	}
}

// Start 启动后台回传 worker（幂等）。
func (q *WritebackQueue) Start() {
	q.runMu.Lock()
	defer q.runMu.Unlock()
	if q.runOn {
		return
	}
	q.ctx, q.cancel = context.WithCancel(context.Background())
	q.stopCh = make(chan struct{})
	q.runOn = true
	q.wg.Add(1)
	go q.loop()
	q.signalWake()
}

// Stop 优雅停止后台 worker（等待在途任务退出）。
func (q *WritebackQueue) Stop() {
	q.runMu.Lock()
	if !q.runOn {
		q.runMu.Unlock()
		return
	}
	cancel := q.cancel
	stopCh := q.stopCh
	q.runOn = false
	q.runMu.Unlock()

	close(stopCh)
	cancel()
	q.wg.Wait()
}

func (q *WritebackQueue) loop() {
	defer q.wg.Done()
	sem := make(chan struct{}, maxWritebackConcurrency)
	var inflight sync.WaitGroup
	defer inflight.Wait()

	for {
		delay := q.dispatchDue(sem, &inflight)
		if delay < 0 {
			delay = 5 * time.Second
		}
		timer := time.NewTimer(delay)
		select {
		case <-q.stopCh:
			timer.Stop()
			return
		case <-q.wake:
			timer.Stop()
		case <-timer.C:
		}
	}
}

func (q *WritebackQueue) dispatchDue(sem chan struct{}, inflight *sync.WaitGroup) time.Duration {
	q.mu.Lock()
	q.loadLocked()
	now := q.nowMs()
	var due []WritebackTask
	var nextDelay time.Duration = -1

	for i := range q.tasks {
		t := &q.tasks[i]
		if t.State != WritebackStatePending {
			continue
		}
		if t.NextRetryAt <= now {
			due = append(due, *t)
		} else {
			d := time.Duration(t.NextRetryAt-now) * time.Millisecond
			if nextDelay < 0 || d < nextDelay {
				nextDelay = d
			}
		}
	}
	q.mu.Unlock()

	for _, task := range due {
		select {
		case <-q.stopCh:
			return nextDelay
		case sem <- struct{}{}:
		default:
			// 全局并发槽已满，稍后继续调度
			if nextDelay < 0 || nextDelay > 100*time.Millisecond {
				nextDelay = 100 * time.Millisecond
			}
			return nextDelay
		}

		if !q.markRunning(task.TaskID) {
			<-sem
			continue
		}
		inflight.Add(1)
		go func(tk WritebackTask) {
			defer inflight.Done()
			defer func() { <-sem }()
			q.executeTask(tk)
			q.signalWake()
		}(task)
	}
	return nextDelay
}

func (q *WritebackQueue) markRunning(taskID string) bool {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.loadLocked()
	for i := range q.tasks {
		if q.tasks[i].TaskID == taskID {
			if q.tasks[i].State != WritebackStatePending {
				return false
			}
			q.tasks[i].State = WritebackStateRunning
			q.tasks[i].UpdatedAt = q.nowMs()
			_ = q.saveLocked()
			return true
		}
	}
	return false
}

func (q *WritebackQueue) targetLockFor(targetServer string) *sync.Mutex {
	q.mu.Lock()
	defer q.mu.Unlock()
	m := q.targetLocks[targetServer]
	if m == nil {
		m = &sync.Mutex{}
		q.targetLocks[targetServer] = m
	}
	return m
}

func (q *WritebackQueue) waitTargetInterval(ctx context.Context, targetServer string) error {
	if q.minInterval <= 0 {
		return nil
	}
	q.mu.Lock()
	last := q.lastTargetWrite[targetServer]
	q.mu.Unlock()
	if last.IsZero() {
		return nil
	}
	elapsed := q.now().Sub(last)
	if elapsed >= q.minInterval {
		return nil
	}
	timer := time.NewTimer(q.minInterval - elapsed)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

func (q *WritebackQueue) markTargetWriteNow(targetServer string) {
	q.mu.Lock()
	q.lastTargetWrite[targetServer] = q.now()
	q.mu.Unlock()
}

func (q *WritebackQueue) executeTask(task WritebackTask) {
	ctx := q.ctx
	if ctx == nil {
		ctx = context.Background()
	}

	tl := q.targetLockFor(task.TargetServer)
	tl.Lock()
	defer tl.Unlock()

	if err := q.waitTargetInterval(ctx, task.TargetServer); err != nil {
		q.requeueOrKeep(task.TaskID, WritebackStatePending, 0, "")
		return
	}

	cfg := q.config()
	targetAcc := findAccountForWriteback(cfg, task.TargetServer, UserIDFromScope(task.TargetScope))
	if targetAcc == nil || targetAcc.IsFileBrowse() {
		q.finishTask(task.TaskID, WritebackStateFailed, "目标服务器已移除或不支持进度回传")
		return
	}

	sess := &emby.Session{
		Server:     targetAcc.ActiveLineURL(),
		Token:      targetAcc.Token,
		UserID:     targetAcc.UserID,
		DeviceID:   cfg.DeviceID,
		SourceKind: targetAcc.SourceKind(),
	}

	srcRec := q.resolveSourceRecord(task)
	q.markTargetWriteNow(task.TargetServer)

	item, conf, err := q.resolver(ctx, sess, srcRec)
	if err != nil {
		q.handleTaskError(task, err)
		return
	}
	if conf != ConfStrong {
		q.finishTask(task.TaskID, WritebackStateSkipped, "未找到强匹配条目(已跳过)")
		return
	}
	if !NeedsRestore(srcRec, item) {
		q.finishTask(task.TaskID, WritebackStateSkipped, "目标服务器进度已最新")
		return
	}

	if err := q.writer(ctx, sess, item, task.Played, task.PositionTicks); err != nil {
		q.handleTaskError(task, err)
		return
	}

	// 回传成功：同步更新本地目标记录并标记来源为 cross_server_writeback（防环）
	if q.store != nil {
		itemID := item.ID
		targetRec := srcRec
		targetRec.ScopeKey = task.TargetScope
		targetRec.RecordID = BuildRecordID(task.TargetScope, srcRec.MediaKind, srcRec.CanonicalKey)
		targetRec.LastEmbyItemID = &itemID
		targetRec.MatchConfidence = ConfStrong
		targetRec.LastWriteSource = SourceCrossServerWriteback
		if err := q.store.RecordWritebackResult(targetRec, task.Played, task.PositionTicks); err != nil {
			bus.Logf("warn", "跨服回传更新本地记录失败 task=%s: %v", task.TaskID, err)
		}
	}
	q.finishTask(task.TaskID, WritebackStateSucceeded, "")
}

func (q *WritebackQueue) resolveSourceRecord(task WritebackTask) Record {
	if task.SourceRecord != nil {
		cp := *task.SourceRecord
		cp.Played = task.Played
		cp.LastPositionTicks = task.PositionTicks
		return cp
	}
	if q.store != nil {
		for _, r := range q.store.LoadAll() {
			if r.RecordID == task.RecordID {
				r.Played = task.Played
				r.LastPositionTicks = task.PositionTicks
				return r
			}
		}
	}
	return Record{
		RecordID:          task.RecordID,
		ScopeKey:          task.SourceScope,
		CanonicalKey:      task.CanonicalKey,
		Title:             task.Title,
		Played:            task.Played,
		LastPositionTicks: task.PositionTicks,
		RunTimeTicks:      task.RuntimeTicks,
	}
}

func (q *WritebackQueue) handleTaskError(task WritebackTask, err error) {
	if errors.Is(err, context.Canceled) {
		q.requeueOrKeep(task.TaskID, WritebackStatePending, 0, "")
		return
	}
	permanent, msg := classifyWritebackError(err)
	if permanent {
		q.finishTask(task.TaskID, WritebackStateFailed, msg)
		return
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	q.loadLocked()
	for i := range q.tasks {
		if q.tasks[i].TaskID != task.TaskID {
			continue
		}
		t := &q.tasks[i]
		t.Attempts++
		t.LastError = msg
		t.UpdatedAt = q.nowMs()
		if t.Attempts >= maxWritebackRetries {
			t.State = WritebackStateFailed
		} else {
			idx := t.Attempts - 1
			if idx >= len(q.backoffs) {
				idx = len(q.backoffs) - 1
			}
			t.State = WritebackStatePending
			t.NextRetryAt = t.UpdatedAt + q.backoffs[idx].Milliseconds()
		}
		_ = q.saveLocked()
		return
	}
}

func (q *WritebackQueue) requeueOrKeep(taskID, state string, nextRetryAt int64, lastErr string) {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.loadLocked()
	for i := range q.tasks {
		if q.tasks[i].TaskID == taskID {
			q.tasks[i].State = state
			if nextRetryAt > 0 {
				q.tasks[i].NextRetryAt = nextRetryAt
			}
			if lastErr != "" {
				q.tasks[i].LastError = lastErr
			}
			q.tasks[i].UpdatedAt = q.nowMs()
			_ = q.saveLocked()
			return
		}
	}
}

func (q *WritebackQueue) finishTask(taskID, state, lastErr string) {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.loadLocked()
	for i := range q.tasks {
		if q.tasks[i].TaskID == taskID {
			q.tasks[i].State = state
			q.tasks[i].LastError = lastErr
			q.tasks[i].UpdatedAt = q.nowMs()
			_ = q.saveLocked()
			return
		}
	}
}

var reHTTPStatus = regexp.MustCompile(`HTTP\s+(\d{3})`)

func classifyWritebackError(err error) (permanent bool, msg string) {
	if err == nil {
		return false, ""
	}
	code := emby.StatusOf(err)
	if code == 0 {
		if m := reHTTPStatus.FindStringSubmatch(err.Error()); len(m) == 2 {
			code, _ = strconv.Atoi(m[1])
		}
	}
	switch code {
	case 401:
		return true, fmt.Sprintf("目标服务器认证失败(HTTP 401): %v", err)
	case 403:
		return true, fmt.Sprintf("目标服务器拒绝写入(HTTP 403): %v", err)
	case 404:
		return true, fmt.Sprintf("目标条目不存在(HTTP 404): %v", err)
	case 429:
		return false, fmt.Sprintf("目标服务器限流(HTTP 429，将重试): %v", err)
	}
	if code >= 500 && code <= 599 {
		return false, fmt.Sprintf("目标服务器错误(HTTP %d，将重试): %v", code, err)
	}
	return false, err.Error()
}

func findAccountForWriteback(cfg *config.AppConfig, targetCanon, targetUID string) *config.Account {
	if cfg == nil {
		return nil
	}
	for i := range cfg.AccountList {
		acc := &cfg.AccountList[i]
		if config.CanonicalServer(acc.Server) != targetCanon {
			continue
		}
		if targetUID == "" || strings.TrimSpace(acc.UserID) == targetUID {
			return acc
		}
	}
	return nil
}

// EnqueueFromRecord 根据当前偏好与防环策略，为匹配的其它服务器入队回传任务。
// 返回实际新增或合并更新的任务数。
func (q *WritebackQueue) EnqueueFromRecord(src Record) int {
	// 1) 防循环回传门控
	if src.LastWriteSource == SourceCrossServerWriteback {
		return 0
	}
	if src.MediaKind != KindMovie && src.MediaKind != KindEpisode {
		return 0
	}
	if !src.Played && src.LastPositionTicks <= 0 {
		return 0
	}

	cfg := q.config()
	if cfg == nil {
		return 0
	}
	prefs := cfg.PrefsOf()
	if !prefs.CrossServerWriteback {
		return 0
	}
	if !prefs.CrossServerWritebackProgress && !src.Played {
		return 0
	}

	srcServer := ServerFromScope(src.ScopeKey)
	srcAcc := findAccountForWriteback(cfg, config.CanonicalServer(srcServer), UserIDFromScope(src.ScopeKey))
	if srcAcc != nil && srcAcc.IsFileBrowse() {
		return 0
	}

	targets := q.selectTargets(cfg, src, WritebackRangeFromWire(prefs.CrossServerWritebackRange))
	if len(targets) == 0 {
		return 0
	}

	now := q.nowMs()
	enqueued := 0

	q.mu.Lock()
	q.loadLocked()
	for _, tgt := range targets {
		targetCanon := config.CanonicalServer(tgt.Server)
		targetScope := ScopeKey(targetCanon, tgt.UserID)
		idemKey := buildWritebackIdemKey(targetScope, src.CanonicalKey, src.Played, src.LastPositionTicks)

		// 合并覆盖同一 (target_scope, canonical_key) 的 pending 任务
		merged := false
		for i := range q.tasks {
			tk := &q.tasks[i]
			if tk.State == WritebackStatePending && tk.TargetScope == targetScope && tk.CanonicalKey == src.CanonicalKey {
				tk.Played = tk.Played || src.Played
				if src.LastPositionTicks > tk.PositionTicks && !tk.Played {
					tk.PositionTicks = src.LastPositionTicks
				} else if src.Played {
					tk.PositionTicks = src.LastPositionTicks
				}
				tk.IdemKey = buildWritebackIdemKey(targetScope, src.CanonicalKey, tk.Played, tk.PositionTicks)
				tk.RuntimeTicks = src.RunTimeTicks
				tk.Title = src.Title
				recCopy := src
				tk.SourceRecord = &recCopy
				tk.NextRetryAt = now
				tk.LastError = ""
				tk.UpdatedAt = now
				merged = true
				enqueued++
				break
			}
		}
		if merged {
			continue
		}

		// 幂等去重：已有相同 idem_key 的 pending / running / succeeded 任务则跳过
		dup := false
		for _, tk := range q.tasks {
			if tk.IdemKey == idemKey && (tk.State == WritebackStatePending || tk.State == WritebackStateRunning || tk.State == WritebackStateSucceeded) {
				dup = true
				break
			}
		}
		if dup {
			continue
		}

		recCopy := src
		q.tasks = append(q.tasks, WritebackTask{
			TaskID:        q.nextTaskIDLocked(),
			IdemKey:       idemKey,
			SourceScope:   src.ScopeKey,
			TargetServer:  targetCanon,
			TargetScope:   targetScope,
			RecordID:      src.RecordID,
			CanonicalKey:  src.CanonicalKey,
			Title:         src.Title,
			Played:        src.Played,
			PositionTicks: src.LastPositionTicks,
			RuntimeTicks:  src.RunTimeTicks,
			State:         WritebackStatePending,
			NextRetryAt:   now,
			CreatedAt:     now,
			UpdatedAt:     now,
			SourceRecord:  &recCopy,
		})
		enqueued++
	}
	if enqueued > 0 {
		if err := q.saveLocked(); err != nil {
			bus.Logf("warn", "writeback_queue 落盘失败: %v", err)
		}
	}
	q.mu.Unlock()

	if enqueued > 0 {
		q.signalWake()
	}
	return enqueued
}

func (q *WritebackQueue) selectTargets(cfg *config.AppConfig, src Record, r WritebackRange) []config.Account {
	type targetCandidate struct {
		acc           config.Account
		firstPlayedAt int64
		lastPlayedAt  int64
		hasLocalRec   bool
	}

	var allRecords []Record
	if q.store != nil {
		allRecords = q.store.LoadAll()
	}

	candidates := make([]targetCandidate, 0, len(cfg.AccountList))
	for _, acc := range cfg.AccountList {
		if acc.IsFileBrowse() {
			continue
		}
		targetScope := ScopeKey(acc.Server, acc.UserID)
		if targetScope == src.ScopeKey {
			continue // 排除源服，防回声环
		}
		tc := targetCandidate{acc: acc}
		for _, rec := range allRecords {
			if rec.ScopeKey != targetScope {
				continue
			}
			if recordStronglyMatches(src, rec) {
				if !tc.hasLocalRec {
					tc.hasLocalRec = true
					tc.firstPlayedAt = rec.EffectiveFirstPlayedAt()
					tc.lastPlayedAt = rec.LastPlayedAt
				} else {
					if fp := rec.EffectiveFirstPlayedAt(); fp < tc.firstPlayedAt {
						tc.firstPlayedAt = fp
					}
					if rec.LastPlayedAt > tc.lastPlayedAt {
						tc.lastPlayedAt = rec.LastPlayedAt
					}
				}
			}
		}
		candidates = append(candidates, tc)
	}

	switch r {
	case RangeFirst:
		var best *targetCandidate
		for i := range candidates {
			if !candidates[i].hasLocalRec {
				continue
			}
			if best == nil || candidates[i].firstPlayedAt < best.firstPlayedAt {
				best = &candidates[i]
			}
		}
		if best == nil {
			return nil
		}
		return []config.Account{best.acc}
	case RangeLatest:
		var best *targetCandidate
		for i := range candidates {
			if !candidates[i].hasLocalRec {
				continue
			}
			if best == nil || candidates[i].lastPlayedAt > best.lastPlayedAt {
				best = &candidates[i]
			}
		}
		if best == nil {
			return nil
		}
		return []config.Account{best.acc}
	default:
		out := make([]config.Account, 0, len(candidates))
		for _, c := range candidates {
			out = append(out, c.acc)
		}
		return out
	}
}

func recordStronglyMatches(a, b Record) bool {
	if a.MediaKind != b.MediaKind {
		return false
	}
	if a.CanonicalKey != "" && a.CanonicalKey == b.CanonicalKey &&
		!strings.Contains(a.CanonicalKey, ":puk:") && !strings.Contains(a.CanonicalKey, ":item:") {
		return true
	}
	itemType := "Movie"
	if b.MediaKind == KindEpisode {
		itemType = "Episode"
	}
	cand := Candidate{
		ID:         strDeref(b.LastEmbyItemID),
		Name:       b.Title,
		Type:       itemType,
		TmdbID:     b.TmdbID,
		SeriesName: b.SeriesTitle,
		SeasonNo:   b.SeasonNumber,
		EpisodeNo:  b.EpisodeNo,
		Year:       b.Year,
		Path:       b.MediaPath,
	}
	return MatchRecordCrossServer(a, cand, b.SeriesTmdbID, false).Confidence == ConfStrong
}

// Status 返回队列当前状态快照。
func (q *WritebackQueue) Status() WritebackStatus {
	enabled := false
	if cfg := q.config(); cfg != nil {
		enabled = cfg.PrefsOf().CrossServerWriteback
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	q.loadLocked()
	st := WritebackStatus{
		Enabled: enabled,
		Items:   make([]WritebackTask, len(q.tasks)),
	}
	for i, t := range q.tasks {
		st.Items[i] = t
		switch t.State {
		case WritebackStatePending:
			st.Pending++
		case WritebackStateRunning:
			st.Running++
		case WritebackStateSucceeded:
			st.SucceededRecent++
		case WritebackStateFailed:
			st.FailedRecent++
			if st.LastError == "" && t.LastError != "" {
				st.LastError = t.LastError
			}
		}
	}
	return st
}

// Retry 重试指定 task_id（为空则重试全部 failed 任务）。返回重置的任务数。
func (q *WritebackQueue) Retry(taskID string) int {
	q.mu.Lock()
	q.loadLocked()
	now := q.nowMs()
	count := 0
	for i := range q.tasks {
		t := &q.tasks[i]
		if taskID != "" {
			if t.TaskID != taskID || (t.State != WritebackStateFailed && t.State != WritebackStateCancelled) {
				continue
			}
		} else if t.State != WritebackStateFailed {
			continue
		}
		t.State = WritebackStatePending
		t.Attempts = 0
		t.NextRetryAt = now
		t.LastError = ""
		t.UpdatedAt = now
		count++
	}
	if count > 0 {
		_ = q.saveLocked()
	}
	q.mu.Unlock()
	if count > 0 {
		q.signalWake()
	}
	return count
}

// ClearFinished 清理所有已结束记录（保留 pending / running）。返回清理条数。
func (q *WritebackQueue) ClearFinished() int {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.loadLocked()
	kept := make([]WritebackTask, 0, len(q.tasks))
	cleared := 0
	for _, t := range q.tasks {
		if isWritebackFinished(t.State) {
			cleared++
		} else {
			kept = append(kept, t)
		}
	}
	if cleared > 0 {
		q.tasks = kept
		_ = q.saveLocked()
	}
	return cleared
}

func defaultWritebackResolver(ctx context.Context, targetSess *emby.Session, src Record) (Candidate, Confidence, error) {
	c := emby.Default()
	query, ok := RestoreSearchQuery(src)
	if !ok {
		return Candidate{}, ConfNone, nil
	}
	items, err := c.Search(ctx, targetSess, query, nil, 0, "")
	if err != nil {
		return Candidate{}, ConfNone, err
	}
	type pair struct {
		cand Candidate
		st   *string
	}
	var pool []pair
	for _, it := range items {
		cand := CandidateFromItem(it)
		if k, ok := MediaKindFromItemType(cand.Type); !ok || k != src.MediaKind {
			continue
		}
		if len(pool) >= 10 {
			break
		}
		pool = append(pool, pair{cand: cand})
	}
	cache := map[string]*string{}
	for i := range pool {
		pool[i].st = seriesTmdb(ctx, c, targetSess, pool[i].cand, cache)
	}
	var strongIdx []int
	for i, p := range pool {
		// 严格跨服匹配：禁用 PUK，仅认唯一 ConfStrong
		m := MatchRecordCrossServer(src, p.cand, p.st, false)
		if m.Confidence == ConfStrong {
			strongIdx = append(strongIdx, i)
		}
	}
	if len(strongIdx) != 1 {
		return Candidate{}, ConfNone, nil
	}
	return pool[strongIdx[0]].cand, ConfStrong, nil
}

func defaultWritebackWriter(ctx context.Context, targetSess *emby.Session, item Candidate, played bool, posTicks int64) error {
	c := emby.Default()
	t := reportTarget(targetSess, item.ID)
	if played {
		err := c.SetPlayed(ctx, targetSess, item.ID, true)
		if err != nil {
			if permanent, _ := classifyWritebackError(err); permanent {
				return err
			}
			rt, ok := RestoreFallbackTicks(Record{Played: true}, item)
			if !ok {
				return err
			}
			if e2 := c.ReportStart(ctx, targetSess, t, 0); e2 != nil {
				return fmt.Errorf("%w; 兜底上报也失败: %v", err, e2)
			}
			if e2 := c.ReportStopped(ctx, targetSess, t, ticksToSecs(rt)); e2 != nil {
				return fmt.Errorf("%w; 兜底上报也失败: %v", err, e2)
			}
		}
		return nil
	}
	return reportTriplet(ctx, c, targetSess, t, posTicks)
}

func registerWritebackCommands() {
	bus.Register("emby.writebackStatus", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return SharedWriteback().Status(), nil
	})
	bus.Register("emby.writebackRetry", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		taskID, _ := a["task_id"].(string)
		return map[string]any{"retried": SharedWriteback().Retry(strings.TrimSpace(taskID))}, nil
	})
	bus.Register("emby.writebackClearFinished", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return map[string]any{"cleared": SharedWriteback().ClearFinished()}, nil
	})
}
