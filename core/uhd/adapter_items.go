package uhd

import (
	"context"
	"fmt"
	"strconv"
	"strings"
	"time"

	"linplayer/core/emby"
)

// ---------------------------------------------------------------- 数据模型映射

func genreStrings(gs []Genre) []string {
	out := make([]string, 0, len(gs))
	for _, g := range gs {
		if strings.TrimSpace(g.Name) != "" {
			out = append(out, g.Name)
		}
	}
	return out
}

func ratingFloat(r int32) *float64 {
	if r <= 0 {
		return nil
	}
	v := float64(r) / 10.0
	return &v
}

func yearPtr(y int64) *int64 {
	if y <= 0 {
		return nil
	}
	v := y
	return &v
}

func (a *Adapter) summaryToEmbyItem(apiBase string, m MediaSummary) emby.Item {
	embyType := "Movie"
	if m.Type == "tv" {
		embyType = "Series"
	}
	a.remember(m.ID, itemMeta{Kind: m.Type})
	poster := ResolveImageURL(apiBase, m.PosterURL)
	backdrop := ResolveImageURL(apiBase, m.FanartURL)
	logo := ResolveImageURL(apiBase, m.LogoURL)
	pids := map[string]string{}
	if m.TMDBID != nil && *m.TMDBID > 0 {
		pids["Tmdb"] = strconv.FormatInt(*m.TMDBID, 10)
	}
	var updated *string
	if m.AssetUpdatedAt != "" {
		s := m.AssetUpdatedAt
		updated = &s
	}
	return emby.Item{
		ID:          m.ID,
		Name:        m.Title,
		Type:        embyType,
		IsFolder:    m.Type == "tv",
		HasPrimary:  poster != "",
		RuntimeSecs: float64(m.Duration),
		ResumeSecs:  float64(m.UserState.PositionMS) / 1000.0,
		Played:      m.UserState.Played,
		Genres:      genreStrings(m.Genres),
		Year:        yearPtr(m.ReleaseYear),
		Rating:      ratingFloat(m.Rating),
		ProviderIDs: pids,
		DateUpdated: updated,
		PosterURL:   poster,
		BackdropURL: backdrop,
		LogoURL:     logo,
	}
}

func (a *Adapter) playbackItemToEmby(apiBase string, p PlaybackItem) emby.Item {
	if p.ItemType == "episode" {
		a.remember(p.ItemID, itemMeta{
			Kind:       "episode",
			SeriesID:   p.MediaID,
			SeriesName: p.SeriesTitle,
			SeasonID:   p.SeasonID,
			SeasonNo:   derefInt64(p.SeasonNumber),
		})
		a.remember(p.MediaID, itemMeta{Kind: "tv"})
		if p.SeasonID != "" {
			a.remember(p.SeasonID, itemMeta{
				Kind:       "season",
				SeriesID:   p.MediaID,
				SeriesName: p.SeriesTitle,
				SeasonNo:   derefInt64(p.SeasonNumber),
			})
		}
		img := ResolveImageURL(apiBase, firstNonEmpty(p.ThumbURL, p.FanartURL, p.PosterURL))
		var sName, sID *string
		if p.SeriesTitle != "" {
			v := p.SeriesTitle
			sName = &v
		}
		if p.MediaID != "" {
			v := p.MediaID
			sID = &v
		}
		name := p.Title
		if name == "" && p.EpisodeNumber != nil {
			name = fmt.Sprintf("第 %d 集", *p.EpisodeNumber)
		}
		return emby.Item{
			ID:          p.ItemID,
			Name:        name,
			Type:        "Episode",
			HasPrimary:  img != "",
			RuntimeSecs: float64(p.Duration),
			ResumeSecs:  float64(p.PositionMS) / 1000.0,
			SeriesName:  sName,
			SeriesID:    sID,
			SeasonNo:    p.SeasonNumber,
			EpisodeNo:   p.EpisodeNumber,
			PosterURL:   img,
			BackdropURL: ResolveImageURL(apiBase, p.FanartURL),
		}
	}
	a.remember(p.ItemID, itemMeta{Kind: "movie"})
	img := ResolveImageURL(apiBase, firstNonEmpty(p.FanartURL, p.PosterURL))
	return emby.Item{
		ID:          p.ItemID,
		Name:        p.Title,
		Type:        "Movie",
		HasPrimary:  img != "",
		RuntimeSecs: float64(p.Duration),
		ResumeSecs:  float64(p.PositionMS) / 1000.0,
		PosterURL:   img,
		BackdropURL: ResolveImageURL(apiBase, p.FanartURL),
	}
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return v
		}
	}
	return ""
}

func derefInt64(p *int64) int64 {
	if p == nil {
		return 0
	}
	return *p
}

func strPtr(s string) *string {
	if strings.TrimSpace(s) == "" {
		return nil
	}
	v := s
	return &v
}

func parseFrameRate(raw string) *float64 {
	s := strings.TrimSpace(raw)
	if s == "" {
		return nil
	}
	if num, den, ok := strings.Cut(s, "/"); ok {
		a, e1 := strconv.ParseFloat(strings.TrimSpace(num), 64)
		b, e2 := strconv.ParseFloat(strings.TrimSpace(den), 64)
		if e1 == nil && e2 == nil && b > 0 {
			v := a / b
			return &v
		}
		return nil
	}
	if v, err := strconv.ParseFloat(s, 64); err == nil && v > 0 {
		return &v
	}
	return nil
}

func videoRangeTypeOf(v VideoAsset) *string {
	if v.DolbyVision != nil {
		if v.DolbyVision.Profile != nil {
			s := fmt.Sprintf("DOVI (Profile %d)", *v.DolbyVision.Profile)
			return &s
		}
		s := "DOVI"
		return &s
	}
	ct := strings.ToLower(v.ColorTransfer)
	switch {
	case strings.Contains(ct, "arib-std-b67"), strings.Contains(ct, "hlg"):
		s := "HLG"
		return &s
	case strings.Contains(ct, "smpte2084"), strings.Contains(ct, "pq"):
		s := "HDR10"
		return &s
	case strings.EqualFold(v.VideoRange, "HDR"):
		s := "HDR"
		return &s
	}
	return nil
}

// ---------------------------------------------------------------- emby.Provider 实现

func (a *Adapter) Views(ctx context.Context, s *emby.Session) ([]emby.Item, error) {
	cols, err := a.client.Collections(ctx, s.Server, s.Token, a.modeOf(s))
	if err != nil {
		return nil, err
	}
	out := make([]emby.Item, 0, len(cols))
	for _, c := range cols {
		poster := ResolveImageURL(s.Server, c.PosterURL)
		out = append(out, emby.Item{
			ID:         c.ID,
			Name:       c.Name,
			Type:       "CollectionFolder",
			IsFolder:   true,
			HasPrimary: poster != "",
			PosterURL:  poster,
		})
	}
	return out, nil
}

func (a *Adapter) Latest(ctx context.Context, s *emby.Session, parentID string, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 16
	}
	if parentID == "" {
		hot, err := a.client.Hot(ctx, s.Server, s.Token, a.modeOf(s), "", limit)
		if err != nil {
			return nil, err
		}
		out := make([]emby.Item, 0, len(hot))
		for _, m := range hot {
			out = append(out, a.summaryToEmbyItem(s.Server, m))
		}
		return out, nil
	}
	res, err := a.client.CollectionItems(ctx, s.Server, s.Token, parentID, "", "asset_updated_at", "desc", limit, "")
	if err != nil {
		return nil, err
	}
	out := make([]emby.Item, 0, len(res.Items))
	for _, m := range res.Items {
		out = append(out, a.summaryToEmbyItem(s.Server, m))
	}
	return out, nil
}

func (a *Adapter) invalidateStatesCache() {
	a.statesMu.Lock()
	a.statesData = nil
	a.statesKey = ""
	a.statesLimit = 0
	a.statesMu.Unlock()
}

func (a *Adapter) playbackStatesCached(ctx context.Context, s *emby.Session, limit int) (*PlaybackStatesData, error) {
	a.ensureClockClient()
	if limit < 16 {
		limit = 16
	}
	key := s.Server + "|" + s.Token
	a.statesMu.Lock()
	if a.statesData != nil && a.statesKey == key && a.statesLimit >= limit && time.Since(a.statesAt) < 4*time.Second {
		cached := a.statesData
		a.statesMu.Unlock()
		return cached, nil
	}
	a.statesMu.Unlock()

	st, err := a.client.PlaybackStates(ctx, s.Server, s.Token, limit)
	if err != nil {
		return nil, err
	}
	a.statesMu.Lock()
	a.statesKey = key
	a.statesLimit = limit
	a.statesAt = time.Now()
	a.statesData = st
	a.statesMu.Unlock()
	return st, nil
}

func (a *Adapter) unhideIfPlayedAfterHidden(s *emby.Session, p PlaybackItem) {
	if p.LastPlayedAt == nil || strings.TrimSpace(*p.LastPlayedAt) == "" {
		return
	}
	hiddenAt, ok := emby.HiddenResumeAt(s, p.ItemID, p.MediaID)
	if !ok {
		return
	}
	raw := strings.TrimSpace(*p.LastPlayedAt)
	ts, err := time.Parse(time.RFC3339Nano, raw)
	if err != nil {
		ts, err = time.Parse(time.RFC3339, raw)
	}
	if err != nil {
		return
	}
	// 用 HTTP Date 估算的时钟偏移（serverUnix - clientUnix）将服务端 LastPlayedAt 换算到本机时间轴。
	adjustedUnix := ts.Unix() - a.clockOffsetFor(s.Server)
	if adjustedUnix > hiddenAt+5 {
		emby.UnhideResumeOnPlay(s, p.ItemID, p.MediaID)
	}
}

func (a *Adapter) Resume(ctx context.Context, s *emby.Session, limit int) ([]emby.Item, error) {
	st, err := a.playbackStatesCached(ctx, s, limit)
	if err != nil {
		return nil, err
	}
	out := make([]emby.Item, 0, len(st.Resume))
	for _, p := range st.Resume {
		a.unhideIfPlayedAfterHidden(s, p)
		out = append(out, a.playbackItemToEmby(s.Server, p))
	}
	return out, nil
}

func (a *Adapter) NextUp(ctx context.Context, s *emby.Session, limit int) ([]emby.Item, error) {
	st, err := a.playbackStatesCached(ctx, s, limit)
	if err != nil {
		return nil, err
	}
	out := make([]emby.Item, 0, len(st.NextUp))
	for _, p := range st.NextUp {
		a.unhideIfPlayedAfterHidden(s, p)
		out = append(out, a.playbackItemToEmby(s.Server, p))
	}
	return out, nil
}

func (a *Adapter) Favorites(ctx context.Context, s *emby.Session) ([]emby.Item, error) {
	var out []emby.Item
	for _, typ := range []string{"movie", "tv"} {
		cursor := ""
		for page := 0; page < 5; page++ {
			res, err := a.client.FavoritesMedia(ctx, s.Server, s.Token, typ, 100, cursor)
			if err != nil {
				if len(out) > 0 {
					return out, nil
				}
				return nil, err
			}
			for _, m := range res.Items {
				out = append(out, a.summaryToEmbyItem(s.Server, m))
			}
			if res.NextCursor == nil || *res.NextCursor == "" {
				break
			}
			cursor = *res.NextCursor
		}
	}
	return out, nil
}

func (a *Adapter) Collections(ctx context.Context, s *emby.Session) ([]emby.Item, error) {
	return []emby.Item{}, nil
}

func (a *Adapter) Collection(ctx context.Context, s *emby.Session, boxsetID string) (*emby.CollectionItems, error) {
	res, err := a.client.CollectionItems(ctx, s.Server, s.Token, boxsetID, "", "release_date", "desc", 100, "")
	if err != nil {
		return nil, err
	}
	out := &emby.CollectionItems{Movies: []emby.Item{}, Series: []emby.Item{}, Others: []emby.Item{}}
	for _, m := range res.Items {
		it := a.summaryToEmbyItem(s.Server, m)
		if m.Type == "tv" {
			out.Series = append(out.Series, it)
		} else {
			out.Movies = append(out.Movies, it)
		}
	}
	return out, nil
}

func mapSortToUHD(sortBy, sortOrder string) (string, string) {
	switch sortBy {
	case "DateCreated", "DateLastContentAdded", "asset_updated_at":
		return "asset_updated_at", defaultOrder(sortOrder, "desc")
	case "PremiereDate", "ProductionYear", "release_date":
		return "release_date", defaultOrder(sortOrder, "desc")
	case "CommunityRating", "rating":
		return "rating", defaultOrder(sortOrder, "desc")
	case "SortName", "Name", "title":
		return "title", defaultOrder(sortOrder, "asc")
	case "hot":
		return "hot", defaultOrder(sortOrder, "desc")
	default:
		return "release_date", defaultOrder(sortOrder, "desc")
	}
}

func defaultOrder(in, def string) string {
	switch strings.ToLower(strings.TrimSpace(in)) {
	case "asc", "ascending":
		return "asc"
	case "desc", "descending":
		return "desc"
	default:
		return def
	}
}

func (a *Adapter) Items(ctx context.Context, s *emby.Session, parentID string, q *emby.ItemQuery) (*emby.Page, error) {
	if parentID == "" {
		cols, err := a.client.Collections(ctx, s.Server, s.Token, a.modeOf(s))
		if err != nil || len(cols) == 0 {
			return &emby.Page{Items: []emby.Item{}, Total: 0}, err
		}
		parentID = cols[0].ID
	}
	limit := 40
	startIdx := 0
	sortBy := "release_date"
	sortOrder := "desc"
	if q != nil {
		if q.Limit != nil && *q.Limit > 0 {
			limit = *q.Limit
		}
		if q.StartIndex != nil && *q.StartIndex > 0 {
			startIdx = *q.StartIndex
		}
		sb, so := "", ""
		if q.SortBy != nil {
			sb = *q.SortBy
		}
		if q.SortOrder != nil {
			so = *q.SortOrder
		}
		sortBy, sortOrder = mapSortToUHD(sb, so)
	}

	qKey := fmt.Sprintf("%s|%s|%s|%s|%d", s.Server, parentID, sortBy, sortOrder, limit)
	cursor := ""
	if startIdx > 0 {
		a.cursorMu.Lock()
		if tab, ok := a.cursors[qKey]; ok {
			cursor = tab[startIdx]
		}
		a.cursorMu.Unlock()
		if cursor == "" {
			return &emby.Page{Items: []emby.Item{}, Total: int64(startIdx)}, nil
		}
	}

	res, err := a.client.CollectionItems(ctx, s.Server, s.Token, parentID, "", sortBy, sortOrder, limit, cursor)
	if err != nil {
		return nil, err
	}
	items := make([]emby.Item, 0, len(res.Items))
	for _, m := range res.Items {
		it := a.summaryToEmbyItem(s.Server, m)
		// 本地辅助过滤（类型/年份/评分/已看状态）
		if q != nil && !matchLocalQuery(it, q) {
			continue
		}
		items = append(items, it)
	}

	nextStart := startIdx + len(res.Items)
	total := int64(nextStart)
	a.cursorMu.Lock()
	if startIdx == 0 {
		a.cursors[qKey] = map[int]string{}
	}
	if a.cursors[qKey] == nil {
		a.cursors[qKey] = map[int]string{}
	}
	if res.NextCursor != nil && *res.NextCursor != "" {
		a.cursors[qKey][nextStart] = *res.NextCursor
		total = int64(nextStart + limit) // 通知分页器还有下一页
	}
	a.cursorMu.Unlock()

	return &emby.Page{Items: items, Total: total}, nil
}

func matchLocalQuery(it emby.Item, q *emby.ItemQuery) bool {
	if q.Played != nil && it.Played != *q.Played {
		return false
	}
	if q.RatingMin != nil && (it.Rating == nil || *it.Rating < *q.RatingMin) {
		return false
	}
	if len(q.Years) > 0 {
		if it.Year == nil {
			return false
		}
		ok := false
		for _, y := range q.Years {
			if *it.Year == y {
				ok = true
				break
			}
		}
		if !ok {
			return false
		}
	}
	if len(q.Genres) > 0 {
		ok := false
		for _, want := range q.Genres {
			for _, got := range it.Genres {
				if strings.EqualFold(want, got) {
					ok = true
					break
				}
			}
		}
		if !ok {
			return false
		}
	}
	return true
}

func (a *Adapter) RandomPicks(ctx context.Context, s *emby.Session, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 8
	}
	hot, err := a.client.Hot(ctx, s.Server, s.Token, a.modeOf(s), "", limit)
	if err != nil {
		return nil, err
	}
	out := make([]emby.Item, 0, len(hot))
	for _, m := range hot {
		out = append(out, a.summaryToEmbyItem(s.Server, m))
	}
	return out, nil
}

func (a *Adapter) FiltersOf(ctx context.Context, s *emby.Session, parentID string) (*emby.Filters, error) {
	a.genreMu.RLock()
	cached, ok := a.genreNames[s.Server]
	a.genreMu.RUnlock()
	if !ok {
		gs, err := a.client.Genres(ctx, s.Server, s.Token)
		if err == nil {
			cached = genreStrings(gs)
			a.genreMu.Lock()
			a.genreNames[s.Server] = cached
			a.genreMu.Unlock()
		}
	}
	if cached == nil {
		cached = []string{}
	}
	return &emby.Filters{
		Genres:          cached,
		Tags:            []string{},
		Years:           []int64{},
		Studios:         []string{},
		OfficialRatings: []string{},
	}, nil
}

func (a *Adapter) CountsOf(ctx context.Context, s *emby.Session) (*emby.Counts, error) {
	cols, err := a.client.Collections(ctx, s.Server, s.Token, a.modeOf(s))
	if err != nil {
		return nil, err
	}
	out := &emby.Counts{}
	for _, c := range cols {
		if c.MediaType == "tv" {
			out.Series += uint64(c.ItemCount)
		} else {
			out.Movie += uint64(c.ItemCount)
		}
	}
	return out, nil
}
