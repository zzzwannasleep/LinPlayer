package localmedia

import (
	"context"
	"fmt"
	"math/rand"
	"path"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/config"
	"linplayer/core/emby"
	"linplayer/core/media"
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

func (a *Adapter) indexFor(s *emby.Session) *MediaIndex {
	if s == nil {
		return NewMediaIndex("")
	}
	return a.Store.LoadIndex(s.Server)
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
	idx := a.indexFor(s)
	views := []emby.Item{
		{ID: ViewAll, Name: "全部影视", Type: "CollectionFolder", IsFolder: true, Genres: []string{}, Tags: []string{}, Studios: []emby.Named{}, ProviderIDs: map[string]string{}},
		{ID: ViewMovies, Name: "电影", Type: "CollectionFolder", IsFolder: true, Genres: []string{}, Tags: []string{}, Studios: []emby.Named{}, ProviderIDs: map[string]string{}},
		{ID: ViewTV, Name: "剧集", Type: "CollectionFolder", IsFolder: true, Genres: []string{}, Tags: []string{}, Studios: []emby.Named{}, ProviderIDs: map[string]string{}},
	}
	if len(idx.Unmatched) > 0 {
		views = append(views, emby.Item{
			ID: ViewUnmatched, Name: fmt.Sprintf("未识别 (%d)", len(idx.Unmatched)),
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
	idx := a.indexFor(s)
	type scored struct {
		addedAt int64
		item    emby.Item
	}
	var all []scored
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
	idx := a.indexFor(s)
	type rec struct {
		ts   int64
		item emby.Item
	}
	var list []rec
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
	idx := a.indexFor(s)
	type rec struct {
		ts   int64
		item emby.Item
	}
	var list []rec
	for _, ser := range idx.Series {
		if sws := idx.WatchStates[ser.ID]; sws != nil && sws.HiddenResume {
			continue
		}
		eps := sortedEpisodesOfSeries(ser)
		if len(eps) == 0 {
			continue
		}
		lastPlayedIdx := -1
		var lastTS int64
		for i, ep := range eps {
			ws := idx.WatchStates[ep.ID]
			if ws != nil && (ws.Played || ws.ResumeSecs > 0) {
				ts := ws.LastPlayedAt
				if ts == 0 {
					ts = ws.UpdatedAt
				}
				if ts >= lastTS {
					lastTS = ts
					lastPlayedIdx = i
				}
			}
		}
		if lastPlayedIdx < 0 {
			continue
		}
		// 若当前集未看完，优先返回当前集；否则找下一未看集
		startIdx := lastPlayedIdx
		if ws := idx.WatchStates[eps[lastPlayedIdx].ID]; ws != nil && ws.Played {
			startIdx = lastPlayedIdx + 1
		}
		for i := startIdx; i < len(eps); i++ {
			ws := idx.WatchStates[eps[i].ID]
			if ws == nil || (!ws.Played && !ws.HiddenResume) {
				list = append(list, rec{ts: lastTS, item: episodeToEmbyItem(idx, ser, eps[i])})
				break
			}
		}
	}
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
	idx := a.indexFor(s)
	out := []emby.Item{}
	for itemID, ws := range idx.WatchStates {
		if ws != nil && ws.IsFavorite {
			if it, ok := itemByID(idx, itemID); ok {
				out = append(out, it)
			}
		}
	}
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
	idx := a.indexFor(s)
	var pool []emby.Item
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
	idx := a.indexFor(s)
	pool := make([]emby.Item, 0, len(idx.Movies)+len(idx.Series))
	for _, m := range idx.Movies {
		pool = append(pool, movieToEmbyItem(idx, m))
	}
	for _, ser := range idx.Series {
		pool = append(pool, seriesToEmbyItem(idx, ser))
	}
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
	idx := a.indexFor(s)
	var epCount uint64
	for _, ser := range idx.Series {
		for _, sn := range ser.Seasons {
			epCount += uint64(len(sn.Episodes))
		}
	}
	return &emby.Counts{
		Movie:   uint64(len(idx.Movies)),
		Series:  uint64(len(idx.Series)),
		Episode: epCount,
		BoxSet:  0,
	}, nil
}

// Detail 返回电影 / 剧集 / 季 / 分集 / 未识别文件的完整详情。
func (a *Adapter) Detail(_ context.Context, s *emby.Session, itemID string, withChildren bool) (*emby.ItemDetail, error) {
	idx := a.indexFor(s)

	if m, ok := idx.Movies[itemID]; ok {
		ws := idx.WatchStates[m.ID]
		d := &emby.ItemDetail{
			ID:            m.ID,
			Name:          m.Title,
			Type:          "Movie",
			Overview:      m.Overview,
			Year:          intPtrIfPos(m.Year),
			Genres:        nonNilSlice(m.Genres),
			Rating:        floatPtrIfPos(m.Rating),
			RuntimeSecs:   effectiveMovieRuntime(m),
			HasPrimary:    m.PosterURL != "",
			HasBackdrop:   m.BackdropURL != "",
			Tagline:       strPtrIfNonEmpty(m.Tagline),
			Tags:          nonNilSlice(m.Tags),
			Studios:       toEmbyStudios(m.Studios),
			OriginalTitle: strPtrIfNonEmpty(m.OriginalTitle),
			Children:      []emby.Item{},
			People:        toEmbyPeople(m.People),
			PosterURL:     m.PosterURL,
			BackdropURL:   m.BackdropURL,
			TMDBID:        int64PtrIfPos(m.TMDBID),
			IMDBID:        m.IMDBID,
		}
		if len(m.Versions) > 0 {
			d.FileName = strPtrIfNonEmpty(m.Versions[0].FileName)
		}
		applyWatchStateToDetail(d, ws)
		return d, nil
	}

	if ser, ok := idx.Series[itemID]; ok {
		ws := idx.WatchStates[ser.ID]
		seasonCount := int64(len(ser.Seasons))
		d := &emby.ItemDetail{
			ID:            ser.ID,
			Name:          ser.Title,
			Type:          "Series",
			Overview:      ser.Overview,
			Year:          intPtrIfPos(ser.Year),
			Genres:        nonNilSlice(ser.Genres),
			Rating:        floatPtrIfPos(ser.Rating),
			RuntimeSecs:   ser.RuntimeSecs,
			HasPrimary:    ser.PosterURL != "",
			HasBackdrop:   ser.BackdropURL != "",
			Status:        strPtrIfNonEmpty(ser.Status),
			Tagline:       strPtrIfNonEmpty(ser.Tagline),
			ChildCount:    &seasonCount,
			Tags:          nonNilSlice(ser.Tags),
			Studios:       toEmbyStudios(ser.Studios),
			OriginalTitle: strPtrIfNonEmpty(ser.OriginalTitle),
			Children:      []emby.Item{},
			People:        toEmbyPeople(ser.People),
			PosterURL:     ser.PosterURL,
			BackdropURL:   ser.BackdropURL,
			TMDBID:        int64PtrIfPos(ser.TMDBID),
			IMDBID:        ser.IMDBID,
		}
		if withChildren {
			for _, ep := range sortedEpisodesOfSeries(ser) {
				d.Children = append(d.Children, episodeToEmbyItem(idx, ser, ep))
			}
		}
		applyWatchStateToDetail(d, ws)
		return d, nil
	}

	if ser, sn := findSeasonByID(idx, itemID); sn != nil {
		epCount := int64(len(sn.Episodes))
		sNo := int64(sn.SeasonNumber)
		d := &emby.ItemDetail{
			ID:          sn.ID,
			Name:        sn.Name,
			Type:        "Season",
			Overview:    sn.Overview,
			Genres:      nonNilSlice(ser.Genres),
			HasPrimary:  sn.PosterURL != "",
			HasBackdrop: ser.BackdropURL != "",
			SeriesName:  strPtrIfNonEmpty(ser.Title),
			SeriesID:    strPtrIfNonEmpty(ser.ID),
			SeasonNo:    &sNo,
			ChildCount:  &epCount,
			Tags:        []string{},
			Studios:     toEmbyStudios(ser.Studios),
			Children:    []emby.Item{},
			People:      toEmbyPeople(ser.People),
			PosterURL:   sn.PosterURL,
			BackdropURL: ser.BackdropURL,
			TMDBID:      int64PtrIfPos(ser.TMDBID),
			IMDBID:      ser.IMDBID,
		}
		if withChildren {
			for _, ep := range sortedEpisodesOfSeason(sn) {
				d.Children = append(d.Children, episodeToEmbyItem(idx, ser, ep))
			}
		}
		return d, nil
	}

	if ser, sn, ep := findEpisodeWithParent(idx, itemID); ep != nil {
		ws := idx.WatchStates[ep.ID]
		sNo := int64(ep.SeasonNumber)
		eNo := int64(ep.EpisodeNumber)
		d := &emby.ItemDetail{
			ID:          ep.ID,
			Name:        ep.Name,
			Type:        "Episode",
			Overview:    ep.Overview,
			Genres:      nonNilSlice(ser.Genres),
			Rating:      floatPtrIfPos(ep.Rating),
			RuntimeSecs: effectiveEpisodeRuntime(ep),
			HasPrimary:  ep.StillURL != "" || ser.PosterURL != "",
			HasBackdrop: ser.BackdropURL != "",
			SeriesName:  strPtrIfNonEmpty(ser.Title),
			SeriesID:    strPtrIfNonEmpty(ser.ID),
			SeasonID:    strPtrIfNonEmpty(sn.ID),
			SeasonNo:    &sNo,
			EpisodeNo:   &eNo,
			Tags:        []string{},
			Studios:     toEmbyStudios(ser.Studios),
			Children:    []emby.Item{},
			People:      toEmbyPeople(ser.People),
			PosterURL:   firstNonEmptyStr(ep.StillURL, ser.PosterURL),
			BackdropURL: ser.BackdropURL,
			TMDBID:      int64PtrIfPos(ser.TMDBID),
			IMDBID:      ser.IMDBID,
		}
		if len(ep.Versions) > 0 {
			d.FileName = strPtrIfNonEmpty(ep.Versions[0].FileName)
		}
		applyWatchStateToDetail(d, ws)
		return d, nil
	}

	if strings.HasPrefix(itemID, "unmatched:") {
		fid := strings.TrimPrefix(itemID, "unmatched:")
		if u, ok := idx.Unmatched[fid]; ok {
			ws := idx.WatchStates[itemID]
			d := &emby.ItemDetail{
				ID:          itemID,
				Name:        u.FileName,
				Type:        "Movie",
				RuntimeSecs: effectiveBindingRuntime(u, 0),
				Genres:      []string{},
				Tags:        []string{},
				Studios:     []emby.Named{},
				FileName:    strPtrIfNonEmpty(u.FileName),
				Children:    []emby.Item{},
				People:      []emby.Person{},
			}
			applyWatchStateToDetail(d, ws)
			return d, nil
		}
	}

	return nil, fmt.Errorf("localmedia: item not found: %s", itemID)
}

// Seasons 返回剧集的季列表（按季号升序）。
func (a *Adapter) Seasons(_ context.Context, s *emby.Session, seriesID string) ([]emby.SeasonInfo, error) {
	idx := a.indexFor(s)
	ser, ok := idx.Series[seriesID]
	if !ok {
		return []emby.SeasonInfo{}, nil
	}
	nums := make([]int, 0, len(ser.Seasons))
	for n := range ser.Seasons {
		nums = append(nums, n)
	}
	sort.Ints(nums)
	out := make([]emby.SeasonInfo, 0, len(nums))
	for _, n := range nums {
		sn := ser.Seasons[n]
		unplayed := int64(0)
		for _, ep := range sn.Episodes {
			if ws := idx.WatchStates[ep.ID]; ws == nil || !ws.Played {
				unplayed++
			}
		}
		idxNo := int64(sn.SeasonNumber)
		out = append(out, emby.SeasonInfo{
			ID:         sn.ID,
			Name:       sn.Name,
			IndexNo:    &idxNo,
			ChildCount: int64(len(sn.Episodes)),
			Unplayed:   unplayed,
			HasPrimary: sn.PosterURL != "",
			PosterURL:  sn.PosterURL,
		})
	}
	return out, nil
}

// SeasonEpisodes 返回某季（或某剧）的分集分页列表。
func (a *Adapter) SeasonEpisodes(_ context.Context, s *emby.Session, parentID string, start, limit int) (*emby.Page, error) {
	idx := a.indexFor(s)
	var items []emby.Item
	if ser, sn := findSeasonByID(idx, parentID); sn != nil {
		for _, ep := range sortedEpisodesOfSeason(sn) {
			items = append(items, episodeToEmbyItem(idx, ser, ep))
		}
	} else if ser, ok := idx.Series[parentID]; ok {
		for _, ep := range sortedEpisodesOfSeries(ser) {
			items = append(items, episodeToEmbyItem(idx, ser, ep))
		}
	}
	total := int64(len(items))
	if start < 0 {
		start = 0
	}
	if start > len(items) {
		start = len(items)
	}
	end := len(items)
	if limit > 0 && start+limit < end {
		end = start + limit
	}
	page := items[start:end]
	if page == nil {
		page = []emby.Item{}
	}
	return &emby.Page{Items: page, Total: total}, nil
}

// MediaVersions 返回条目绑定的所有文件版本（含版本正则 Preferred 标记）。
func (a *Adapter) MediaVersions(_ context.Context, s *emby.Session, itemID, versionRegex string) ([]emby.MediaVersion, error) {
	idx := a.indexFor(s)
	bindings, fallbackRuntime := bindingsOfItem(idx, itemID)
	if len(bindings) == 0 {
		return []emby.MediaVersion{}, nil
	}
	out := make([]emby.MediaVersion, 0, len(bindings))
	texts := make([]string, 0, len(bindings))
	for _, b := range bindings {
		mv := bindingToMediaVersion(b, fallbackRuntime)
		out = append(out, mv)
		texts = append(texts, b.FileName+" "+mv.Name)
	}
	if i := media.PickIndex(texts, versionRegex); i >= 0 && i < len(out) {
		out[i].Preferred = true
	}
	return out, nil
}

// SeriesProviders 返回剧集的外部 ID（Tmdb / Imdb），供跨服续播与弹幕/三方同步使用。
func (a *Adapter) SeriesProviders(_ context.Context, s *emby.Session, itemID string) map[string]string {
	idx := a.indexFor(s)
	if ser, ok := idx.Series[itemID]; ok {
		return makeProviderIDs(ser.TMDBID, ser.IMDBID)
	}
	if ser, _ := findSeasonByID(idx, itemID); ser != nil {
		return makeProviderIDs(ser.TMDBID, ser.IMDBID)
	}
	if ser, _, _ := findEpisodeWithParent(idx, itemID); ser != nil {
		return makeProviderIDs(ser.TMDBID, ser.IMDBID)
	}
	if m, ok := idx.Movies[itemID]; ok {
		return makeProviderIDs(m.TMDBID, m.IMDBID)
	}
	return map[string]string{}
}

// ItemForHistory 返回携带标准 ProviderIDs["Tmdb"] / ProviderIDs["Imdb"] 的 emby.Item（SPEC §8.2）。
func (a *Adapter) ItemForHistory(_ context.Context, s *emby.Session, itemID string) (*emby.Item, error) {
	idx := a.indexFor(s)
	it, ok := itemByID(idx, itemID)
	if !ok {
		return nil, fmt.Errorf("localmedia: item not found: %s", itemID)
	}
	return &it, nil
}

// Search 使用内存倒排索引检索媒体库。
func (a *Adapter) Search(_ context.Context, s *emby.Session, query string, types []string, limit int, parentID string) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 30
	}
	idx := a.indexFor(s)
	ids := a.Store.SearchIDs(s.Server, query)
	typeFilter := map[string]bool{}
	for _, t := range types {
		typeFilter[strings.ToLower(strings.TrimSpace(t))] = true
	}
	out := make([]emby.Item, 0, len(ids))
	for _, id := range ids {
		it, ok := itemByID(idx, id)
		if !ok {
			continue
		}
		if len(typeFilter) > 0 && !typeFilter[strings.ToLower(it.Type)] {
			continue
		}
		if parentID == ViewMovies && it.Type != "Movie" {
			continue
		}
		if parentID == ViewTV && it.Type != "Series" {
			continue
		}
		out = append(out, it)
	}
	sort.SliceStable(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

// Similar 基于同类型重叠度推荐本库内相似影视。
func (a *Adapter) Similar(_ context.Context, s *emby.Session, itemID string, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 12
	}
	idx := a.indexFor(s)
	target, ok := itemByID(idx, itemID)
	if !ok || len(target.Genres) == 0 {
		return []emby.Item{}, nil
	}
	want := map[string]bool{}
	for _, g := range target.Genres {
		want[g] = true
	}
	type scored struct {
		overlap int
		item    emby.Item
	}
	var cands []scored
	for _, m := range idx.Movies {
		if m.ID == itemID {
			continue
		}
		if n := genreOverlap(want, m.Genres); n > 0 {
			cands = append(cands, scored{overlap: n, item: movieToEmbyItem(idx, m)})
		}
	}
	for _, ser := range idx.Series {
		if ser.ID == itemID {
			continue
		}
		if n := genreOverlap(want, ser.Genres); n > 0 {
			cands = append(cands, scored{overlap: n, item: seriesToEmbyItem(idx, ser)})
		}
	}
	sort.SliceStable(cands, func(i, j int) bool { return cands[i].overlap > cands[j].overlap })
	if len(cands) > limit {
		cands = cands[:limit]
	}
	out := make([]emby.Item, len(cands))
	for i, c := range cands {
		out[i] = c.item
	}
	return out, nil
}

// Person 返回演职员详情，并复用 emby.EnrichPersonFromTMDB 补齐生平、生卒与头像。
func (a *Adapter) Person(ctx context.Context, s *emby.Session, personID string) (*emby.PersonDetail, error) {
	idx := a.indexFor(s)
	var found *PersonCredit
	for _, m := range idx.Movies {
		for i := range m.People {
			if m.People[i].ID == personID {
				found = &m.People[i]
				break
			}
		}
		if found != nil {
			break
		}
	}
	if found == nil {
		for _, ser := range idx.Series {
			for i := range ser.People {
				if ser.People[i].ID == personID {
					found = &ser.People[i]
					break
				}
			}
			if found != nil {
				break
			}
		}
	}
	pd := &emby.PersonDetail{ID: personID}
	tmdbID := strings.TrimPrefix(personID, "tmdb:person:")
	if found != nil {
		pd.Name = found.Name
		pd.ImageURL = found.ImageURL
		pd.HasPrimary = found.ImageURL != ""
		if found.TMDBID > 0 {
			tmdbID = strconv.FormatInt(found.TMDBID, 10)
			pd.TMDBID = tmdbID
		}
	}
	emby.EnrichPersonFromTMDB(ctx, pd, tmdbID)
	return pd, nil
}

// PersonItems 返回本库中该演职员参演/执导的作品。
func (a *Adapter) PersonItems(_ context.Context, s *emby.Session, personID string, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 30
	}
	idx := a.indexFor(s)
	out := []emby.Item{}
	for _, m := range idx.Movies {
		if hasPerson(m.People, personID) {
			out = append(out, movieToEmbyItem(idx, m))
		}
	}
	for _, ser := range idx.Series {
		if hasPerson(ser.People, personID) {
			out = append(out, seriesToEmbyItem(idx, ser))
		}
	}
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

func (a *Adapter) SetFavorite(_ context.Context, s *emby.Session, itemID string, fav bool) error {
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, itemID)
		ws.IsFavorite = fav
		ws.UpdatedAt = time.Now().Unix()
		return true, nil
	})
}

func (a *Adapter) SetPlayed(_ context.Context, s *emby.Session, itemID string, played bool) error {
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, itemID)
		ws.Played = played
		if played {
			ws.ResumeSecs = 0
		}
		ws.UpdatedAt = time.Now().Unix()
		return true, nil
	})
}

func (a *Adapter) HideResume(_ context.Context, s *emby.Session, itemID, seriesID string, hide bool) error {
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		now := time.Now().Unix()
		if itemID != "" {
			ws := ensureWatchState(idx, itemID)
			ws.HiddenResume = hide
			ws.UpdatedAt = now
		}
		if seriesID != "" {
			ws := ensureWatchState(idx, seriesID)
			ws.HiddenResume = hide
			ws.UpdatedAt = now
		}
		return true, nil
	})
}

func (a *Adapter) Permissions(_ context.Context, _ *emby.Session) (map[string]any, error) {
	return map[string]any{
		"can_delete":   false,
		"can_download": true,
		"is_local":     true,
	}, nil
}

func (a *Adapter) Relogin(_ context.Context, _ *config.Account, _, _ string) (string, error) {
	return "", nil
}

func (a *Adapter) Logout(_ context.Context, _ *emby.Session) error { return nil }

// ResolveStream 委托 MediaFS.ResolvePlay 解析播放地址并自动挂载同目录外挂字幕。
func (a *Adapter) ResolveStream(ctx context.Context, s *emby.Session, itemID, mediaSourceID, versionRegex string) (*emby.PlaybackTarget, error) {
	idx := a.indexFor(s)
	bindings, _ := bindingsOfItem(idx, itemID)
	if len(bindings) == 0 {
		return nil, fmt.Errorf("localmedia: no playable file for item %s", itemID)
	}
	chosen := bindings[0]
	if mediaSourceID != "" {
		for _, b := range bindings {
			if b.FileID == mediaSourceID {
				chosen = b
				break
			}
		}
	} else if versionRegex != "" {
		texts := make([]string, len(bindings))
		for i, b := range bindings {
			texts[i] = b.FileName
		}
		if i := media.PickIndex(texts, versionRegex); i >= 0 && i < len(bindings) {
			chosen = bindings[i]
		}
	}

	fs, err := a.fsFor(s)
	if err != nil {
		return nil, err
	}
	rp, err := fs.ResolvePlay(ctx, s.Server, FileNode{
		ID:      chosen.FileID,
		Name:    chosen.FileName,
		RelPath: chosen.RelPath,
		Size:    chosen.SizeBytes,
		ModTime: chosen.ModTime,
	})
	if err != nil {
		return nil, err
	}

	extSubs := make([]emby.ExternalSub, 0, len(rp.Subtitles)+len(chosen.ExternalSubs))
	for _, sub := range rp.Subtitles {
		title := ""
		if sub.Title != nil {
			title = *sub.Title
		}
		extSubs = append(extSubs, emby.ExternalSub{
			URL:   sub.URL,
			Title: title,
			Lang:  sub.Language,
		})
	}
	if localFS, ok := fs.(*LocalFS); ok {
		for _, subRel := range chosen.ExternalSubs {
			if abs, err := localFS.ResolveLocalPath(s.Server, subRel); err == nil {
				extSubs = append(extSubs, emby.ExternalSub{
					URL:   abs,
					Title: path.Base(subRel),
				})
			}
		}
	}

	isDV := false
	if chosen.Probed != nil && chosen.Probed.VideoRange == "DV" {
		isDV = true
	} else if chosen.ParsedRange != nil && *chosen.ParsedRange == "DV" {
		isDV = true
	}

	return &emby.PlaybackTarget{
		URL:           rp.URL,
		ItemID:        itemID,
		MediaSourceID: chosen.FileID,
		PlaySessionID: fmt.Sprintf("lm-%d", time.Now().UnixNano()),
		PlayMethod:    "DirectStream",
		IsDolbyVision: isDV,
		SourceName:    chosen.FileName,
		ExternalSubs:  extSubs,
		Headers:       rp.HTTPHeaders,
	}, nil
}

func (a *Adapter) ReportStart(_ context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64) error {
	if target == nil || target.ItemID == "" {
		return nil
	}
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, target.ItemID)
		ws.ResumeSecs = posSecs
		ws.HiddenResume = false
		ws.LastPlayedAt = time.Now().Unix()
		ws.UpdatedAt = ws.LastPlayedAt
		return true, nil
	})
}

func (a *Adapter) ReportProgress(_ context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64, _ bool) error {
	if target == nil || target.ItemID == "" {
		return nil
	}
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, target.ItemID)
		ws.ResumeSecs = posSecs
		ws.LastPlayedAt = time.Now().Unix()
		ws.UpdatedAt = ws.LastPlayedAt
		if dur := itemRuntimeSecs(idx, target.ItemID); dur > 0 && posSecs/dur >= 0.90 {
			ws.Played = true
			ws.ResumeSecs = 0
		}
		return true, nil
	})
}

func (a *Adapter) ReportStopped(_ context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64, finished bool) error {
	if target == nil || target.ItemID == "" {
		return nil
	}
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, target.ItemID)
		ws.LastPlayedAt = time.Now().Unix()
		ws.UpdatedAt = ws.LastPlayedAt
		if finished {
			ws.Played = true
			ws.ResumeSecs = 0
		} else {
			ws.ResumeSecs = posSecs
		}
		return true, nil
	})
}

func (a *Adapter) ResolveDownloadURL(ctx context.Context, acc *config.Account, itemID, assetID string) (string, string, error) {
	if acc == nil {
		return "", "", fmt.Errorf("localmedia: nil account")
	}
	sess := &emby.Session{Server: acc.Server, SourceKind: acc.SourceKind()}
	target, err := a.ResolveStream(ctx, sess, itemID, assetID, "")
	if err != nil {
		return "", "", err
	}
	ext := strings.TrimPrefix(strings.ToLower(path.Ext(target.SourceName)), ".")
	return target.URL, ext, nil
}

// ---------------------------------------------------------------------------
// 内部转换与辅助函数
// ---------------------------------------------------------------------------

func ensureWatchState(idx *MediaIndex, itemID string) *WatchState {
	ws, ok := idx.WatchStates[itemID]
	if !ok || ws == nil {
		ws = &WatchState{ItemID: itemID}
		idx.WatchStates[itemID] = ws
	}
	return ws
}

func makeProviderIDs(tmdbID int64, imdbID string) map[string]string {
	m := map[string]string{}
	if tmdbID > 0 {
		m["Tmdb"] = strconv.FormatInt(tmdbID, 10)
	}
	if strings.TrimSpace(imdbID) != "" {
		m["Imdb"] = strings.TrimSpace(imdbID)
	}
	return m
}

func movieToEmbyItem(idx *MediaIndex, m *MovieItem) emby.Item {
	ws := idx.WatchStates[m.ID]
	it := emby.Item{
		ID:          m.ID,
		Name:        m.Title,
		Type:        "Movie",
		HasPrimary:  m.PosterURL != "",
		RuntimeSecs: effectiveMovieRuntime(m),
		Genres:      nonNilSlice(m.Genres),
		Year:        intPtrIfPos(m.Year),
		Rating:      floatPtrIfPos(m.Rating),
		ProviderIDs: makeProviderIDs(m.TMDBID, m.IMDBID),
		Tags:        nonNilSlice(m.Tags),
		Studios:     toEmbyStudios(m.Studios),
		PosterURL:   m.PosterURL,
		BackdropURL: m.BackdropURL,
	}
	if len(m.Versions) > 0 {
		applyBindingMetaToItem(&it, &m.Versions[0])
	}
	if ws != nil {
		it.Played = ws.Played
		it.ResumeSecs = ws.ResumeSecs
	}
	if m.UpdatedAt > 0 {
		s := time.Unix(m.UpdatedAt, 0).UTC().Format(time.RFC3339)
		it.DateUpdated = &s
	}
	return it
}

func seriesToEmbyItem(idx *MediaIndex, ser *SeriesItem) emby.Item {
	ws := idx.WatchStates[ser.ID]
	unplayed := int64(0)
	for _, sn := range ser.Seasons {
		for _, ep := range sn.Episodes {
			if ews := idx.WatchStates[ep.ID]; ews == nil || !ews.Played {
				unplayed++
			}
		}
	}
	it := emby.Item{
		ID:                ser.ID,
		Name:              ser.Title,
		Type:              "Series",
		IsFolder:          true,
		HasPrimary:        ser.PosterURL != "",
		RuntimeSecs:       ser.RuntimeSecs,
		Played:            unplayed == 0 && len(ser.Seasons) > 0,
		UnplayedItemCount: unplayed,
		Genres:            nonNilSlice(ser.Genres),
		Year:              intPtrIfPos(ser.Year),
		Rating:            floatPtrIfPos(ser.Rating),
		ProviderIDs:       makeProviderIDs(ser.TMDBID, ser.IMDBID),
		Tags:              nonNilSlice(ser.Tags),
		Studios:           toEmbyStudios(ser.Studios),
		PosterURL:         ser.PosterURL,
		BackdropURL:       ser.BackdropURL,
	}
	if ws != nil && ws.Played {
		it.Played = true
		it.UnplayedItemCount = 0
	}
	if ser.UpdatedAt > 0 {
		s := time.Unix(ser.UpdatedAt, 0).UTC().Format(time.RFC3339)
		it.DateUpdated = &s
	}
	return it
}

func episodeToEmbyItem(idx *MediaIndex, ser *SeriesItem, ep *EpisodeItem) emby.Item {
	ws := idx.WatchStates[ep.ID]
	sNo := int64(ep.SeasonNumber)
	eNo := int64(ep.EpisodeNumber)
	it := emby.Item{
		ID:          ep.ID,
		Name:        ep.Name,
		Type:        "Episode",
		HasPrimary:  ep.StillURL != "" || ser.PosterURL != "",
		RuntimeSecs: effectiveEpisodeRuntime(ep),
		SeriesName:  strPtrIfNonEmpty(ser.Title),
		SeriesID:    strPtrIfNonEmpty(ser.ID),
		SeasonNo:    &sNo,
		EpisodeNo:   &eNo,
		Genres:      nonNilSlice(ser.Genres),
		Year:        intPtrIfPos(ser.Year),
		Rating:      floatPtrIfPos(ep.Rating),
		ProviderIDs: makeProviderIDs(ser.TMDBID, ser.IMDBID),
		Tags:        []string{},
		Studios:     toEmbyStudios(ser.Studios),
		PosterURL:   firstNonEmptyStr(ep.StillURL, ser.PosterURL),
		BackdropURL: ser.BackdropURL,
	}
	if len(ep.Versions) > 0 {
		applyBindingMetaToItem(&it, &ep.Versions[0])
	}
	if ws != nil {
		it.Played = ws.Played
		it.ResumeSecs = ws.ResumeSecs
	}
	return it
}

func unmatchedToEmbyItem(idx *MediaIndex, u *FileBinding) emby.Item {
	id := UnmatchedItemID(u.FileID)
	ws := idx.WatchStates[id]
	it := emby.Item{
		ID:          id,
		Name:        u.FileName,
		Type:        "Movie",
		RuntimeSecs: effectiveBindingRuntime(u, 0),
		Genres:      []string{},
		Tags:        []string{},
		Studios:     []emby.Named{},
		ProviderIDs: map[string]string{},
	}
	applyBindingMetaToItem(&it, u)
	if ws != nil {
		it.Played = ws.Played
		it.ResumeSecs = ws.ResumeSecs
	}
	return it
}

func applyBindingMetaToItem(it *emby.Item, b *FileBinding) {
	if b == nil {
		return
	}
	if b.SizeBytes > 0 {
		sz := b.SizeBytes
		it.SizeBytes = &sz
	}
	if b.RelPath != "" {
		p := b.RelPath
		it.Path = &p
	}
	if b.Probed != nil {
		if b.Probed.VideoHeight > 0 {
			h := b.Probed.VideoHeight
			it.VideoHeight = &h
		}
		if b.Probed.Bitrate > 0 {
			br := b.Probed.Bitrate
			it.Bitrate = &br
		}
		if b.Probed.VideoRange != "" && b.Probed.VideoRange != "SDR" {
			vr := b.Probed.VideoRange
			it.VideoRange = &vr
		}
		return
	}
	if b.ParsedHeight != nil {
		h := *b.ParsedHeight
		it.VideoHeight = &h
	}
	if b.ParsedRange != nil && *b.ParsedRange != "" && *b.ParsedRange != "SDR" {
		vr := *b.ParsedRange
		it.VideoRange = &vr
	}
}

func bindingToMediaVersion(b FileBinding, fallbackRuntime float64) emby.MediaVersion {
	mv := emby.MediaVersion{
		ID:          b.FileID,
		Name:        b.FileName,
		RuntimeSecs: effectiveBindingRuntime(&b, fallbackRuntime),
		Streams:     []emby.StreamInfo{},
	}
	if b.SizeBytes > 0 {
		sz := b.SizeBytes
		mv.SizeBytes = &sz
	}
	ext := strings.TrimPrefix(strings.ToLower(path.Ext(b.FileName)), ".")
	if ext != "" {
		mv.Container = &ext
	}
	if b.Probed != nil {
		if b.Probed.Container != "" {
			c := b.Probed.Container
			mv.Container = &c
		}
		if b.Probed.Bitrate > 0 {
			br := b.Probed.Bitrate
			mv.Bitrate = &br
		}
		if b.Probed.VideoHeight > 0 || b.Probed.VideoCodec != "" {
			st := emby.StreamInfo{
				Index: 0,
				Type:  "Video",
				Codec: b.Probed.VideoCodec,
			}
			if b.Probed.VideoWidth > 0 {
				w := b.Probed.VideoWidth
				st.Width = &w
			}
			if b.Probed.VideoHeight > 0 {
				h := b.Probed.VideoHeight
				st.Height = &h
			}
			if b.Probed.VideoRange != "" {
				vr := b.Probed.VideoRange
				st.VideoRange = &vr
				st.VideoRangeTyp = &vr
			}
			mv.Streams = append(mv.Streams, st)
		}
		for _, a := range b.Probed.AudioTracks {
			ch := int64(a.Channels)
			mv.Streams = append(mv.Streams, emby.StreamInfo{
				Index:    int64(a.Index),
				Type:     "Audio",
				Codec:    a.Codec,
				Language: strPtrIfNonEmpty(a.Language),
				Title:    strPtrIfNonEmpty(a.Title),
				Channels: &ch,
			})
		}
		for _, sub := range b.Probed.SubTracks {
			mv.Streams = append(mv.Streams, emby.StreamInfo{
				Index:    int64(sub.Index),
				Type:     "Subtitle",
				Codec:    sub.Codec,
				Language: strPtrIfNonEmpty(sub.Language),
				Title:    strPtrIfNonEmpty(sub.Title),
			})
		}
		return mv
	}
	// 未播放前用文件名解析出的初始标签
	if b.ParsedHeight != nil || b.ParsedRange != nil {
		st := emby.StreamInfo{Index: 0, Type: "Video"}
		if b.ParsedHeight != nil {
			h := *b.ParsedHeight
			st.Height = &h
		}
		if b.ParsedRange != nil {
			vr := *b.ParsedRange
			st.VideoRange = &vr
			st.VideoRangeTyp = &vr
		}
		mv.Streams = append(mv.Streams, st)
	}
	return mv
}

func itemByID(idx *MediaIndex, itemID string) (emby.Item, bool) {
	if m, ok := idx.Movies[itemID]; ok {
		return movieToEmbyItem(idx, m), true
	}
	if ser, ok := idx.Series[itemID]; ok {
		return seriesToEmbyItem(idx, ser), true
	}
	if ser, _, ep := findEpisodeWithParent(idx, itemID); ep != nil {
		return episodeToEmbyItem(idx, ser, ep), true
	}
	if strings.HasPrefix(itemID, "unmatched:") {
		fid := strings.TrimPrefix(itemID, "unmatched:")
		if u, ok := idx.Unmatched[fid]; ok {
			return unmatchedToEmbyItem(idx, u), true
		}
	}
	return emby.Item{}, false
}

func bindingsOfItem(idx *MediaIndex, itemID string) ([]FileBinding, float64) {
	if m, ok := idx.Movies[itemID]; ok {
		return m.Versions, m.RuntimeSecs
	}
	if ep := findEpisodeByID(idx, itemID); ep != nil {
		return ep.Versions, ep.RuntimeSecs
	}
	if strings.HasPrefix(itemID, "unmatched:") {
		fid := strings.TrimPrefix(itemID, "unmatched:")
		if u, ok := idx.Unmatched[fid]; ok {
			return []FileBinding{*u}, 0
		}
	}
	return nil, 0
}

func itemRuntimeSecs(idx *MediaIndex, itemID string) float64 {
	if m, ok := idx.Movies[itemID]; ok {
		return effectiveMovieRuntime(m)
	}
	if ep := findEpisodeByID(idx, itemID); ep != nil {
		return effectiveEpisodeRuntime(ep)
	}
	if strings.HasPrefix(itemID, "unmatched:") {
		fid := strings.TrimPrefix(itemID, "unmatched:")
		if u, ok := idx.Unmatched[fid]; ok {
			return effectiveBindingRuntime(u, 0)
		}
	}
	return 0
}

func findSeasonByID(idx *MediaIndex, seasonID string) (*SeriesItem, *SeasonItem) {
	for _, ser := range idx.Series {
		for _, sn := range ser.Seasons {
			if sn.ID == seasonID {
				return ser, sn
			}
		}
	}
	return nil, nil
}

func findEpisodeByID(idx *MediaIndex, epID string) *EpisodeItem {
	_, _, ep := findEpisodeWithParent(idx, epID)
	return ep
}

func findEpisodeWithParent(idx *MediaIndex, epID string) (*SeriesItem, *SeasonItem, *EpisodeItem) {
	for _, ser := range idx.Series {
		for _, sn := range ser.Seasons {
			for _, ep := range sn.Episodes {
				if ep.ID == epID {
					return ser, sn, ep
				}
			}
		}
	}
	return nil, nil, nil
}

func sortedEpisodesOfSeason(sn *SeasonItem) []*EpisodeItem {
	nums := make([]int, 0, len(sn.Episodes))
	for n := range sn.Episodes {
		nums = append(nums, n)
	}
	sort.Ints(nums)
	out := make([]*EpisodeItem, 0, len(nums))
	for _, n := range nums {
		out = append(out, sn.Episodes[n])
	}
	return out
}

func sortedEpisodesOfSeries(ser *SeriesItem) []*EpisodeItem {
	sNums := make([]int, 0, len(ser.Seasons))
	for n := range ser.Seasons {
		sNums = append(sNums, n)
	}
	sort.Ints(sNums)
	var out []*EpisodeItem
	for _, sn := range sNums {
		out = append(out, sortedEpisodesOfSeason(ser.Seasons[sn])...)
	}
	return out
}

func effectiveBindingRuntime(b *FileBinding, fallback float64) float64 {
	if b != nil && b.Probed != nil && b.Probed.DurationSecs > 0 {
		return b.Probed.DurationSecs
	}
	return fallback
}

func effectiveMovieRuntime(m *MovieItem) float64 {
	if len(m.Versions) > 0 {
		return effectiveBindingRuntime(&m.Versions[0], m.RuntimeSecs)
	}
	return m.RuntimeSecs
}

func effectiveEpisodeRuntime(ep *EpisodeItem) float64 {
	if len(ep.Versions) > 0 {
		return effectiveBindingRuntime(&ep.Versions[0], ep.RuntimeSecs)
	}
	return ep.RuntimeSecs
}

func movieAddedAt(m *MovieItem) int64 {
	best := m.AddedAt
	for _, v := range m.Versions {
		if v.AddedAt > best {
			best = v.AddedAt
		}
	}
	return best
}

func seriesAddedAt(ser *SeriesItem) int64 {
	best := ser.AddedAt
	for _, sn := range ser.Seasons {
		for _, ep := range sn.Episodes {
			if ep.AddedAt > best {
				best = ep.AddedAt
			}
		}
	}
	return best
}

func applyWatchStateToDetail(d *emby.ItemDetail, ws *WatchState) {
	if ws == nil {
		return
	}
	d.ResumeSecs = ws.ResumeSecs
	d.Played = ws.Played
	d.IsFavorite = ws.IsFavorite
}

func filterItems(items []emby.Item, q *emby.ItemQuery) []emby.Item {
	if q == nil {
		return items
	}
	out := make([]emby.Item, 0, len(items))
	for _, it := range items {
		if len(q.Genres) > 0 && !containsAnyFold(it.Genres, q.Genres) {
			continue
		}
		if len(q.Tags) > 0 && !containsAnyFold(it.Tags, q.Tags) {
			continue
		}
		if len(q.Studios) > 0 && !studioMatchesName(it.Studios, q.Studios) {
			continue
		}
		if len(q.StudioIds) > 0 && !studioMatchesID(it.Studios, q.StudioIds) {
			continue
		}
		if len(q.Years) > 0 {
			if it.Year == nil || !containsInt64(q.Years, *it.Year) {
				continue
			}
		}
		if q.RatingMin != nil && (it.Rating == nil || *it.Rating < *q.RatingMin) {
			continue
		}
		if q.RatingMax != nil && (it.Rating == nil || *it.Rating > *q.RatingMax) {
			continue
		}
		if q.Played != nil && it.Played != *q.Played {
			continue
		}
		out = append(out, it)
	}
	return out
}

func sortItems(items []emby.Item, q *emby.ItemQuery) {
	sortBy := "DateCreated"
	desc := true
	if q != nil {
		if q.SortBy != nil && strings.TrimSpace(*q.SortBy) != "" {
			sortBy = strings.TrimSpace(*q.SortBy)
		}
		if q.SortOrder != nil && strings.EqualFold(strings.TrimSpace(*q.SortOrder), "Ascending") {
			desc = false
		}
	}
	sort.SliceStable(items, func(i, j int) bool {
		var less bool
		switch strings.ToLower(sortBy) {
		case "sortname", "name":
			less = strings.ToLower(items[i].Name) < strings.ToLower(items[j].Name)
		case "communityrating":
			ri, rj := derefFloat(items[i].Rating), derefFloat(items[j].Rating)
			less = ri < rj
		case "premieredate", "productionyear":
			yi, yj := derefInt64(items[i].Year), derefInt64(items[j].Year)
			less = yi < yj
		default: // DateCreated / DateLastContentAdded
			di, dj := derefStr(items[i].DateUpdated), derefStr(items[j].DateUpdated)
			less = di < dj
		}
		if desc {
			return !less
		}
		return less
	})
}

func toEmbyStudios(in []StudioInfo) []emby.Named {
	out := make([]emby.Named, 0, len(in))
	for _, s := range in {
		out = append(out, emby.Named{ID: s.ID, Name: s.Name})
	}
	return out
}

func toEmbyPeople(in []PersonCredit) []emby.Person {
	out := make([]emby.Person, 0, len(in))
	for _, p := range in {
		out = append(out, emby.Person{
			ID:         p.ID,
			Name:       p.Name,
			Role:       strPtrIfNonEmpty(p.Role),
			Type:       p.Type,
			HasPrimary: p.ImageURL != "",
			ImageURL:   p.ImageURL,
		})
	}
	return out
}

func hasPerson(people []PersonCredit, personID string) bool {
	for _, p := range people {
		if p.ID == personID {
			return true
		}
	}
	return false
}

func genreOverlap(want map[string]bool, genres []string) int {
	n := 0
	for _, g := range genres {
		if want[g] {
			n++
		}
	}
	return n
}

func containsAnyFold(haystack, needles []string) bool {
	for _, n := range needles {
		for _, h := range haystack {
			if strings.EqualFold(h, n) {
				return true
			}
		}
	}
	return false
}

func studioMatchesName(studios []emby.Named, names []string) bool {
	for _, n := range names {
		for _, st := range studios {
			if strings.EqualFold(st.Name, n) {
				return true
			}
		}
	}
	return false
}

func studioMatchesID(studios []emby.Named, ids []string) bool {
	for _, id := range ids {
		for _, st := range studios {
			if st.ID == id {
				return true
			}
		}
	}
	return false
}

func containsInt64(list []int64, v int64) bool {
	for _, x := range list {
		if x == v {
			return true
		}
	}
	return false
}

func sortedKeys(m map[string]bool) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

func sortedInt64Desc(m map[int64]bool) []int64 {
	out := make([]int64, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	sort.Slice(out, func(i, j int) bool { return out[i] > out[j] })
	return out
}

func nonNilSlice(s []string) []string {
	if s == nil {
		return []string{}
	}
	return s
}

func strPtrIfNonEmpty(s string) *string {
	if strings.TrimSpace(s) == "" {
		return nil
	}
	v := s
	return &v
}

func intPtrIfPos(v int) *int64 {
	if v <= 0 {
		return nil
	}
	n := int64(v)
	return &n
}

func int64PtrIfPos(v int64) *int64 {
	if v <= 0 {
		return nil
	}
	n := v
	return &n
}

func floatPtrIfPos(v float64) *float64 {
	if v <= 0 {
		return nil
	}
	f := v
	return &f
}

func firstNonEmptyStr(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return v
		}
	}
	return ""
}

func derefFloat(p *float64) float64 {
	if p == nil {
		return 0
	}
	return *p
}

func derefInt64(p *int64) int64 {
	if p == nil {
		return 0
	}
	return *p
}

func derefStr(p *string) string {
	if p == nil {
		return ""
	}
	return *p
}
