package uhd

import (
	"context"
	"fmt"
	"strconv"
	"strings"
	"sync"

	"linplayer/core/emby"
)

func (a *Adapter) resolveKind(ctx context.Context, s *emby.Session, itemID string) string {
	if m, ok := a.lookup(itemID); ok && m.Kind != "" {
		return m.Kind
	}
	if _, err := a.client.MovieDetail(ctx, s.Server, s.Token, itemID); err == nil {
		a.remember(itemID, itemMeta{Kind: "movie"})
		return "movie"
	}
	if _, err := a.client.TVDetail(ctx, s.Server, s.Token, itemID); err == nil {
		a.remember(itemID, itemMeta{Kind: "tv"})
		return "tv"
	}
	if ep, err := a.client.EpisodeDetail(ctx, s.Server, s.Token, itemID); err == nil {
		a.remember(itemID, itemMeta{
			Kind:       "episode",
			SeriesID:   ep.Series.ID,
			SeriesName: ep.Series.Title,
			SeasonID:   ep.Season.ID,
			SeasonNo:   ep.Season.SeasonNumber,
		})
		return "episode"
	}
	return "movie"
}

func (a *Adapter) fetchCredits(ctx context.Context, s *emby.Session, mediaID string) []emby.Person {
	cp, err := a.client.Credits(ctx, s.Server, s.Token, mediaID, "", 40, "")
	if err != nil || cp == nil {
		return []emby.Person{}
	}
	out := make([]emby.Person, 0, len(cp.Items))
	for _, c := range cp.Items {
		typ := "Actor"
		if strings.EqualFold(c.Role, "director") {
			typ = "Director"
		}
		a.remember(c.PersonID, itemMeta{Kind: "person"})
		img := ResolveImageURL(s.Server, c.ImageURL)
		out = append(out, emby.Person{
			ID:         c.PersonID,
			Name:       c.Name,
			Role:       strPtr(c.Character),
			Type:       typ,
			HasPrimary: img != "",
			ImageURL:   img,
		})
	}
	return out
}

func (a *Adapter) Detail(ctx context.Context, s *emby.Session, itemID string, withChildren bool) (*emby.ItemDetail, error) {
	kind := a.resolveKind(ctx, s, itemID)
	switch kind {
	case "episode":
		ed, err := a.client.EpisodeDetail(ctx, s.Server, s.Token, itemID)
		if err != nil {
			return nil, err
		}
		a.remember(ed.Episode.ID, itemMeta{
			Kind:       "episode",
			SeriesID:   ed.Series.ID,
			SeriesName: ed.Series.Title,
			SeasonID:   ed.Season.ID,
			SeasonNo:   ed.Season.SeasonNumber,
		})
		a.remember(ed.Series.ID, itemMeta{Kind: "tv"})
		a.remember(ed.Season.ID, itemMeta{
			Kind:       "season",
			SeriesID:   ed.Series.ID,
			SeriesName: ed.Series.Title,
			SeasonNo:   ed.Season.SeasonNumber,
		})
		epNo := ed.Episode.EpisodeNumber
		sNo := ed.Season.SeasonNumber
		poster := ResolveImageURL(s.Server, firstNonEmpty(ed.Episode.ThumbURL, ed.Series.PosterURL))
		backdrop := ResolveImageURL(s.Server, ed.Series.FanartURL)
		logo := ResolveImageURL(s.Server, ed.Series.LogoURL)
		return &emby.ItemDetail{
			ID:          ed.Episode.ID,
			Name:        firstNonEmpty(ed.Episode.Title, fmt.Sprintf("第 %d 集", epNo)),
			Type:        "Episode",
			Overview:    ed.Episode.Description,
			Year:        yearPtr(ed.Series.ReleaseYear),
			Genres:      genreStrings(ed.Series.Genres),
			Rating:      ratingFloat(ed.Series.Rating),
			RuntimeSecs: float64(ed.Episode.Duration),
			ResumeSecs:  float64(ed.Episode.UserState.PositionMS) / 1000.0,
			HasPrimary:  poster != "",
			HasBackdrop: backdrop != "",
			IsFavorite:  ed.Series.UserState.Favorite,
			Played:      ed.Episode.UserState.Played,
			SeriesName:  strPtr(ed.Series.Title),
			SeriesID:    strPtr(ed.Series.ID),
			SeasonID:    strPtr(ed.Season.ID),
			SeasonNo:    &sNo,
			EpisodeNo:   &epNo,
			People:      a.fetchCredits(ctx, s, ed.Series.ID),
			PosterURL:   poster,
			BackdropURL: backdrop,
			LogoURL:     logo,
			TMDBID:      ed.Series.TMDBID,
			IMDBID:      strings.TrimSpace(ed.Series.IMDBID),
		}, nil

	case "tv":
		tv, err := a.client.TVDetail(ctx, s.Server, s.Token, itemID)
		if err != nil {
			return nil, err
		}
		a.remember(tv.ID, itemMeta{Kind: "tv"})
		poster := ResolveImageURL(s.Server, tv.PosterURL)
		backdrop := ResolveImageURL(s.Server, tv.FanartURL)
		logo := ResolveImageURL(s.Server, tv.LogoURL)
		var childCount *int64
		if tv.TotalSeasons > 0 {
			n := tv.TotalSeasons
			childCount = &n
		}

		var (
			people   []emby.Person
			pbState  *TVPlaybackState
			children []emby.Item
			wg       sync.WaitGroup
		)
		wg.Add(2)
		go func() {
			defer wg.Done()
			people = a.fetchCredits(ctx, s, tv.ID)
		}()
		go func() {
			defer wg.Done()
			pbState, _ = a.client.TVPlaybackState(ctx, s.Server, s.Token, tv.ID)
		}()
		if withChildren {
			wg.Add(1)
			go func() {
				defer wg.Done()
				if seasons, serr := a.client.TVSeasons(ctx, s.Server, s.Token, tv.ID); serr == nil {
					for _, sc := range seasons {
						a.remember(sc.ID, itemMeta{
							Kind:       "season",
							SeriesID:   tv.ID,
							SeriesName: tv.Title,
							SeasonNo:   sc.SeasonNumber,
						})
						if pg, eerr := a.SeasonEpisodes(ctx, s, sc.ID, 0, 200); eerr == nil && pg != nil {
							children = append(children, pg.Items...)
						}
					}
				}
			}()
		}
		wg.Wait()

		det := &emby.ItemDetail{
			ID:            tv.ID,
			Name:          tv.Title,
			Type:          "Series",
			Overview:      tv.Description,
			Year:          yearPtr(tv.ReleaseYear),
			Genres:        genreStrings(tv.Genres),
			Rating:        ratingFloat(tv.Rating),
			RuntimeSecs:   float64(tv.Duration),
			ResumeSecs:    float64(tv.UserState.PositionMS) / 1000.0,
			HasPrimary:    poster != "",
			HasBackdrop:   backdrop != "",
			IsFavorite:    tv.UserState.Favorite,
			Played:        tv.UserState.Played,
			Status:        strPtr(tv.Status),
			Tagline:       strPtr(tv.Tagline),
			ChildCount:    childCount,
			OriginalTitle: strPtr(tv.OriginTitle),
			Children:      children,
			People:        people,
			PosterURL:     poster,
			BackdropURL:   backdrop,
			LogoURL:       logo,
			TMDBID:        tv.TMDBID,
			IMDBID:        strings.TrimSpace(tv.IMDBID),
		}
		if pbState != nil {
			if pbState.Resume != nil {
				det.ResumeItemID = pbState.Resume.EpisodeID
				det.NextUpLabel = fmt.Sprintf("继续播放 · S%dE%d", pbState.Resume.SeasonNumber, pbState.Resume.EpisodeNumber)
				a.remember(pbState.Resume.EpisodeID, itemMeta{
					Kind:       "episode",
					SeriesID:   tv.ID,
					SeriesName: tv.Title,
					SeasonID:   pbState.Resume.SeasonID,
					SeasonNo:   pbState.Resume.SeasonNumber,
				})
			} else if pbState.NextUp != nil {
				det.NextUpItemID = pbState.NextUp.EpisodeID
				det.NextUpLabel = fmt.Sprintf("播放 · S%dE%d", pbState.NextUp.SeasonNumber, pbState.NextUp.EpisodeNumber)
				a.remember(pbState.NextUp.EpisodeID, itemMeta{
					Kind:       "episode",
					SeriesID:   tv.ID,
					SeriesName: tv.Title,
					SeasonID:   pbState.NextUp.SeasonID,
					SeasonNo:   pbState.NextUp.SeasonNumber,
				})
			}
		}
		return det, nil

	default:
		mv, err := a.client.MovieDetail(ctx, s.Server, s.Token, itemID)
		if err != nil {
			return nil, err
		}
		a.remember(mv.ID, itemMeta{Kind: "movie"})
		poster := ResolveImageURL(s.Server, mv.PosterURL)
		backdrop := ResolveImageURL(s.Server, mv.FanartURL)
		logo := ResolveImageURL(s.Server, mv.LogoURL)
		return &emby.ItemDetail{
			ID:            mv.ID,
			Name:          mv.Title,
			Type:          "Movie",
			Overview:      mv.Description,
			Year:          yearPtr(mv.ReleaseYear),
			Genres:        genreStrings(mv.Genres),
			Rating:        ratingFloat(mv.Rating),
			RuntimeSecs:   float64(mv.Duration),
			ResumeSecs:    float64(mv.UserState.PositionMS) / 1000.0,
			HasPrimary:    poster != "",
			HasBackdrop:   backdrop != "",
			IsFavorite:    mv.UserState.Favorite,
			Played:        mv.UserState.Played,
			Status:        strPtr(mv.Status),
			Tagline:       strPtr(mv.Tagline),
			OriginalTitle: strPtr(mv.OriginTitle),
			Children:      []emby.Item{},
			People:        a.fetchCredits(ctx, s, mv.ID),
			PosterURL:     poster,
			BackdropURL:   backdrop,
			LogoURL:       logo,
			TMDBID:        mv.TMDBID,
			IMDBID:        strings.TrimSpace(mv.IMDBID),
		}, nil
	}
}

func (a *Adapter) Seasons(ctx context.Context, s *emby.Session, seriesID string) ([]emby.SeasonInfo, error) {
	seasons, err := a.client.TVSeasons(ctx, s.Server, s.Token, seriesID)
	if err != nil {
		return nil, err
	}
	out := make([]emby.SeasonInfo, 0, len(seasons))
	for _, sc := range seasons {
		a.remember(sc.ID, itemMeta{
			Kind:     "season",
			SeriesID: seriesID,
			SeasonNo: sc.SeasonNumber,
		})
		name := sc.Title
		if name == "" {
			if sc.SeasonNumber == 0 {
				name = "特别篇"
			} else {
				name = fmt.Sprintf("第 %d 季", sc.SeasonNumber)
			}
		}
		idx := sc.SeasonNumber
		poster := ResolveImageURL(s.Server, sc.PosterURL)
		out = append(out, emby.SeasonInfo{
			ID:         sc.ID,
			Name:       name,
			IndexNo:    &idx,
			ChildCount: sc.TotalEpisodes,
			HasPrimary: poster != "",
			PosterURL:  poster,
		})
	}
	return out, nil
}

func (a *Adapter) SeasonEpisodes(ctx context.Context, s *emby.Session, parentID string, start, limit int) (*emby.Page, error) {
	if limit <= 0 {
		limit = 50
	}
	meta, ok := a.lookup(parentID)
	// 若传入的是 SeriesID（整剧拉集，如 download.enqueueSeason），展开全部季的分集
	if !ok || meta.Kind == "tv" {
		seasons, err := a.client.TVSeasons(ctx, s.Server, s.Token, parentID)
		if err == nil && len(seasons) > 0 {
			var all []emby.Item
			for _, sc := range seasons {
				a.remember(sc.ID, itemMeta{Kind: "season", SeriesID: parentID, SeasonNo: sc.SeasonNumber})
				pg, err2 := a.fetchSeasonAllEpisodes(ctx, s, parentID, sc.ID, sc.SeasonNumber, "")
				if err2 == nil {
					all = append(all, pg...)
				}
			}
			total := int64(len(all))
			if start >= len(all) {
				return &emby.Page{Items: []emby.Item{}, Total: total}, nil
			}
			end := start + limit
			if end > len(all) {
				end = len(all)
			}
			return &emby.Page{Items: all[start:end], Total: total}, nil
		}
	}

	tvID := meta.SeriesID
	if tvID == "" {
		return nil, fmt.Errorf("未找到季 %s 所属剧集", parentID)
	}
	pageSize := limit
	if pageSize > 100 {
		pageSize = 100
	}
	pageNo := (start / pageSize) + 1
	epPage, err := a.client.SeasonEpisodes(ctx, s.Server, s.Token, tvID, parentID, pageNo, pageSize)
	if err != nil {
		return nil, err
	}
	items := make([]emby.Item, 0, len(epPage.Items))
	for _, ep := range epPage.Items {
		items = append(items, a.episodeCardToEmby(s.Server, ep, meta.SeriesName, meta.SeasonNo))
	}
	return &emby.Page{Items: items, Total: epPage.Total}, nil
}

func (a *Adapter) fetchSeasonAllEpisodes(ctx context.Context, s *emby.Session, tvID, seasonID string, seasonNo int64, seriesName string) ([]emby.Item, error) {
	var all []emby.Item
	for page := 1; page <= 20; page++ {
		epPage, err := a.client.SeasonEpisodes(ctx, s.Server, s.Token, tvID, seasonID, page, 100)
		if err != nil {
			return nil, err
		}
		for _, ep := range epPage.Items {
			all = append(all, a.episodeCardToEmby(s.Server, ep, seriesName, seasonNo))
		}
		if len(epPage.Items) < 100 || int64(len(all)) >= epPage.Total {
			break
		}
	}
	return all, nil
}

func (a *Adapter) episodeCardToEmby(apiBase string, ep EpisodeCard, seriesName string, seasonNo int64) emby.Item {
	a.remember(ep.ID, itemMeta{
		Kind:       "episode",
		SeriesID:   ep.MediaID,
		SeriesName: seriesName,
		SeasonID:   ep.SeasonID,
		SeasonNo:   seasonNo,
	})
	epNo := ep.EpisodeNumber
	sNo := seasonNo
	thumb := ResolveImageURL(apiBase, ep.ThumbURL)
	name := ep.Title
	if name == "" {
		name = fmt.Sprintf("第 %d 集", epNo)
	}
	return emby.Item{
		ID:          ep.ID,
		Name:        name,
		Type:        "Episode",
		HasPrimary:  thumb != "",
		RuntimeSecs: float64(ep.Duration),
		ResumeSecs:  float64(ep.UserState.PositionMS) / 1000.0,
		SeriesName:  strPtr(seriesName),
		SeriesID:    strPtr(ep.MediaID),
		SeasonNo:    &sNo,
		EpisodeNo:   &epNo,
		Played:      ep.UserState.Played,
		PosterURL:   thumb,
	}
}

func (a *Adapter) SeriesProviders(ctx context.Context, s *emby.Session, itemID string) map[string]string {
	det, err := a.Detail(ctx, s, itemID, false)
	if err != nil || det == nil {
		return map[string]string{}
	}
	out := map[string]string{}
	if det.TMDBID != nil && *det.TMDBID > 0 {
		out["Tmdb"] = strconv.FormatInt(*det.TMDBID, 10)
	}
	if strings.TrimSpace(det.IMDBID) != "" {
		out["Imdb"] = strings.TrimSpace(det.IMDBID)
	}
	return out
}

func (a *Adapter) ItemForHistory(ctx context.Context, s *emby.Session, itemID string) (*emby.Item, error) {
	det, err := a.Detail(ctx, s, itemID, false)
	if err != nil || det == nil {
		return nil, err
	}
	pids := map[string]string{}
	if det.TMDBID != nil && *det.TMDBID > 0 {
		pids["Tmdb"] = strconv.FormatInt(*det.TMDBID, 10)
	}
	if strings.TrimSpace(det.IMDBID) != "" {
		pids["Imdb"] = strings.TrimSpace(det.IMDBID)
	}
	return &emby.Item{
		ID:          det.ID,
		Name:        det.Name,
		Type:        det.Type,
		RuntimeSecs: det.RuntimeSecs,
		ResumeSecs:  det.ResumeSecs,
		SeriesName:  det.SeriesName,
		SeriesID:    det.SeriesID,
		SeasonNo:    det.SeasonNo,
		EpisodeNo:   det.EpisodeNo,
		Played:      det.Played,
		Genres:      det.Genres,
		Year:        det.Year,
		Rating:      det.Rating,
		ProviderIDs: pids,
	}, nil
}

func (a *Adapter) Search(ctx context.Context, s *emby.Session, query string, types []string, limit int, parentID string) ([]emby.Item, error) {
	q := strings.TrimSpace(query)
	if q == "" {
		return []emby.Item{}, nil
	}
	mediaType := ""
	if len(types) == 1 {
		switch types[0] {
		case "Movie":
			mediaType = "movie"
		case "Series":
			mediaType = "tv"
		}
	}
	var tmdbID int64
	if strings.HasPrefix(strings.ToLower(q), "tmdb:") {
		if n, err := strconv.ParseInt(strings.TrimSpace(q[5:]), 10, 64); err == nil && n > 0 {
			tmdbID = n
		}
	}
	res, err := a.client.Search(ctx, s.Server, s.Token, a.modeOf(s), q, tmdbID, mediaType, limit)
	if err != nil {
		return nil, err
	}
	out := make([]emby.Item, 0, len(res.Items))
	for _, m := range res.Items {
		out = append(out, a.summaryToEmbyItem(s.Server, m))
	}
	return out, nil
}

func (a *Adapter) Similar(ctx context.Context, s *emby.Session, itemID string, limit int) ([]emby.Item, error) {
	// UHD 未提供单独 similar 端点，返回同馆热门精选作为相似推荐兜底
	hot, err := a.client.Hot(ctx, s.Server, s.Token, a.modeOf(s), "", limit+1)
	if err != nil {
		return []emby.Item{}, nil
	}
	out := make([]emby.Item, 0, limit)
	for _, m := range hot {
		if m.ID == itemID {
			continue
		}
		out = append(out, a.summaryToEmbyItem(s.Server, m))
		if len(out) >= limit {
			break
		}
	}
	return out, nil
}

func (a *Adapter) Person(ctx context.Context, s *emby.Session, personID string) (*emby.PersonDetail, error) {
	p, err := a.client.PersonDetail(ctx, s.Server, s.Token, personID)
	if err != nil {
		return nil, err
	}
	a.remember(p.ID, itemMeta{Kind: "person"})
	img := ResolveImageURL(s.Server, p.ImageURL)
	tmdbID := ""
	if p.TMDBID != nil && *p.TMDBID > 0 {
		tmdbID = strconv.FormatInt(*p.TMDBID, 10)
	}
	pd := &emby.PersonDetail{
		ID:         p.ID,
		Name:       p.Name,
		Overview:   firstNonEmpty(p.Biography, p.Overview),
		HasPrimary: img != "",
		Birthday:   strPtr(p.Birthday),
		DeathDay:   strPtr(p.DeathDay),
		BirthPlace: strPtr(firstNonEmpty(p.PlaceOfBirth, p.BirthPlace)),
		KnownFor:   strings.TrimSpace(p.KnownFor),
		TMDBID:     tmdbID,
		ImageURL:   img,
		Favorite:   p.Favorite,
	}
	emby.EnrichPersonFromTMDB(ctx, pd, tmdbID)
	return pd, nil
}

func (a *Adapter) PersonItems(ctx context.Context, s *emby.Session, personID string, limit int) ([]emby.Item, error) {
	if limit <= 0 {
		limit = 60
	}
	res, err := a.client.PersonWorks(ctx, s.Server, s.Token, personID, "", "release_date", "desc", limit, "")
	if err != nil {
		return nil, err
	}
	out := make([]emby.Item, 0, len(res.Items))
	for _, m := range res.Items {
		out = append(out, a.summaryToEmbyItem(s.Server, m))
	}
	return out, nil
}
