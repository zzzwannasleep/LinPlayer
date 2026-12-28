package localmedia

import (
	"context"
	"fmt"
	"math/rand"
	"sort"
	"strings"
	"sync"
	"time"

	"linplayer/core/config"
	"linplayer/core/emby"
)

const (
	ViewAll       = "localmedia:all"
	ViewMovies    = "localmedia:movies"
	ViewTV        = "localmedia:tv"
	ViewUnmatched = "localmedia:unmatched"
)

// 编译期接口契约检查：确保 Adapter 完整实现 emby.Backend。
var _ emby.Backend = (*Adapter)(nil)

// Adapter 将 localmedia 纯应用内虚拟媒体库适配为 emby.Backend（SPEC §8）。
type Adapter struct {
	Store   *Store
	Scanner *ScanManager
}

var (
	defaultAdapterMu sync.Mutex
	defaultAdapter   *Adapter
)

// NewAdapter 创建 Adapter。
func NewAdapter(store *Store, scanner *ScanManager) *Adapter {
	if store == nil {
		store = DefaultStore()
	}
	if scanner == nil {
		scanner = DefaultScanner()
	}
	return &Adapter{Store: store, Scanner: scanner}
}

// DefaultAdapter 返回全局 Adapter 单例。
func DefaultAdapter() *Adapter {
	defaultAdapterMu.Lock()
	defer defaultAdapterMu.Unlock()
	if defaultAdapter == nil {
		defaultAdapter = NewAdapter(DefaultStore(), DefaultScanner())
	}
	return defaultAdapter
}

// RegisterBackendForKind 将 localmedia Adapter 注册为指定 source_kind（如 "local" 或网盘 kind）的 emby.Backend。
func RegisterBackendForKind(kind string) {
	k := strings.ToLower(strings.TrimSpace(kind))
	if k == "" || k == "emby" {
		return
	}
	emby.RegisterBackend(k, DefaultAdapter())
}

func (a *Adapter) withReadIndex(s *emby.Session, fn func(idx *MediaIndex)) {
	if s == nil {
		fn(NewMediaIndex(""))
		return
	}
	a.Store.WithReadIndex(s.Server, fn)
}

func (a *Adapter) fsFor(s *emby.Session) (MediaFS, error) {
	if s == nil {
		return nil, fmt.Errorf("localmedia: nil session")
	}
	if a.Scanner != nil && a.Scanner.FSResolver != nil {
		return a.Scanner.FSResolver(s.Server)
	}
	kind := strings.ToLower(strings.TrimSpace(s.SourceKind))
	if kind == "" || kind == "emby" {
		if acc := config.Current().Resolve(s.Server); acc != nil {
			kind = acc.SourceKind()
		}
	}
	if kind == "" || kind == "emby" {
		kind = "local"
	}
	fs, ok := GetFS(kind)
	if !ok {
		return nil, fmt.Errorf("localmedia: no MediaFS registered for kind %q", kind)
	}
	return fs, nil
}

// Views 返回虚拟媒体库视图（全部影视 / 电影 / 剧集 / 未识别）。
func (a *Adapter) Views(_ context.Context, s *emby.Session) ([]emby.Item, error) {
	var unmatchedCount int
	a.withReadIndex(s, func(idx *MediaIndex) {
		unmatchedCount = len(idx.Unmatched)
	})
	views := []emby.Item{
		{ID: ViewAll, Name: "全部影视", Type: "CollectionFolder", IsFolder: true, Genres: []string{}, Tags: []string{}, Studios: []emby.Named{}, ProviderIDs: map[string]string{}},
		{ID: ViewMovies, Name: "电影", Type: "CollectionFolder", IsFolder: true, Genres: []string{}, Tags: []string{}, Studios: []emby.Named{}, ProviderIDs: map[string]string{}},
		{ID: ViewTV, Name: "剧集", Type: "CollectionFolder", IsFolder: true, Genres: []string{}, Tags: []string{}, Studios: []emby.Named{}, ProviderIDs: map[string]string{}},
	}
	if unmatchedCount > 0 {
		views = append(views, emby.Item{
			ID: ViewUnmatched, Name: fmt.Sprintf("未识别 (%d)", unmatchedCount),
			Type: "CollectionFolder", IsFolder: true, Genres: []string{}, Tags: []string{}, Studios: []emby.Named{}, ProviderIDs: map[string]string{},
		})
	}
	return views, nil
}

// Latest 按 FileBinding.AddedAt 倒序返回最近入库的电影/剧集。
func (a *Adapter) Latest(_ context.Context, s *emby.Session, parentID string, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 20
	}
	type scored struct {
		addedAt int64
		item    emby.Item
	}
	var all []scored
	a.withReadIndex(s, func(idx *MediaIndex) {
		if parentID == "" || parentID == ViewAll || parentID == ViewMovies {
			for _, m := range idx.Movies {
				all = append(all, scored{addedAt: movieAddedAt(m), item: movieToEmbyItem(idx, m)})
			}
		}
		if parentID == "" || parentID == ViewAll || parentID == ViewTV {
			for _, ser := range idx.Series {
				all = append(all, scored{addedAt: seriesAddedAt(ser), item: seriesToEmbyItem(idx, ser)})
			}
		}
		if parentID == ViewUnmatched {
			for _, u := range idx.Unmatched {
				all = append(all, scored{addedAt: u.AddedAt, item: unmatchedToEmbyItem(idx, u)})
			}
		}
	})
	sort.SliceStable(all, func(i, j int) bool {
		if all[i].addedAt != all[j].addedAt {
			return all[i].addedAt > all[j].addedAt
		}
		return all[i].item.Name < all[j].item.Name
	})
	if len(all) > limit {
		all = all[:limit]
	}
	out := make([]emby.Item, len(all))
	for i, s := range all {
		out[i] = s.item
	}
	return out, nil
}

// Resume 返回未看完且未隐藏的继续观看条目。
func (a *Adapter) Resume(_ context.Context, s *emby.Session, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 20
	}
	type rec struct {
		ts   int64
		item emby.Item
	}
	var list []rec
	a.withReadIndex(s, func(idx *MediaIndex) {
		for itemID, ws := range idx.WatchStates {
			if ws == nil || ws.Played || ws.HiddenResume || ws.ResumeSecs <= 0 {
				continue
			}
			if it, ok := itemByID(idx, itemID); ok {
				if it.SeriesID != nil {
					if sws := idx.WatchStates[*it.SeriesID]; sws != nil && sws.HiddenResume {
						continue
					}
				}
				ts := ws.LastPlayedAt
				if ts == 0 {
					ts = ws.UpdatedAt
				}
				list = append(list, rec{ts: ts, item: it})
			}
		}
	})
	sort.SliceStable(list, func(i, j int) bool { return list[i].ts > list[j].ts })
	if len(list) > limit {
		list = list[:limit]
	}
	out := make([]emby.Item, len(list))
	for i, r := range list {
		out[i] = r.item
	}
	return out, nil
}

// NextUp 基于观看状态计算每部剧的「下一集」。
func (a *Adapter) NextUp(_ context.Context, s *emby.Session, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 20
	}
	type rec struct {
		ts   int64
		item emby.Item
	}
	var list []rec
	a.withReadIndex(s, func(idx *MediaIndex) {
		for _, ser := range idx.Series {
			if sws := idx.WatchStates[ser.ID]; sws != nil && sws.HiddenResume {
				continue
			}
			if ep, ts := nextUpEpisodeForSeries(idx, ser); ep != nil {
				list = append(list, rec{ts: ts, item: episodeToEmbyItem(idx, ser, ep)})
			}
		}
	})
	sort.SliceStable(list, func(i, j int) bool { return list[i].ts > list[j].ts })
	if len(list) > limit {
		list = list[:limit]
	}
	out := make([]emby.Item, len(list))
	for i, r := range list {
		out[i] = r.item
	}
	return out, nil
}

// Favorites 返回用户收藏的条目。
func (a *Adapter) Favorites(_ context.Context, s *emby.Session) ([]emby.Item, error) {
	out := []emby.Item{}
	a.withReadIndex(s, func(idx *MediaIndex) {
		for itemID, ws := range idx.WatchStates {
			if ws != nil && ws.IsFavorite {
				if it, ok := itemByID(idx, itemID); ok {
					out = append(out, it)
				}
			}
		}
	})
	sort.SliceStable(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out, nil
}

func (a *Adapter) Collections(_ context.Context, _ *emby.Session) ([]emby.Item, error) {
	return []emby.Item{}, nil
}

func (a *Adapter) Collection(_ context.Context, _ *emby.Session, _ string) (*emby.CollectionItems, error) {
	return &emby.CollectionItems{Movies: []emby.Item{}, Series: []emby.Item{}, Others: []emby.Item{}}, nil
}

// Items 支持筛选（类型/年份/评分/标签/工作室/已看状态）、排序与分页。
func (a *Adapter) Items(_ context.Context, s *emby.Session, parentID string, q *emby.ItemQuery) (*emby.Page, error) {
	var pool []emby.Item
	a.withReadIndex(s, func(idx *MediaIndex) {
		switch parentID {
		case ViewMovies:
			for _, m := range idx.Movies {
				pool = append(pool, movieToEmbyItem(idx, m))
			}
		case ViewTV:
			for _, ser := range idx.Series {
				pool = append(pool, seriesToEmbyItem(idx, ser))
			}
		case ViewUnmatched:
			for _, u := range idx.Unmatched {
				pool = append(pool, unmatchedToEmbyItem(idx, u))
			}
		default:
			for _, m := range idx.Movies {
				pool = append(pool, movieToEmbyItem(idx, m))
			}
			for _, ser := range idx.Series {
				pool = append(pool, seriesToEmbyItem(idx, ser))
			}
		}
	})

	filtered := filterItems(pool, q)
	sortItems(filtered, q)

	total := int64(len(filtered))
	start := 0
	if q != nil && q.StartIndex != nil && *q.StartIndex > 0 {
		start = *q.StartIndex
	}
	if start > len(filtered) {
		start = len(filtered)
	}
	end := len(filtered)
	if q != nil && q.Limit != nil && *q.Limit > 0 && start+*q.Limit < end {
		end = start + *q.Limit
	}
	pageItems := filtered[start:end]
	if pageItems == nil {
		pageItems = []emby.Item{}
	}
	return &emby.Page{Items: pageItems, Total: total}, nil
}

// RandomPicks 随机挑片。
func (a *Adapter) RandomPicks(_ context.Context, s *emby.Session, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 10
	}
	var pool []emby.Item
	a.withReadIndex(s, func(idx *MediaIndex) {
		pool = make([]emby.Item, 0, len(idx.Movies)+len(idx.Series))
		for _, m := range idx.Movies {
			pool = append(pool, movieToEmbyItem(idx, m))
		}
		for _, ser := range idx.Series {
			pool = append(pool, seriesToEmbyItem(idx, ser))
		}
	})
	rng := rand.New(rand.NewSource(time.Now().UnixNano()))
	rng.Shuffle(len(pool), func(i, j int) { pool[i], pool[j] = pool[j], pool[i] })
	if len(pool) > limit {
		pool = pool[:limit]
	}
	return pool, nil
}

// FiltersOf 返回当前视图可用的筛选分面（类型 / 年份 / 标签 / 工作室）。
func (a *Adapter) FiltersOf(_ context.Context, s *emby.Session, parentID string) (*emby.Filters, error) {
	page, _ := a.Items(context.Background(), s, parentID, nil)
	gSet := map[string]bool{}
	tSet := map[string]bool{}
	ySet := map[int64]bool{}
	sSet := map[string]bool{}
	for _, it := range page.Items {
		for _, g := range it.Genres {
			if g != "" {
				gSet[g] = true
			}
		}
		for _, t := range it.Tags {
			if t != "" {
				tSet[t] = true
			}
		}
		if it.Year != nil && *it.Year > 0 {
			ySet[*it.Year] = true
		}
		for _, st := range it.Studios {
			if st.Name != "" {
				sSet[st.Name] = true
			}
		}
	}
	out := &emby.Filters{
		Genres:          sortedKeys(gSet),
		Tags:            sortedKeys(tSet),
		Years:           sortedInt64Desc(ySet),
		Studios:         sortedKeys(sSet),
		OfficialRatings: []string{},
	}
	return out, nil
}

// CountsOf 返回全库数量统计。
func (a *Adapter) CountsOf(_ context.Context, s *emby.Session) (*emby.Counts, error) {
	var counts emby.Counts
	a.withReadIndex(s, func(idx *MediaIndex) {
		var epCount uint64
		for _, ser := range idx.Series {
			for _, sn := range ser.Seasons {
				epCount += uint64(len(sn.Episodes))
			}
		}
		counts = emby.Counts{
			Movie:   uint64(len(idx.Movies)),
			Series:  uint64(len(idx.Series)),
			Episode: epCount,
			BoxSet:  0,
		}
	})
	return &counts, nil
}
