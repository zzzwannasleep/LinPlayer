package history

// watch_history.json 的读写 + 续播位置决策。
//

import (
	"bytes"
	"encoding/json"
	"errors"
	"net/url"
	"os"
	"sort"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/fsx"
	"linplayer/core/paths"
)

// progressWriteIntervalSecs 同一条记录的进度写盘最小间隔(秒)。
//
// ★ 播放期每秒都调 Capture 也只落一次 —— 不节流的话一部两小时的片子
// 会往盘上写 7200 次「读-改-写整份文档」。
const progressWriteIntervalSecs = 10

// Document watch_history.json 的顶层结构。
type Document struct {
	SchemaVersion int64    `json:"schema_version"`
	UpdatedAt     int64    `json:"updated_at"`
	Records       []Record `json:"records"`
}

// Store 是 watch_history.json 的读写。
//
// ★ 所有写都是「读-改-写」,必须整段串行 —— 否则两次 Capture 并发会互相吃掉对方的记录,
// 表现是「看了的片子有时候记上有时候没记上」。
type Store struct {
	path      string
	writeMu   sync.Mutex
	lastWrite sync.Map // recordID -> epoch 毫秒
}

// DefaultPath 观看记录的落盘位置。
//
// ★ 在**数据根**下不是 cache 下:观看记录删了就真没了,不能被「清理缓存」顺手带走。
func DefaultPath() string { return paths.HistoryFile() }

// New 造一个 Store。
func New(path string) *Store { return &Store{path: path} }

// Default 用默认路径。
func Default() *Store { return New(DefaultPath()) }

func nowMs() int64 { return time.Now().UnixMilli() }

// LoadDocument 读盘（持锁串行，损坏时留痕备份为 .bad.<ts> 并返回空文档）。
//
// ★ 若检测到旧版非规范/备用线 ScopeKey，自动执行幂等迁移并合并同条目记录。
func (s *Store) LoadDocument() Document {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	return s.loadDocumentLocked(true)
}

func (s *Store) loadDocumentLocked(autoMigrate bool) Document {
	b, err := os.ReadFile(s.path)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			bus.Logf("warn", "读取观看记录失败 path=%s: %v", s.path, err)
		}
		return Document{SchemaVersion: 1, Records: []Record{}}
	}
	if len(bytes.TrimSpace(b)) == 0 {
		return Document{SchemaVersion: 1, Records: []Record{}}
	}
	var d Document
	if err := json.Unmarshal(b, &d); err != nil {
		bakPath, berr := fsx.BackupCorruptFile(s.path)
		if berr != nil {
			bus.Logf("warn", "观看记录 JSON 损坏且备份失败 path=%s err=%v backup_err=%v", s.path, err, berr)
		} else {
			bus.Logf("warn", "观看记录 JSON 损坏，已备份至 %s err=%v", bakPath, err)
		}
		bus.Emit("history.corrupt", map[string]any{
			"path":   s.path,
			"backup": bakPath,
			"error":  err.Error(),
		}, "")
		return Document{SchemaVersion: 1, Records: []Record{}}
	}
	if d.Records == nil {
		d.Records = []Record{}
	}
	if autoMigrate && len(d.Records) > 0 {
		accs := config.Snapshot().AccountList
		if migrated, merged, err := s.migrateRecordsLocked(&d, b, accs); err != nil {
			bus.Logf("warn", "观看记录 ScopeKey 自动迁移落盘失败: %v", err)
		} else if migrated > 0 || merged > 0 {
			bus.Logf("info", "观看记录 ScopeKey 自动迁移完成: migrated=%d merged=%d", migrated, merged)
		}
	}
	return d
}

// MigrateScopes 显式将历史记录中旧的备用线/未归一化 ScopeKey 幂等迁移至账号规范主键。
// 同账号同内容发生碰撞时合并保留 Played(OR)、较大进度、较新 LastPlayedAt、较早 FirstPlayedAt 与较大 PlayCount。
// 无法确定归属的 127.0.0.1/localhost 孤儿记录保留原状不删除并记录警告日志。
func (s *Store) MigrateScopes(accounts []config.Account) (migrated int, merged int, err error) {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	b, rerr := os.ReadFile(s.path)
	if rerr != nil || len(bytes.TrimSpace(b)) == 0 {
		return 0, 0, nil
	}
	d := s.loadDocumentLocked(false)
	if len(d.Records) == 0 {
		return 0, 0, nil
	}
	return s.migrateRecordsLocked(&d, b, accounts)
}

func (s *Store) migrateRecordsLocked(d *Document, rawBefore []byte, accounts []config.Account) (migrated int, merged int, err error) {
	alias := buildServerAliasMap(accounts)
	byID := make(map[string]Record, len(d.Records))
	order := make([]string, 0, len(d.Records))

	for _, r := range d.Records {
		oldScope := r.ScopeKey
		oldID := r.RecordID
		newScope := oldScope
		newID := oldID

		if strings.Contains(oldScope, ":") {
			rawSrv := ServerFromScope(oldScope)
			uid := UserIDFromScope(oldScope)
			canonSrv, ok := resolveMigrationServer(rawSrv, alias)
			if !ok {
				bus.Logf("warn", "watch_history 迁移: 保留无法确定归属的本地反代孤儿记录 scope=%s id=%s", oldScope, oldID)
			} else if canonSrv != "" {
				newScope = canonSrv + ":" + strings.TrimSpace(uid)
				newID = BuildRecordID(newScope, r.MediaKind, r.CanonicalKey)
			}
		}

		if newScope != oldScope || newID != oldID {
			r.ScopeKey = newScope
			r.RecordID = newID
			migrated++
		}

		if prev, exists := byID[r.RecordID]; exists {
			byID[r.RecordID] = mergeRecords(prev, r)
			merged++
			continue
		}
		byID[r.RecordID] = r
		order = append(order, r.RecordID)
	}

	if migrated == 0 && merged == 0 {
		return 0, 0, nil
	}

	// 首次迁移前保留 .pre-scope-mig.bak 备份，绝不覆写既有备份
	if len(rawBefore) > 0 {
		bakPath := s.path + ".pre-scope-mig.bak"
		if _, statErr := os.Lstat(bakPath); errors.Is(statErr, os.ErrNotExist) {
			if berr := fsx.WriteFileAtomic(bakPath, rawBefore, 0o644); berr != nil {
				bus.Logf("warn", "watch_history 迁移前备份失败 path=%s: %v", bakPath, berr)
			}
		}
	}

	out := make([]Record, 0, len(order))
	for _, id := range order {
		out = append(out, byID[id])
	}
	sortRecords(out)
	d.Records = out
	if err := s.writeDocument(out); err != nil {
		return migrated, merged, err
	}
	return migrated, merged, nil
}

func buildServerAliasMap(accounts []config.Account) map[string]string {
	m := make(map[string]string, len(accounts)*4)
	add := func(raw, canon string) {
		if canon == "" {
			return
		}
		if t := strings.TrimSpace(raw); t != "" {
			m[t] = canon
			m[strings.TrimRight(strings.ToLower(t), "/")] = canon
		}
		if c := config.CanonicalServer(raw); c != "" {
			m[c] = canon
		}
	}
	for _, acc := range accounts {
		canon := config.CanonicalServer(acc.Server)
		if canon == "" {
			continue
		}
		add(acc.Server, canon)
		for _, l := range acc.Lines {
			add(l.URL, canon)
		}
		add(acc.ActiveLineURL(), canon)
	}
	return m
}

func resolveMigrationServer(rawSrv string, alias map[string]string) (string, bool) {
	trimmed := strings.TrimSpace(rawSrv)
	if trimmed == "" {
		return "", true
	}
	if canon, ok := alias[trimmed]; ok {
		return canon, true
	}
	lower := strings.TrimRight(strings.ToLower(trimmed), "/")
	if canon, ok := alias[lower]; ok {
		return canon, true
	}
	norm := config.CanonicalServer(trimmed)
	if canon, ok := alias[norm]; ok {
		return canon, true
	}
	if isLoopbackServer(trimmed) {
		return "", false
	}
	return norm, true
}

func isLoopbackServer(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil {
		return false
	}
	h := strings.ToLower(u.Hostname())
	return h == "127.0.0.1" || h == "localhost" || h == "::1"
}

func mergeRecords(a, b Record) Record {
	base, other := a, b
	if b.LastPlayedAt > a.LastPlayedAt || (b.LastPlayedAt == a.LastPlayedAt && b.LastPositionTicks > a.LastPositionTicks) {
		base, other = b, a
	}
	base.Played = a.Played || b.Played
	if other.LastPositionTicks > base.LastPositionTicks {
		base.LastPositionTicks = other.LastPositionTicks
	}
	if other.LastPlayedAt > base.LastPlayedAt {
		base.LastPlayedAt = other.LastPlayedAt
	}
	firstA := a.EffectiveFirstPlayedAt()
	firstB := b.EffectiveFirstPlayedAt()
	first := firstA
	if firstB > 0 && (first == 0 || firstB < first) {
		first = firstB
	}
	base.FirstPlayedAt = &first
	if other.PlayCount > base.PlayCount {
		base.PlayCount = other.PlayCount
	}
	if other.MatchConfidence.rank() > base.MatchConfidence.rank() {
		base.MatchConfidence = other.MatchConfidence
	}
	if base.TmdbID == nil {
		base.TmdbID = other.TmdbID
	}
	if base.SeriesTmdbID == nil {
		base.SeriesTmdbID = other.SeriesTmdbID
	}
	if base.SeriesTitle == nil {
		base.SeriesTitle = other.SeriesTitle
	}
	if base.SeasonNumber == nil {
		base.SeasonNumber = other.SeasonNumber
	}
	if base.EpisodeNo == nil {
		base.EpisodeNo = other.EpisodeNo
	}
	if base.Year == nil {
		base.Year = other.Year
	}
	if base.RunTimeTicks == nil {
		base.RunTimeTicks = other.RunTimeTicks
	}
	if base.PresentationKey == nil {
		base.PresentationKey = other.PresentationKey
	}
	if base.MediaPath == nil {
		base.MediaPath = other.MediaPath
	}
	if base.SourceRef == nil {
		base.SourceRef = other.SourceRef
	}
	if base.RestoredAt == nil || (other.RestoredAt != nil && *other.RestoredAt > *base.RestoredAt) {
		base.RestoredAt = other.RestoredAt
	}
	return base
}

// LoadScope 某服务器的记录,按最近播放倒序。
func (s *Store) LoadScope(scopeKey string) []Record {
	out := []Record{}
	for _, r := range s.LoadDocument().Records {
		if r.ScopeKey == scopeKey {
			out = append(out, r)
		}
	}
	sortRecords(out)
	return out
}

// LoadAll 全部记录(跨服务器)。跨服续播匹配与设置页统计 / 清理用。
func (s *Store) LoadAll() []Record {
	out := s.LoadDocument().Records
	if out == nil {
		out = []Record{}
	}
	sortRecords(out)
	return out
}

// SaveRecord 写一条。replaceIDs 里的旧记录一并删掉。
//
// ★ canonicalKey 变了(比如这次终于查到 TMDB id)时要换 record_id ——
// 不删旧的话一份内容会变成两条,「继续观看」里同一集出现两次。
func (s *Store) SaveRecord(rec Record, replaceIDs []string) error {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	drop := map[string]bool{rec.RecordID: true}
	for _, id := range replaceIDs {
		drop[id] = true
	}
	kept := []Record{}
	for _, e := range s.loadDocumentLocked(true).Records {
		if !drop[e.RecordID] {
			kept = append(kept, e)
		}
	}
	kept = append(kept, rec)
	sortRecords(kept)
	return s.writeDocument(kept)
}

// SaveRecords 在单次锁与单次原子写盘内批量更新多条记录，避免重复写盘。
func (s *Store) SaveRecords(recs []Record) error {
	if len(recs) == 0 {
		return nil
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	drop := make(map[string]bool, len(recs))
	for _, r := range recs {
		drop[r.RecordID] = true
	}
	kept := []Record{}
	for _, e := range s.loadDocumentLocked(true).Records {
		if !drop[e.RecordID] {
			kept = append(kept, e)
		}
	}
	kept = append(kept, recs...)
	sortRecords(kept)
	return s.writeDocument(kept)
}

// DeleteRecord 删一条。
func (s *Store) DeleteRecord(recordID string) error {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	s.lastWrite.Delete(recordID)
	kept := []Record{}
	for _, e := range s.loadDocumentLocked(true).Records {
		if e.RecordID != recordID {
			kept = append(kept, e)
		}
	}
	return s.writeDocument(kept)
}

// ClearAll 清空。
func (s *Store) ClearAll() error {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	s.lastWrite.Range(func(k, _ any) bool { s.lastWrite.Delete(k); return true })
	return s.writeDocument([]Record{})
}

func (s *Store) writeDocument(records []Record) error {
	if records == nil {
		records = []Record{}
	}
	b, err := json.MarshalIndent(Document{SchemaVersion: 1, UpdatedAt: nowMs(), Records: records}, "", "  ")
	if err != nil {
		return err
	}
	// 严格原子写：唯一临时文件 + Sync + Rename（Windows 占用重试）+ 目录同步
	return fsx.WriteFileAtomic(s.path, append(b, '\n'), 0o644)
}

func sortRecords(rs []Record) {
	sort.SliceStable(rs, func(i, j int) bool { return rs[i].LastPlayedAt > rs[j].LastPlayedAt })
}

// findExisting 本服里找同一份内容的既有记录:canonicalKey → lastEmbyItemId → PUK,**三级兜底**。
//
// ★ 三级缺一不可:canonicalKey 会随元数据补全而变(查到 TMDB 之后就换了),
// 只按它找会在那一刻把同一份内容判成新记录。
func findExisting(records []Record, fp Fingerprint, itemID string) *Record {
	for i := range records {
		if records[i].CanonicalKey == fp.CanonicalKey {
			return &records[i]
		}
	}
	for i := range records {
		if records[i].LastEmbyItemID != nil && *records[i].LastEmbyItemID == itemID {
			return &records[i]
		}
	}
	if fp.NormalizedPUK == nil {
		return nil
	}
	for i := range records {
		if p := NormalizePUK(records[i].PresentationKey); p != nil && *p == *fp.NormalizedPUK {
			return &records[i]
		}
	}
	return nil
}

// ---------------------------------------------------------------- 续播位置决策

// ResolveResumeTicks 是这个模块的**主产出**。
//
// 候选进度取**最大值**:远端进度、本服本地记录,外加(crossServer=true 时)其它服务器的记录。
//
// ★ 已看完就不续播:远端 played 直接返回 nil;本服本地记录 played 时**只信远端**
// —— 避免跨服记录覆盖用户在本服的「已看完」。
func (s *Store) ResolveResumeTicks(scopeKey string, candidate Candidate, seriesTmdbID *string,
	remoteTicks *int64, remotePlayed bool, crossServer bool) *int64 {
	if remotePlayed {
		return nil
	}
	normalizedRemote := normalizeTicks(remoteTicks, candidate.RunTimeTicks)
	fp, ok := FingerprintOfCandidate(candidate, seriesTmdbID)
	if !ok {
		return normalizedRemote
	}

	records := s.LoadScope(scopeKey)
	existing := findExisting(records, fp, candidate.ID)
	if existing != nil && existing.Played {
		return normalizedRemote
	}

	best := normalizedRemote
	if existing != nil {
		rt := candidate.RunTimeTicks
		if rt == nil {
			rt = existing.RunTimeTicks
		}
		best = MaxPositionTicks(best, normalizeTicks(&existing.LastPositionTicks, rt))
	}
	if crossServer {
		best = MaxPositionTicks(best, s.crossServerTicks(candidate, seriesTmdbID, scopeKey))
	}
	return best
}

// crossServerTicks 扫描**其它** scope 下的记录,找与当前条目匹配的最远进度。
//
// ★ 仅采用 strong / possible,避免误续播；跨服严禁使用 PresentationUniqueKey。
// ★ 匹配时 unique=true:跨服扫描是「这一条记录和当前这个条目」的一对一比较,
// 候选天然唯一。
func (s *Store) crossServerTicks(candidate Candidate, seriesTmdbID *string, currentScope string) *int64 {
	all := s.LoadAll()
	var best *int64
	for _, rec := range all {
		if rec.ScopeKey == currentScope {
			continue // 本服记录已在上层处理
		}
		if rec.Played || rec.LastPositionTicks <= 0 {
			continue
		}
		if !MatchRecordCrossServer(rec, candidate, seriesTmdbID, true).Confidence.IsTrusted() {
			continue
		}
		rt := candidate.RunTimeTicks
		if rt == nil {
			rt = rec.RunTimeTicks
		}
		p := rec.LastPositionTicks
		best = MaxPositionTicks(best, normalizeTicks(&p, rt))
	}
	return best
}

// normalizeTicks 进度归一化:<=0 视为「没有进度」;有时长则夹到时长内。
func normalizeTicks(pos *int64, runtime *int64) *int64 {
	if pos == nil || *pos <= 0 {
		return nil
	}
	v := *pos
	if runtime != nil && *runtime > 0 && v > *runtime {
		v = *runtime
	}
	return &v
}

// ---------------------------------------------------------------- 落记录

// CaptureOpts 落记录的入参。
type CaptureOpts struct {
	ScopeKey      string
	Candidate     Candidate
	SeriesTmdbID  *string
	PositionTicks int64
	Source        WriteSource
	// WatchedThresholdPercent 看过百分之多少算看完。
	WatchedThresholdPercent int64
	IncrementPlayCount      bool
	/* ForcePlayed 直接指定「已看 / 未看」,不按阈值算。**只给手动标记那条路用。**

	   ☠ 不能拿「位置 = 片长 + 阈值 100」去凑:片长未知(RunTimeTicks 为 nil)时
	   isPlayed 恒为 false,于是「标记为已看」会**静默地什么都没标上** ——
	   而服务器那边已经标上了,两边从此对不上。
	   把意图写成字段,比把意图编码进两个参数的组合安全。

	   ★ 位置不用额外处理:手动标记这条路本来就不传 PositionTicks,
	     缺省 0 —— 标已看 / 标未看都会把旧进度覆盖掉,正是想要的。
	     (试过加一条「标已看就把位置推到片尾」的分支,注入验红时发现
	      它一条断言都影响不到 —— 死代码,删了。) */
	ForcePlayed *bool
	// Force 跳过节流。停播时要用 —— 那一下必须落盘,否则最后几秒的进度丢了。
	Force bool
	// SourceRef 数据源播放带上的条目快照(见 Record.SourceRef);空则沿用既有记录的。
	SourceRef json.RawMessage
}

// Capture 播放期落记录。返回落盘后的记录;非 Movie/Episode 返回 nil(不记录)。
//
// ★ 全程「读→查既有→节流判定→计算 playCount/firstAt/played→替换/追加→写盘」
// 收进同一把 writeMu 锁内，消除双协程并发覆盖与 play_count 丢失。
// ★ 节流:同一条记录 10s 内重复调用直接返回既有记录(Force / IncrementPlayCount 例外)。
func (s *Store) Capture(o CaptureOpts) *Record {
	fp, ok := FingerprintOfCandidate(o.Candidate, o.SeriesTmdbID)
	if !ok {
		return nil
	}

	s.writeMu.Lock()
	defer s.writeMu.Unlock()

	doc := s.loadDocumentLocked(true)
	scopeRecords := make([]Record, 0)
	for _, r := range doc.Records {
		if r.ScopeKey == o.ScopeKey {
			scopeRecords = append(scopeRecords, r)
		}
	}
	sortRecords(scopeRecords)
	existing := findExisting(scopeRecords, fp, o.Candidate.ID)
	recordID := BuildRecordID(o.ScopeKey, fp.MediaKind, fp.CanonicalKey)

	if !o.Force && existing != nil && !o.IncrementPlayCount && !s.shouldPersist(recordID) {
		copied := *existing
		return &copied
	}

	now := nowMs()
	hi := o.PositionTicks
	if o.Candidate.RunTimeTicks != nil {
		hi = *o.Candidate.RunTimeTicks
	}
	if hi < 0 {
		hi = 0
	}
	pos := o.PositionTicks
	if pos < 0 {
		pos = 0
	}
	if pos > hi {
		pos = hi
	}
	played := isPlayed(pos, o.Candidate.RunTimeTicks, o.WatchedThresholdPercent)
	if o.ForcePlayed != nil {
		played = *o.ForcePlayed
	} else if existing != nil && existing.Played {
		// 未显式传 ForcePlayed 时（普通播放进度上报），不把已看记录从头试看静默抹回 false
		played = true
	}

	playCount := int64(0)
	if existing != nil {
		playCount = existing.PlayCount
	}
	if o.IncrementPlayCount || existing == nil {
		playCount++
	}

	firstAt := now
	if existing != nil {
		if existing.FirstPlayedAt != nil {
			firstAt = *existing.FirstPlayedAt
		} else {
			firstAt = existing.LastPlayedAt
		}
	}

	conf := ConfNone
	var restoredAt *int64
	if existing != nil {
		if existing.MatchConfidence != "" {
			conf = existing.MatchConfidence
		}
		restoredAt = existing.RestoredAt
	}

	rec := Record{
		RecordID:          recordID,
		ScopeKey:          o.ScopeKey,
		MediaKind:         fp.MediaKind,
		CanonicalKey:      fp.CanonicalKey,
		TmdbID:            fp.TmdbID,
		SeriesTmdbID:      fp.SeriesTmdbID,
		Title:             o.Candidate.Name,
		SeriesTitle:       o.Candidate.SeriesName,
		SeasonNumber:      o.Candidate.SeasonNo,
		EpisodeNo:         o.Candidate.EpisodeNo,
		Year:              o.Candidate.Year,
		LastPositionTicks: pos,
		RunTimeTicks:      o.Candidate.RunTimeTicks,
		Played:            played,
		PlayCount:         playCount,
		LastPlayedAt:      now,
		FirstPlayedAt:     &firstAt,
		LastEmbyItemID:    &o.Candidate.ID,
		MatchConfidence:   conf,
		RestoredAt:        restoredAt,
		LastWriteSource:   o.Source,
		PresentationKey:   o.Candidate.PresentationKey,
		MediaPath:         o.Candidate.Path,
		SourceRef:         o.SourceRef,
	}
	if rec.SourceRef == nil && existing != nil {
		rec.SourceRef = existing.SourceRef
	}

	// ★ canonicalKey 变了 → 旧 id 的记录要删掉,不然一份内容两条
	drop := map[string]bool{recordID: true}
	var replaced []string
	if existing != nil && existing.RecordID != rec.RecordID {
		replaced = []string{existing.RecordID}
		drop[existing.RecordID] = true
	}
	kept := make([]Record, 0, len(doc.Records)+1)
	for _, e := range doc.Records {
		if !drop[e.RecordID] {
			kept = append(kept, e)
		}
	}
	kept = append(kept, rec)
	sortRecords(kept)
	if err := s.writeDocument(kept); err != nil {
		return nil
	}
	s.lastWrite.Store(recordID, now)
	for _, old := range replaced {
		s.lastWrite.Delete(old)
	}
	return &rec
}

func (s *Store) shouldPersist(recordID string) bool {
	v, ok := s.lastWrite.Load(recordID)
	if !ok {
		return true
	}
	at, _ := v.(int64)
	return (nowMs()-at)/1000 >= progressWriteIntervalSecs
}

// isPlayed 已看判定:看过 threshold% 即算看完。
//
// ★ **无时长 → 判不了,不算看完** —— 猜错的方向是「把没看完的标成看完」,那更糟。
//
// ☠ **阈值 ≤ 0 也一律不算看完。** 0 的字面含义是「位置 ≥ 0 就算看完」,
// 也就是**每一条落进来的记录都是已看完** —— 而 0 从来不是谁的本意,
// 它是「调用方忘了填这个字段」的样子(Go 的缺省是零值)。
// 把「忘了填」翻译成「全都看完了」是这一层最贵的一种沉默。
func isPlayed(positionTicks int64, runTimeTicks *int64, thresholdPercent int64) bool {
	if runTimeTicks == nil || *runTimeTicks <= 0 || thresholdPercent <= 0 {
		return false
	}
	return float64(positionTicks)/float64(*runTimeTicks) >= float64(thresholdPercent)/100.0
}

// RecordWritebackResult 回传成功后在 writeMu 内读-改-写同步本地的目标记录，
// 防止用旧快照覆盖播放中的最新进度，并打上 cross_server_writeback 来源标记防循环回传。
func (s *Store) RecordWritebackResult(target Record, played bool, positionTicks int64) error {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()

	doc := s.loadDocumentLocked(true)
	now := nowMs()
	idx := -1
	for i := range doc.Records {
		if doc.Records[i].RecordID == target.RecordID {
			idx = i
			break
		}
	}
	if idx < 0 && target.CanonicalKey != "" {
		for i := range doc.Records {
			if doc.Records[i].ScopeKey == target.ScopeKey && doc.Records[i].CanonicalKey == target.CanonicalKey {
				idx = i
				break
			}
		}
	}
	if idx >= 0 {
		cur := doc.Records[idx]
		cur.Played = played || cur.Played
		if positionTicks > cur.LastPositionTicks && !cur.Played {
			cur.LastPositionTicks = positionTicks
		}
		if cur.LastEmbyItemID == nil || *cur.LastEmbyItemID == "" {
			cur.LastEmbyItemID = target.LastEmbyItemID
		}
		cur.LastWriteSource = SourceCrossServerWriteback
		cur.RestoredAt = &now
		if target.MatchConfidence.rank() > cur.MatchConfidence.rank() {
			cur.MatchConfidence = target.MatchConfidence
		}
		doc.Records[idx] = cur
	} else {
		updated := target
		updated.Played = played || updated.Played
		if positionTicks > updated.LastPositionTicks && !updated.Played {
			updated.LastPositionTicks = positionTicks
		}
		updated.LastWriteSource = SourceCrossServerWriteback
		updated.RestoredAt = &now
		if updated.LastPlayedAt == 0 {
			updated.LastPlayedAt = now
		}
		if updated.FirstPlayedAt == nil {
			fp := updated.LastPlayedAt
			updated.FirstPlayedAt = &fp
		}
		doc.Records = append(doc.Records, updated)
	}
	sortRecords(doc.Records)
	return s.writeDocument(doc.Records)
}
