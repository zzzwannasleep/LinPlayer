package history

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/config"
	"linplayer/core/emby"
)

func makeTestConfig(wbEnabled bool, wbRange string, wbProg bool, accs ...config.Account) *config.AppConfig {
	cfg := &config.AppConfig{
		DeviceID:    "dev-test",
		AccountList: accs,
	}
	p := config.DefaultPrefs()
	p.CrossServerWriteback = wbEnabled
	p.CrossServerWritebackRange = wbRange
	p.CrossServerWritebackProgress = wbProg
	_ = cfg.SetPrefs(p)
	return cfg
}

func makeWritebackMovie(scope, tmdb, title string, played bool, posSecs int64, lastAt int64, firstAt int64) Record {
	rt := int64(3600) * TicksPerSec
	itemID := "id-" + tmdb
	return Record{
		RecordID:          BuildRecordID(scope, KindMovie, "movie:tmdb:"+tmdb),
		ScopeKey:          scope,
		MediaKind:         KindMovie,
		CanonicalKey:      "movie:tmdb:" + tmdb,
		TmdbID:            sp(tmdb),
		Title:             title,
		LastPositionTicks: posSecs * TicksPerSec,
		RunTimeTicks:      &rt,
		Played:            played,
		LastPlayedAt:      lastAt,
		FirstPlayedAt:     &firstAt,
		LastEmbyItemID:    &itemID,
		LastWriteSource:   SourceInternal,
	}
}

func TestWriteback_IdempotentAntiLoopRetry(t *testing.T) {
	dir := t.TempDir()
	st := New(filepath.Join(dir, "history.json"))
	wbPath := filepath.Join(dir, "writeback_queue.json")

	accA := config.Account{Server: "https://a.example", Token: "tokA", UserID: "u1", Name: "服A"}
	accB := config.Account{Server: "https://b.example", Token: "tokB", UserID: "u1", Name: "服B"}
	accC := config.Account{Server: "https://c.example", Token: "tokC", UserID: "u1", Name: "服C"}

	cfg := makeTestConfig(true, "all", true, accA, accB, accC)
	now := time.Unix(1760000000, 0)

	q := NewWritebackQueue(wbPath, st)
	q.config = func() *config.AppConfig { return cfg }
	q.now = func() time.Time { return now }
	q.minInterval = 0
	q.backoffs = []time.Duration{5 * time.Second, 30 * time.Second}

	src := makeWritebackMovie(ScopeKey(accA.Server, accA.UserID), "550", "Fight Club", false, 120, now.UnixMilli(), now.UnixMilli())

	// 1) 开关关闭不入队
	cfgOff := makeTestConfig(false, "all", true, accA, accB)
	q.config = func() *config.AppConfig { return cfgOff }
	if n := q.EnqueueFromRecord(src); n != 0 {
		t.Fatalf("开关关闭时不应入队，实得 %d", n)
	}

	// 2) 开启但 include_progress=false 时未看完不入队
	cfgPlayedOnly := makeTestConfig(true, "all", false, accA, accB)
	q.config = func() *config.AppConfig { return cfgPlayedOnly }
	if n := q.EnqueueFromRecord(src); n != 0 {
		t.Fatalf("仅回传已看时，未看完进度不应入队，实得 %d", n)
	}

	// 3) 来源为 cross_server_writeback 绝不再入队（防环）
	q.config = func() *config.AppConfig { return cfg }
	loopSrc := src
	loopSrc.LastWriteSource = SourceCrossServerWriteback
	if n := q.EnqueueFromRecord(loopSrc); n != 0 {
		t.Fatalf("cross_server_writeback 来源严禁二次入队，实得 %d", n)
	}

	// 4) 正常入队到 B 和 C（排除源服 A）
	if n := q.EnqueueFromRecord(src); n != 2 {
		t.Fatalf("期望入队到 B/C 共 2 条，实得 %d", n)
	}
	// 相同 30s 桶内重复入队（已存在 pending）应合并而非翻倍
	q.EnqueueFromRecord(src)
	if s := q.Status(); s.Pending != 2 || len(s.Items) != 2 {
		t.Fatalf("同目标 pending 应合并覆盖保持 2 条，实得 %+v", s)
	}

	// 5) 合并保护：已看任务不被未看低进度覆盖
	playedSrc := src
	playedSrc.Played = true
	playedSrc.LastPositionTicks = 3500 * TicksPerSec
	q.EnqueueFromRecord(playedSrc)
	lowSrc := src
	lowSrc.Played = false
	lowSrc.LastPositionTicks = 10 * TicksPerSec
	q.EnqueueFromRecord(lowSrc)
	for _, tk := range q.Status().Items {
		if !tk.Played {
			t.Fatalf("pending 的 Played=true 不应被后续低进度降级为 false: %+v", tk)
		}
	}

	// 6) 执行测试：B 返回 500（重试退避），C 返回 404（永久失败）
	var callsB, callsC atomic.Int64
	q.resolver = func(ctx context.Context, targetSess *emby.Session, s Record) (Candidate, Confidence, error) {
		return Candidate{ID: "remote-" + s.Title, Type: "Movie", Name: s.Title, TmdbID: s.TmdbID}, ConfStrong, nil
	}
	q.writer = func(ctx context.Context, targetSess *emby.Session, item Candidate, played bool, posTicks int64) error {
		if strings.Contains(targetSess.Server, "b.example") {
			callsB.Add(1)
			return &emby.StatusError{Status: 500, What: "写入"}
		}
		callsC.Add(1)
		return &emby.StatusError{Status: 404, What: "写入"}
	}

	q.Start()
	waitUntil(t, 2*time.Second, func() bool {
		return callsB.Load() >= 1 && callsC.Load() >= 1 && q.Status().Running == 0
	})
	q.Stop()

	status := q.Status()
	if status.Pending != 1 || status.FailedRecent != 1 {
		t.Fatalf("期望 B=pending(500退避), C=failed(404永久), 实得 %+v", status)
	}
	for _, tk := range status.Items {
		if tk.TargetServer == "https://b.example" && (tk.Attempts != 1 || tk.NextRetryAt <= now.UnixMilli()) {
			t.Fatalf("B 应记录 attempts=1 并设置退避时间: %+v", tk)
		}
		if tk.TargetServer == "https://c.example" && !strings.Contains(tk.LastError, "404") {
			t.Fatalf("C 应记录清晰 404 失败原因: %+v", tk)
		}
	}

	// 7) 模拟重启：新实例读取磁盘持久化队列，pending 任务不丢且遗留 running 会被重置为 pending
	raw, err := os.ReadFile(wbPath)
	if err != nil {
		t.Fatal(err)
	}
	var doc writebackQueueDoc
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	for i := range doc.Tasks {
		if doc.Tasks[i].TargetServer == "https://b.example" {
			doc.Tasks[i].State = WritebackStateRunning
		}
	}
	b2, _ := json.Marshal(doc)
	if err := os.WriteFile(wbPath, b2, 0o600); err != nil {
		t.Fatal(err)
	}

	q2 := NewWritebackQueue(wbPath, st)
	q2.config = func() *config.AppConfig { return cfg }
	q2.now = func() time.Time { return now.Add(10 * time.Second) }
	q2.minInterval = 0
	q2.resolver = func(ctx context.Context, targetSess *emby.Session, s Record) (Candidate, Confidence, error) {
		return Candidate{ID: "remote-ok", Type: "Movie", Name: s.Title, TmdbID: s.TmdbID}, ConfStrong, nil
	}
	q2.writer = func(ctx context.Context, targetSess *emby.Session, item Candidate, played bool, posTicks int64) error {
		return nil
	}
	// 重启后 B 应从 running 恢复为 pending 并成功执行
	if st2 := q2.Status(); st2.Pending != 1 || st2.Running != 0 {
		t.Fatalf("重启后 running 任务应恢复为 pending: %+v", st2)
	}
	q2.Start()
	waitUntil(t, 2*time.Second, func() bool {
		return q2.Status().SucceededRecent == 1
	})
	q2.Stop()

	// 验证目标服本地记录被同步并打上 cross_server_writeback 标记
	bRecs := st.LoadScope(ScopeKey(accB.Server, accB.UserID))
	if len(bRecs) != 1 || !bRecs[0].Played || bRecs[0].LastWriteSource != SourceCrossServerWriteback {
		t.Fatalf("回传成功后 B 服本地记录应同步且标 cross_server_writeback: %+v", bRecs)
	}
	// 拿回传写入的 B 服记录再次 Enqueue 必须被防环拦截
	if n := q2.EnqueueFromRecord(bRecs[0]); n != 0 {
		t.Fatalf("回传写入的记录再次触发入队必须返回 0，实得 %d", n)
	}

	// 8) Retry 失败任务 + ClearFinished
	if n := q2.Retry(""); n != 1 {
		t.Fatalf("Retry('') 应重置 1 条 failed 任务，实得 %d", n)
	}
	q2.Start()
	waitUntil(t, 2*time.Second, func() bool {
		return q2.Status().SucceededRecent == 2
	})
	q2.Stop()
	if cleared := q2.ClearFinished(); cleared != 2 {
		t.Fatalf("ClearFinished 应清理 2 条已结束任务，实得 %d", cleared)
	}
}

func TestWriteback_RangeSelectionAndStrongMatchOnly(t *testing.T) {
	dir := t.TempDir()
	st := New(filepath.Join(dir, "history.json"))
	wbPath := filepath.Join(dir, "writeback_queue.json")

	accA := config.Account{Server: "https://a.example", Token: "t", UserID: "u1"}
	accB := config.Account{Server: "https://b.example", Token: "t", UserID: "u1"}
	accC := config.Account{Server: "https://c.example", Token: "t", UserID: "u1"}
	browse := config.Account{Server: "tvbox://d", Token: "", UserID: ""}
	browse.SetRestValue("source_kind", "quark")

	recA := makeWritebackMovie(ScopeKey(accA.Server, accA.UserID), "550", "Fight Club", true, 3000, 3000, 3000)
	recB := makeWritebackMovie(ScopeKey(accB.Server, accB.UserID), "550", "Fight Club", false, 200, 2500, 1000) // 最早看过(first=1000)
	recC := makeWritebackMovie(ScopeKey(accC.Server, accC.UserID), "550", "Fight Club", false, 400, 2900, 2000) // 最近看过(last=2900)
	_ = st.SaveRecords([]Record{recA, recB, recC})

	// first → 仅 B
	q := NewWritebackQueue(wbPath, st)
	cfgFirst := makeTestConfig(true, "first", true, accA, accB, accC, browse)
	q.config = func() *config.AppConfig { return cfgFirst }
	q.minInterval = 0
	if n := q.EnqueueFromRecord(recA); n != 1 {
		t.Fatalf("RangeFirst 应仅入队 1 条，实得 %d", n)
	}
	if q.Status().Items[0].TargetServer != "https://b.example" {
		t.Fatalf("RangeFirst 应选最早看过的 B，实得 %+v", q.Status().Items)
	}
	q.ClearFinished()

	// latest → 仅 C
	q2 := NewWritebackQueue(filepath.Join(dir, "wb2.json"), st)
	cfgLatest := makeTestConfig(true, "latest", true, accA, accB, accC, browse)
	q2.config = func() *config.AppConfig { return cfgLatest }
	q2.minInterval = 0
	if n := q2.EnqueueFromRecord(recA); n != 1 {
		t.Fatalf("RangeLatest 应仅入队 1 条，实得 %d", n)
	}
	if q2.Status().Items[0].TargetServer != "https://c.example" {
		t.Fatalf("RangeLatest 应选最近看过的 C，实得 %+v", q2.Status().Items)
	}

	// 非 ConfStrong 必须 skipped，严禁调用 writer
	var wrote atomic.Bool
	q2.resolver = func(ctx context.Context, targetSess *emby.Session, s Record) (Candidate, Confidence, error) {
		return Candidate{ID: "maybe", Type: "Movie", Name: s.Title}, ConfPossible, nil
	}
	q2.writer = func(ctx context.Context, targetSess *emby.Session, item Candidate, played bool, posTicks int64) error {
		wrote.Store(true)
		return errors.New("should not be called")
	}
	q2.Start()
	waitUntil(t, 2*time.Second, func() bool {
		return len(q2.Status().Items) == 1 && q2.Status().Items[0].State == WritebackStateSkipped
	})
	q2.Stop()
	if wrote.Load() {
		t.Fatal("ConfPossible 严禁自动回传写入目标服务器")
	}
}

func TestWriteback_CorruptQueueCreatesBackup(t *testing.T) {
	dir := t.TempDir()
	wbPath := filepath.Join(dir, "writeback_queue.json")
	if err := os.WriteFile(wbPath, []byte("{corrupt"), 0o600); err != nil {
		t.Fatal(err)
	}
	q := NewWritebackQueue(wbPath, New(filepath.Join(dir, "h.json")))
	q.config = func() *config.AppConfig { return makeTestConfig(true, "all", true) }
	if st := q.Status(); len(st.Items) != 0 {
		t.Fatalf("损坏队列应返回空列表: %+v", st)
	}
	entries, _ := os.ReadDir(dir)
	found := false
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), "writeback_queue.json.bad.") {
			found = true
		}
	}
	if !found {
		t.Fatal("损坏的 writeback_queue.json 应生成 .bad.<ts> 备份")
	}
}

func waitUntil(t *testing.T, timeout time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(15 * time.Millisecond)
	}
	t.Fatalf("等待条件超时 (%s)", timeout)
}
