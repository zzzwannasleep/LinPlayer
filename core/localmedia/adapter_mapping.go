package localmedia

import (
	"path"
	"sort"
	"strconv"
	"strings"
	"time"

	"linplayer/core/emby"
)

// ---------------------------------------------------------------------------
// 内部转换与辅助函数
// ---------------------------------------------------------------------------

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
	var bestBinding *FileBinding
	for _, sn := range ser.Seasons {
		for _, ep := range sn.Episodes {
			if ews := idx.WatchStates[ep.ID]; ews == nil || !ews.Played {
				unplayed++
			}
			if len(ep.Versions) > 0 {
				cand := &ep.Versions[0]
				if bestBinding == nil || bindingHeight(*cand) > bindingHeight(*bestBinding) {
					bestBinding = cand
				}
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
	if bestBinding != nil {
		applyBindingMetaToItem(&it, bestBinding)
		if dir := path.Dir(bestBinding.RelPath); dir != "" && dir != "." {
			it.Path = &dir
		}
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

func nextUpEpisodeForSeries(idx *MediaIndex, ser *SeriesItem) (*EpisodeItem, int64) {
	eps := sortedEpisodesOfSeries(ser)
	if len(eps) == 0 {
		return nil, 0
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
		return nil, 0
	}
	startIdx := lastPlayedIdx
	if ws := idx.WatchStates[eps[lastPlayedIdx].ID]; ws != nil && ws.Played {
		startIdx = lastPlayedIdx + 1
	}
	for i := startIdx; i < len(eps); i++ {
		ws := idx.WatchStates[eps[i].ID]
		if ws == nil || (!ws.Played && !ws.HiddenResume) {
			return eps[i], lastTS
		}
	}
	return nil, 0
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
	// 未播放前用文件名解析出的初始标签（分辨率 / HDR / 编码）
	if b.ParsedHeight != nil || b.ParsedRange != nil || b.ParsedCodec != nil {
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
		if b.ParsedCodec != nil {
			st.Codec = *b.ParsedCodec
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
