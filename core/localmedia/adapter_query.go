package localmedia

import (
	"context"
	"fmt"
	"sort"
	"strconv"
	"strings"

	"linplayer/core/emby"
	"linplayer/core/media"
)

// Detail 返回电影 / 剧集 / 季 / 分集 / 未识别文件的完整详情。
func (a *Adapter) Detail(_ context.Context, s *emby.Session, itemID string, withChildren bool) (*emby.ItemDetail, error) {
	var result *emby.ItemDetail
	a.withReadIndex(s, func(idx *MediaIndex) {
		result = buildItemDetailLocked(idx, itemID, withChildren)
	})
	if result == nil {
		return nil, fmt.Errorf("localmedia: item not found: %s", itemID)
	}
	return result, nil
}

func buildItemDetailLocked(idx *MediaIndex, itemID string, withChildren bool) *emby.ItemDetail {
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
		return d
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
		if ep, _ := nextUpEpisodeForSeries(idx, ser); ep != nil {
			d.NextUpItemID = ep.ID
			d.NextUpLabel = fmt.Sprintf("S%02dE%02d", ep.SeasonNumber, ep.EpisodeNumber)
			if ews := idx.WatchStates[ep.ID]; ews != nil && ews.ResumeSecs > 0 && !ews.Played {
				d.ResumeItemID = ep.ID
			}
		}
		if withChildren {
			for _, ep := range sortedEpisodesOfSeries(ser) {
				d.Children = append(d.Children, episodeToEmbyItem(idx, ser, ep))
			}
		}
		applyWatchStateToDetail(d, ws)
		return d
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
		return d
	}

	if ser, sn, ep := findEpisodeWithParent(idx, itemID); ep != nil {
		ws := idx.WatchStates[ep.ID]
		sNo := int64(ep.SeasonNumber)
		eNo := int64(ep.EpisodeNumber)
		d := &emby.ItemDetail{
			ID:            ep.ID,
			Name:          ep.Name,
			Type:          "Episode",
			Overview:      ep.Overview,
			Genres:        nonNilSlice(ser.Genres),
			Rating:        floatPtrIfPos(ep.Rating),
			RuntimeSecs:   effectiveEpisodeRuntime(ep),
			HasPrimary:    ep.StillURL != "" || ser.PosterURL != "",
			HasBackdrop:   ser.BackdropURL != "",
			SeriesName:    strPtrIfNonEmpty(ser.Title),
			SeriesID:      strPtrIfNonEmpty(ser.ID),
			SeasonID:      strPtrIfNonEmpty(sn.ID),
			SeasonNo:      &sNo,
			EpisodeNo:     &eNo,
			OriginalTitle: strPtrIfNonEmpty(ser.OriginalTitle),
			Tags:          nonNilSlice(ser.Tags),
			Studios:       toEmbyStudios(ser.Studios),
			Children:      []emby.Item{},
			People:        toEmbyPeople(ser.People),
			PosterURL:     firstNonEmptyStr(ep.StillURL, ser.PosterURL),
			BackdropURL:   ser.BackdropURL,
			TMDBID:        int64PtrIfPos(ser.TMDBID),
			IMDBID:        ser.IMDBID,
		}
		if len(ep.Versions) > 0 {
			d.FileName = strPtrIfNonEmpty(ep.Versions[0].FileName)
		}
		applyWatchStateToDetail(d, ws)
		return d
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
			return d
		}
	}

	return nil
}

// Seasons 返回剧集的季列表（按季号升序）。
func (a *Adapter) Seasons(_ context.Context, s *emby.Session, seriesID string) ([]emby.SeasonInfo, error) {
	out := []emby.SeasonInfo{}
	a.withReadIndex(s, func(idx *MediaIndex) {
		ser, ok := idx.Series[seriesID]
		if !ok {
			return
		}
		nums := make([]int, 0, len(ser.Seasons))
		for n := range ser.Seasons {
			nums = append(nums, n)
		}
		sort.Ints(nums)
		out = make([]emby.SeasonInfo, 0, len(nums))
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
	})
	return out, nil
}

// SeasonEpisodes 返回某季（或某剧）的分集分页列表。
func (a *Adapter) SeasonEpisodes(_ context.Context, s *emby.Session, parentID string, start, limit int) (*emby.Page, error) {
	var items []emby.Item
	a.withReadIndex(s, func(idx *MediaIndex) {
		if ser, sn := findSeasonByID(idx, parentID); sn != nil {
			for _, ep := range sortedEpisodesOfSeason(sn) {
				items = append(items, episodeToEmbyItem(idx, ser, ep))
			}
		} else if ser, ok := idx.Series[parentID]; ok {
			for _, ep := range sortedEpisodesOfSeries(ser) {
				items = append(items, episodeToEmbyItem(idx, ser, ep))
			}
		}
	})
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
	var bindings []FileBinding
	var fallbackRuntime float64
	a.withReadIndex(s, func(idx *MediaIndex) {
		b, rt := bindingsOfItem(idx, itemID)
		bindings = append([]FileBinding(nil), b...)
		fallbackRuntime = rt
	})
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
	out := map[string]string{}
	a.withReadIndex(s, func(idx *MediaIndex) {
		if ser, ok := idx.Series[itemID]; ok {
			out = makeProviderIDs(ser.TMDBID, ser.IMDBID)
			return
		}
		if ser, _ := findSeasonByID(idx, itemID); ser != nil {
			out = makeProviderIDs(ser.TMDBID, ser.IMDBID)
			return
		}
		if ser, _, _ := findEpisodeWithParent(idx, itemID); ser != nil {
			out = makeProviderIDs(ser.TMDBID, ser.IMDBID)
			return
		}
		if m, ok := idx.Movies[itemID]; ok {
			out = makeProviderIDs(m.TMDBID, m.IMDBID)
		}
	})
	return out
}

// ItemForHistory 返回携带标准 ProviderIDs["Tmdb"] / ProviderIDs["Imdb"] 的 emby.Item（SPEC §8.2）。
func (a *Adapter) ItemForHistory(_ context.Context, s *emby.Session, itemID string) (*emby.Item, error) {
	var it emby.Item
	var ok bool
	a.withReadIndex(s, func(idx *MediaIndex) {
		it, ok = itemByID(idx, itemID)
	})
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
	ids := a.Store.SearchIDs(s.Server, query)
	typeFilter := map[string]bool{}
	for _, t := range types {
		typeFilter[strings.ToLower(strings.TrimSpace(t))] = true
	}
	out := make([]emby.Item, 0, len(ids))
	a.withReadIndex(s, func(idx *MediaIndex) {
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
	})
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
	type scored struct {
		overlap int
		item    emby.Item
	}
	var cands []scored
	a.withReadIndex(s, func(idx *MediaIndex) {
		target, ok := itemByID(idx, itemID)
		if !ok || len(target.Genres) == 0 {
			return
		}
		want := map[string]bool{}
		for _, g := range target.Genres {
			want[g] = true
		}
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
	})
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
	var found *PersonCredit
	a.withReadIndex(s, func(idx *MediaIndex) {
		for _, m := range idx.Movies {
			for i := range m.People {
				if m.People[i].ID == personID {
					cp := m.People[i]
					found = &cp
					return
				}
			}
		}
		for _, ser := range idx.Series {
			for i := range ser.People {
				if ser.People[i].ID == personID {
					cp := ser.People[i]
					found = &cp
					return
				}
			}
		}
	})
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
	out := []emby.Item{}
	a.withReadIndex(s, func(idx *MediaIndex) {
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
	})
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}
