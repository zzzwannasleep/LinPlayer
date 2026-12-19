package sync

// 追剧日历回宿主时加的两项(D366):
//   ① 已在 Emby 媒体库里的集标「已入库 / 可播」,点了直接播;
//   ② 开播提醒:追的剧有新集发系统通知(应用没开时由 Android 的后台任务来问这一条)。

import (
	"context"
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/emby"
	"linplayer/core/fsx"
	"linplayer/core/paths"
)

var embyClient *emby.Client

// LibraryHit 日历条目在当前 Emby 服务器上的对应物。
type LibraryHit struct {
	SeriesID string `json:"series_id"`
	// ItemID 能直接播的条目:有这一集就是这一集,只知道剧入库了就是剧本身。
	ItemID   string `json:"item_id"`
	Playable bool   `json:"playable"` // true = 这一集已入库,点了直接播;false = 只是这部剧在库里
}

type libQuery struct {
	Key     string `json:"key"`
	Title   string `json:"title"`
	TMDBID  *int64 `json:"tmdb_id"`
	Season  *int   `json:"season"`
	Episode *int   `json:"episode"`
}

func normTitle(s string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(s) {
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			b.WriteRune(r)
		}
	}
	return b.String()
}

// calLibCache 缓存单部番剧在某台 Emby 服务器上的匹配结果，避免频繁切回日历页重复轰炸 Search 接口。
type calLibCacheItem struct {
	seriesID string
	exp      time.Time
}

var (
	calLibCacheMu sync.Mutex
	calLibCache   = map[string]calLibCacheItem{}
)

const calLibCacheTTL = 15 * time.Minute

func calLibCacheGet(key string) (string, bool) {
	calLibCacheMu.Lock()
	defer calLibCacheMu.Unlock()
	it, ok := calLibCache[key]
	if !ok || time.Now().After(it.exp) {
		return "", false
	}
	return it.seriesID, true
}

func calLibCachePut(key, seriesID string) {
	calLibCacheMu.Lock()
	if len(calLibCache) > 2000 {
		calLibCache = map[string]calLibCacheItem{}
	}
	calLibCache[key] = calLibCacheItem{seriesID: seriesID, exp: time.Now().Add(calLibCacheTTL)}
	calLibCacheMu.Unlock()
}

// calendarLibrary 对当前活跃的 Emby 服务器核对已入库状态。
// 带 15 分钟匹配缓存、按归一化标题去重、低并发(2)且遇 429 立即熔断中止，防止把服主风控打穿。
func calendarLibrary(ctx context.Context, qs []libQuery) (map[string]LibraryHit, error) {
	out := map[string]LibraryHit{}
	c := config.Current()
	acc := c.ActiveAccount()
	if acc == nil || acc.IsFileBrowse() {
		return out, nil // 当前不是 Emby:没有媒体库可对,不是错误
	}
	s := &emby.Session{Server: acc.ActiveLineURL(), Token: acc.Token, UserID: acc.UserID, DeviceID: c.DeviceID}
	if emby.IsRateLimited(s.Server) {
		return out, nil
	}
	prefix := s.Server + "|" + s.UserID + "|"

	series := map[string]string{} // key → series id
	var ids []string
	byTmdb := map[string][]string{}
	for _, q := range qs {
		if q.TMDBID != nil {
			t := strconv.FormatInt(*q.TMDBID, 10)
			if sid, ok := calLibCacheGet(prefix + "tmdb:" + t); ok {
				if sid != "" {
					series[q.Key] = sid
				}
				continue
			}
			if _, seen := byTmdb[t]; !seen {
				ids = append(ids, t)
			}
			byTmdb[t] = append(byTmdb[t], q.Key)
		}
	}
	if len(ids) > 0 && !emby.IsRateLimited(s.Server) {
		if items, err := embyClient.ByTmdb(ctx, s, "Series", ids); err == nil {
			hitTmdb := map[string]string{}
			for _, it := range items {
				tid := emby.ProviderOf(it.ProviderIDs, "Tmdb")
				if tid != "" {
					hitTmdb[tid] = it.ID
				}
				for _, k := range byTmdb[tid] {
					series[k] = it.ID
				}
			}
			if !emby.IsRateLimited(s.Server) {
				for _, tid := range ids {
					calLibCachePut(prefix+"tmdb:"+tid, hitTmdb[tid])
				}
			}
		}
	}

	// 按归一化片名去重，避免 Bangumi + Bilibili 重叠条目重复发 Search
	type titleGroup struct {
		title string
		norm  string
		keys  []string
	}
	groupIdx := map[string]int{}
	var groups []titleGroup
	for _, q := range qs {
		if series[q.Key] != "" {
			continue
		}
		t := strings.TrimSpace(q.Title)
		if t == "" {
			continue
		}
		nt := normTitle(t)
		if nt == "" {
			continue
		}
		if sid, ok := calLibCacheGet(prefix + "title:" + nt); ok {
			if sid != "" {
				series[q.Key] = sid
			}
			continue
		}
		if idx, ok := groupIdx[nt]; ok {
			groups[idx].keys = append(groups[idx].keys, q.Key)
		} else {
			groupIdx[nt] = len(groups)
			groups = append(groups, titleGroup{title: t, norm: nt, keys: []string{q.Key}})
		}
	}

	var mu sync.Mutex
	var wg sync.WaitGroup
	// 并发从 6 降到 2，且每步检查 429 冷却，避免打开日历页就把 Emby 风控打爆。
	sem := make(chan struct{}, 2)
	for _, g := range groups {
		if emby.IsRateLimited(s.Server) || ctx.Err() != nil {
			break
		}
		wg.Add(1)
		sem <- struct{}{}
		go func(g titleGroup) {
			defer wg.Done()
			defer func() { <-sem }()
			if emby.IsRateLimited(s.Server) || ctx.Err() != nil {
				return
			}
			items, err := embyClient.Search(ctx, s, g.title, []string{"Series"}, 5, "")
			if err != nil {
				return
			}
			var found string
			for _, it := range items {
				if normTitle(it.Name) == g.norm {
					found = it.ID
					break
				}
			}
			if !emby.IsRateLimited(s.Server) {
				calLibCachePut(prefix+"title:"+g.norm, found)
			}
			if found != "" {
				mu.Lock()
				for _, k := range g.keys {
					series[k] = found
				}
				mu.Unlock()
			}
		}(g)
	}
	wg.Wait()

	eps := map[string][]emby.Item{}
	for _, q := range qs {
		sid := series[q.Key]
		if sid == "" {
			continue
		}
		hit := LibraryHit{SeriesID: sid, ItemID: sid}
		if q.Episode != nil && !emby.IsRateLimited(s.Server) {
			list, ok := eps[sid]
			if !ok {
				list, _ = embyClient.AllEpisodes(ctx, s, sid)
				eps[sid] = list
			}
			for _, e := range list {
				if e.EpisodeNo != nil && int(*e.EpisodeNo) == *q.Episode && (q.Season == nil || e.SeasonNo == nil || int(*e.SeasonNo) == *q.Season) {
					hit.ItemID, hit.Playable = e.ID, true
					break
				}
			}
		}
		out[q.Key] = hit
	}
	return out, nil
}

// ---------------------------------------------------------------- 开播提醒

type notifiedFile struct {
	Seen map[string]int64 `json:"seen"` // 条目键 → 提醒时刻
}

func notifiedPath() string { return filepath.Join(paths.Root(), "calendar_notified.json") }

// entryKey 一条放送的身份:同一部剧同一集只提醒一次。
func entryKey(e CalendarEntry, day string) string {
	id := e.Title
	if e.TMDBID != nil {
		id = "tmdb" + strconv.FormatInt(*e.TMDBID, 10)
	} else if e.BangumiID != nil {
		id = "bgm" + strconv.FormatInt(*e.BangumiID, 10)
	}
	if e.Season != nil && e.Episode != nil {
		return id + "#S" + strconv.Itoa(*e.Season) + "E" + strconv.Itoa(*e.Episode)
	}
	return id + "@" + day // 按剧的放送表(Bangumi):每个放送日提醒一次
}

// dueEntries 从「只看我追的」放送里挑出:已经开播、开播在 window 以内、还没提醒过的。
func dueEntries(entries []CalendarEntry, now time.Time, window time.Duration, seen map[string]int64) []CalendarEntry {
	var out []CalendarEntry
	for _, e := range entries {
		var at time.Time
		switch {
		case e.AirDate != nil:
			t, err := time.Parse(time.RFC3339, *e.AirDate)
			if err != nil {
				continue
			}
			at = t
		case e.Weekday != nil:
			// 按周放送:今天是放送日,且过了放送时刻(没有时刻就按当天 0 点)
			wd := int(now.Weekday())
			if wd == 0 {
				wd = 7
			}
			if wd != *e.Weekday {
				continue
			}
			at = time.Date(now.Year(), now.Month(), now.Day(), 0, 0, 0, 0, now.Location())
			if e.BroadcastAt != nil {
				if t, err := time.Parse(time.RFC3339, *e.BroadcastAt); err == nil {
					lt := t.In(now.Location())
					at = time.Date(now.Year(), now.Month(), now.Day(), lt.Hour(), lt.Minute(), 0, 0, now.Location())
				}
			}
		default:
			continue
		}
		if at.After(now) || now.Sub(at) > window {
			continue
		}
		k := entryKey(e, now.Format("2006-01-02"))
		if _, ok := seen[k]; ok {
			continue
		}
		seen[k] = now.Unix()
		out = append(out, e)
	}
	return out
}

var notifiedMu sync.Mutex

func loadNotifiedLocked() notifiedFile {
	var nf notifiedFile
	p := notifiedPath()
	b, err := os.ReadFile(p)
	if err == nil {
		if uerr := json.Unmarshal(b, &nf); uerr != nil {
			bak, berr := fsx.BackupCorruptFile(p)
			log.Printf("[sync] calendar_notified.json 已损坏(%v)，备份=%s err=%v，从空表恢复", uerr, bak, berr)
			nf = notifiedFile{}
		}
	}
	if nf.Seen == nil {
		nf.Seen = map[string]int64{}
	}
	return nf
}

func saveNotifiedLocked(nf notifiedFile, now time.Time) error {
	for k, at := range nf.Seen { // 只留两周,文件不无限长
		if now.Unix()-at > 14*24*3600 {
			delete(nf.Seen, k)
		}
	}
	b, err := json.Marshal(nf)
	if err != nil {
		return err
	}
	return fsx.WriteFileAtomic(notifiedPath(), b, 0o644)
}

// collectDueEntries 筛选未提醒过的已开播条目及其身份键，不原地修改 seen。
func collectDueEntries(entries []CalendarEntry, now time.Time, window time.Duration, seen map[string]int64) ([]CalendarEntry, []string) {
	seenCopy := make(map[string]int64, len(seen))
	for k, v := range seen {
		seenCopy[k] = v
	}
	due := dueEntries(entries, now, window, seenCopy)
	keys := make([]string, 0, len(due))
	day := now.Format("2006-01-02")
	for _, e := range due {
		keys = append(keys, entryKey(e, day))
	}
	return due, keys
}

// calendarDueWithDeliver 开播提醒：两家账号「只看我追的」里新开播的。
// ★ 仅在 deliver 返回 nil 后才将对应条目写入 calendar_notified.json，避免投递失败吞掉提醒。
func calendarDueWithDeliver(ctx context.Context, deliver func([]CalendarEntry) error) ([]CalendarEntry, error) {
	var all []CalendarEntry
	var firstErr error
	if a := Load("trakt"); a != nil {
		all = append(all, TraktCalendar(ctx, a, 2, 4, true)...)
	}
	if a := Load("bangumi"); a != nil {
		entries, err := BangumiCalendarWithErr(ctx, a, true)
		if err != nil {
			firstErr = err
		} else {
			all = append(all, entries...)
		}
	}
	if len(all) == 0 && firstErr != nil {
		return nil, firstErr
	}

	now := time.Now()
	notifiedMu.Lock()
	nf := loadNotifiedLocked()
	due, keys := collectDueEntries(all, now, 24*time.Hour, nf.Seen)
	notifiedMu.Unlock()

	if len(due) == 0 {
		return []CalendarEntry{}, nil
	}
	if deliver != nil {
		if err := deliver(due); err != nil {
			return nil, err
		}
	}

	notifiedMu.Lock()
	nf = loadNotifiedLocked()
	for _, k := range keys {
		nf.Seen[k] = now.Unix()
	}
	saveErr := saveNotifiedLocked(nf, now)
	notifiedMu.Unlock()
	if saveErr != nil {
		return due, saveErr
	}
	return due, nil
}

// calendarDue 开播提醒：使用原子写与互斥锁保护，返回待通知条目并在落盘前不吞掉拉取错误。
func calendarDue(ctx context.Context) ([]CalendarEntry, error) {
	return calendarDueWithDeliver(ctx, nil)
}

func registerLibrary(version string) {
	embyClient = emby.NewClient(version)
	bus.Register("sync.calendarLibrary", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		var qs []libQuery
		b, _ := json.Marshal(a["entries"])
		if err := json.Unmarshal(b, &qs); err != nil {
			return nil, bus.NewErr(bus.EInvalid, "entries 格式不对")
		}
		return calendarLibrary(ctx, qs)
	})
	bus.Register("sync.calendarDue", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		if !config.Current().PrefsOf().CalendarNotify {
			return []CalendarEntry{}, nil
		}
		return calendarDue(ctx)
	})
}
