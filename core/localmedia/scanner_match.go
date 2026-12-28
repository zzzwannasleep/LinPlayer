package localmedia

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"
)

// searchTMDBWithAIItem 使用 AI 识别结果执行多级 TMDB 回退检索：
// 依次尝试 TMDBQuery -> Title -> OriginalTitle；
// 每个词先查 (query, aiKind, aiYear) -> 无结果放宽年份查 (query, aiKind, 0) -> 仍无结果且 aiKind != "all" 查 (query, "all", 0)。
func (m *ScanManager) searchTMDBWithAIItem(
	ctx context.Context,
	sched *Scheduler,
	it AIRecognizeItem,
	fallbackKind string,
	fallbackYear int,
	alreadyTriedTitle string,
) (*MatchCandidate, error) {
	aiQueries := make([]string, 0, 3)
	addQ := func(q string) {
		q = strings.TrimSpace(q)
		if q == "" {
			return
		}
		for _, ex := range aiQueries {
			if strings.EqualFold(ex, q) {
				return
			}
		}
		aiQueries = append(aiQueries, q)
	}
	addQ(it.TMDBQuery)
	addQ(it.Title)
	addQ(it.OriginalTitle)
	if len(aiQueries) == 0 {
		return nil, nil
	}

	aiKind := it.MediaType
	if aiKind != "movie" && aiKind != "tv" {
		if fallbackKind == "movie" || fallbackKind == "tv" {
			aiKind = fallbackKind
		} else {
			aiKind = "all"
		}
	}
	aiYear := it.Year
	if aiYear == 0 {
		aiYear = fallbackYear
	}

	type searchKey struct {
		q    string
		kind string
		year int
	}
	tried := map[searchKey]bool{}
	if t := strings.TrimSpace(alreadyTriedTitle); t != "" {
		fk := fallbackKind
		if fk != "movie" && fk != "tv" {
			fk = "all"
		}
		tried[searchKey{q: strings.ToLower(t), kind: fk, year: fallbackYear}] = true
	}

	var lastErr error
	doSearch := func(q, kind string, year int) (*MatchCandidate, error) {
		key := searchKey{q: strings.ToLower(q), kind: kind, year: year}
		if tried[key] {
			return nil, nil
		}
		tried[key] = true
		var cands []MatchCandidate
		var err error
		if sched != nil {
			err = sched.DoAPI(ctx, func(c context.Context) error {
				var e error
				cands, e = m.TMDB.Search(c, q, kind, year)
				return e
			})
		} else {
			cands, err = m.TMDB.Search(ctx, q, kind, year)
		}
		if err != nil {
			if lastErr == nil {
				lastErr = err
			}
			if errors.Is(err, ErrTMDBKeyMissing) || errors.Is(err, ErrTMDBUnauthorized) {
				return nil, err
			}
			return nil, nil
		}
		if b, _ := PickBestCandidate(cands); b != nil {
			return b, nil
		}
		return nil, nil
	}

	for _, aq := range aiQueries {
		if b, fatalErr := doSearch(aq, aiKind, aiYear); fatalErr != nil {
			return nil, fatalErr
		} else if b != nil {
			return b, nil
		}
		if aiYear > 0 {
			if b, fatalErr := doSearch(aq, aiKind, 0); fatalErr != nil {
				return nil, fatalErr
			} else if b != nil {
				return b, nil
			}
		}
		if aiKind != "all" {
			if b, fatalErr := doSearch(aq, "all", 0); fatalErr != nil {
				return nil, fatalErr
			} else if b != nil {
				return b, nil
			}
		}
	}
	return nil, lastErr
}

func (m *ScanManager) matchAndBindGroup(
	ctx context.Context,
	sched *Scheduler,
	aiRec *AIRecognizer,
	aiMode string,
	serverID string,
	grp ClusterGroup,
	byID map[string]discoveredVideo,
) (matched, unmatched int, lastErr error) {
	markUnmatched := func(err error) (int, int, error) {
		m.Store.MutateIndex(serverID, func(idx *MediaIndex) {
			for _, it := range grp.Items {
				dv := byID[it.Node.ID]
				fb := buildFileBinding(dv, it.Parsed)
				idx.Unmatched[fb.FileID] = &fb
				idx.FileMap[fb.FileID] = UnmatchedItemID(fb.FileID)
			}
		})
		return 0, len(grp.Items), err
	}

	mediaType := grp.MediaType
	tmdbID := grp.ExplicitTMDBID

	// 1. 显式 IMDB ID 反查
	if tmdbID == 0 && grp.ExplicitIMDBID != "" {
		var cand *MatchCandidate
		err := sched.DoAPI(ctx, func(c context.Context) error {
			var e error
			cand, e = m.TMDB.FindByIMDB(c, grp.ExplicitIMDBID)
			return e
		})
		if err != nil {
			lastErr = err
		}
		if cand != nil {
			tmdbID = cand.TMDBID
			mediaType = cand.MediaType
		}
	}

	// 2. TMDB 搜索与候选打分 + AI 兜底/二次补救（无论 grp.Title 是否为空，只要初次未匹配就触发）
	if tmdbID == 0 {
		searchKind := mediaType
		if searchKind != "movie" && searchKind != "tv" {
			searchKind = "all"
		}
		var best *MatchCandidate
		var ambiguous bool
		trimmedTitle := strings.TrimSpace(grp.Title)
		if trimmedTitle != "" {
			var cands []MatchCandidate
			err := sched.DoAPI(ctx, func(c context.Context) error {
				var e error
				cands, e = m.TMDB.Search(c, trimmedTitle, searchKind, grp.Year)
				return e
			})
			if err != nil {
				lastErr = err
			}
			best, ambiguous = PickBestCandidate(cands)
		}

		// 若初次搜索未命中（含 grp.Title 为空）或候选歧义过大，且非 TMDB Key 缺失/401，
		// 在 fallback 或 always 模式下触发 AI 识别 + 多级 TMDB 回退检索
		if (best == nil || ambiguous) &&
			!errors.Is(lastErr, ErrTMDBKeyMissing) && !errors.Is(lastErr, ErrTMDBUnauthorized) &&
			aiRec != nil && (aiMode == AIModeFallback || aiMode == AIModeAlways) && len(grp.Items) > 0 {
			var aiRes map[int]AIRecognizeItem
			aiErr := sched.DoAPI(ctx, func(c context.Context) error {
				var e error
				aiRes, e = aiRec.RecognizeBatch(c, []string{grp.Items[0].Node.RelPath})
				return e
			})
			if aiErr != nil {
				if lastErr == nil {
					lastErr = &aiCallError{err: aiErr}
				}
			} else if it, ok := aiRes[0]; ok && it.Confidence >= 0.45 {
				b2, err2 := m.searchTMDBWithAIItem(ctx, sched, it, searchKind, grp.Year, trimmedTitle)
				if err2 != nil && lastErr == nil {
					lastErr = err2
				}
				if b2 != nil {
					best = b2
					if it.MediaType == "tv" || b2.MediaType == "tv" {
						for j := range grp.Items {
							if !grp.Items[j].HasSeason && it.Season > 0 {
								grp.Items[j].Season = it.Season
								grp.Items[j].HasSeason = true
							}
							if grp.Items[j].Ep == 0 && len(grp.Items) == 1 && it.Episode > 0 {
								grp.Items[j].Ep = it.Episode
							}
						}
					}
				}
			}
		}

		if best != nil {
			tmdbID = best.TMDBID
			mediaType = best.MediaType
		}
	}

	if tmdbID == 0 {
		return markUnmatched(lastErr)
	}

	// 3. 拉取 TMDB 详情并入库（整剧去重，网络请求在锁外执行，落库在写锁内执行）
	now := time.Now().Unix()
	if mediaType == "tv" {
		if err := m.bindTVGroup(ctx, sched, serverID, tmdbID, grp, byID, now); err != nil {
			return markUnmatched(err)
		}
		return len(grp.Items), 0, nil
	}
	if err := m.bindMovieGroup(ctx, sched, serverID, tmdbID, grp, byID, now); err != nil {
		return markUnmatched(err)
	}
	return len(grp.Items), 0, nil
}

func (m *ScanManager) bindMovieGroup(
	ctx context.Context,
	sched *Scheduler,
	serverID string,
	tmdbID int64,
	grp ClusterGroup,
	byID map[string]discoveredVideo,
	now int64,
) error {
	itemID := MovieItemID(tmdbID)
	var exists bool
	m.Store.WithReadIndex(serverID, func(idx *MediaIndex) {
		exists = idx.Movies[itemID] != nil
	})
	var fetched *MovieItem
	if !exists {
		err := sched.DoAPI(ctx, func(c context.Context) error {
			var e error
			fetched, e = m.TMDB.FetchMovieDetail(c, tmdbID)
			return e
		})
		if err != nil {
			return err
		}
	}

	m.Store.MutateIndex(serverID, func(idx *MediaIndex) {
		movie := idx.Movies[itemID]
		if movie == nil {
			movie = fetched
			movie.AddedAt = now
			idx.Movies[itemID] = movie
		}
		incoming := make([]FileBinding, 0, len(grp.Items))
		for _, it := range grp.Items {
			dv := byID[it.Node.ID]
			fb := buildFileBinding(dv, it.Parsed)
			incoming = append(incoming, fb)
			delete(idx.Unmatched, fb.FileID)
			idx.FileMap[fb.FileID] = itemID
			if movie.LocalPoster == "" && dv.LocalPoster != "" {
				movie.LocalPoster = dv.LocalPoster
			}
			if movie.LocalBackdrop == "" && dv.LocalBackdrop != "" {
				movie.LocalBackdrop = dv.LocalBackdrop
			}
		}
		movie.Versions = AggregateMultiVersions(movie.Versions, incoming)
		movie.UpdatedAt = now
	})
	return nil
}

func (m *ScanManager) bindTVGroup(
	ctx context.Context,
	sched *Scheduler,
	serverID string,
	tmdbID int64,
	grp ClusterGroup,
	byID map[string]discoveredVideo,
	now int64,
) error {
	seriesID := SeriesItemID(tmdbID)
	var exists bool
	m.Store.WithReadIndex(serverID, func(idx *MediaIndex) {
		exists = idx.Series[seriesID] != nil
	})
	var fetched *SeriesItem
	if !exists {
		err := sched.DoAPI(ctx, func(c context.Context) error {
			var e error
			fetched, e = m.TMDB.FetchTVDetail(c, tmdbID)
			return e
		})
		if err != nil {
			return err
		}
	}

	// 统计本组实际出现的季号（保留显式 Season 0 Specials），每季只拉 1 次 /tv/{id}/season/{n}
	seasonCache := map[int]*TMDBSeasonMeta{}
	for _, it := range grp.Items {
		sNum := it.Season
		if !it.HasSeason && sNum <= 0 {
			sNum = 1
		}
		if _, ok := seasonCache[sNum]; !ok {
			var sm *TMDBSeasonMeta
			_ = sched.DoAPI(ctx, func(c context.Context) error {
				var e error
				sm, e = m.TMDB.FetchSeasonDetail(c, tmdbID, sNum)
				return e
			})
			seasonCache[sNum] = sm
		}
	}

	m.Store.MutateIndex(serverID, func(idx *MediaIndex) {
		series := idx.Series[seriesID]
		if series == nil {
			series = fetched
			series.AddedAt = now
			idx.Series[seriesID] = series
		}
		if series.Seasons == nil {
			series.Seasons = map[int]*SeasonItem{}
		}

		for _, it := range grp.Items {
			dv := byID[it.Node.ID]
			sNum := it.Season
			if !it.HasSeason && sNum <= 0 {
				sNum = 1
			}
			eNum := it.Ep
			if eNum <= 0 {
				eNum = 1
			}

			sn := series.Seasons[sNum]
			if sn == nil {
				sMeta := seasonCache[sNum]
				sName := fmt.Sprintf("第 %d 季", sNum)
				if sNum == 0 {
					sName = "特别篇"
				}
				sOverview := ""
				sPoster := series.PosterURL
				if sMeta != nil {
					if sMeta.Name != "" {
						sName = sMeta.Name
					}
					sOverview = sMeta.Overview
					if sMeta.PosterURL != "" {
						sPoster = sMeta.PosterURL
					}
				}
				sn = &SeasonItem{
					ID:           SeasonItemID(tmdbID, sNum),
					SeriesID:     seriesID,
					SeasonNumber: sNum,
					Name:         sName,
					Overview:     sOverview,
					PosterURL:    sPoster,
					Episodes:     map[int]*EpisodeItem{},
				}
				series.Seasons[sNum] = sn
			}
			if sn.Episodes == nil {
				sn.Episodes = map[int]*EpisodeItem{}
			}

			ep := sn.Episodes[eNum]
			epID := EpisodeItemID(tmdbID, sNum, eNum)
			if ep == nil {
				epName := fmt.Sprintf("第 %d 集", eNum)
				epOverview := ""
				epAirDate := ""
				epRuntime := series.RuntimeSecs
				epRating := 0.0
				epStill := ""
				if sMeta := seasonCache[sNum]; sMeta != nil {
					if em, ok := sMeta.Episodes[eNum]; ok {
						if em.Name != "" {
							epName = em.Name
						}
						epOverview = em.Overview
						epAirDate = em.AirDate
						if em.RuntimeSecs > 0 {
							epRuntime = em.RuntimeSecs
						}
						epRating = em.Rating
						epStill = em.StillURL
					}
				}
				ep = &EpisodeItem{
					ID:            epID,
					SeriesID:      seriesID,
					SeasonID:      sn.ID,
					SeasonNumber:  sNum,
					EpisodeNumber: eNum,
					Name:          epName,
					Overview:      epOverview,
					AirDate:       epAirDate,
					RuntimeSecs:   epRuntime,
					Rating:        epRating,
					StillURL:      epStill,
					AddedAt:       now,
				}
				sn.Episodes[eNum] = ep
			}

			fb := buildFileBinding(dv, it.Parsed)
			ep.Versions = AggregateMultiVersions(ep.Versions, []FileBinding{fb})
			delete(idx.Unmatched, fb.FileID)
			idx.FileMap[fb.FileID] = epID
			if series.LocalPoster == "" && dv.LocalPoster != "" {
				series.LocalPoster = dv.LocalPoster
			}
			if series.LocalBackdrop == "" && dv.LocalBackdrop != "" {
				series.LocalBackdrop = dv.LocalBackdrop
			}
		}
		series.UpdatedAt = now
	})
	return nil
}

// ApplyManualMatch 手动绑定/修正元数据（支持单文件或整目录重绑，SPEC §9 localmedia.applyMatch）。
func (m *ScanManager) ApplyManualMatch(
	ctx context.Context,
	serverID, targetID string,
	fileIDs []string,
	mediaType string,
	tmdbID int64,
	season, episode int,
) (string, error) {
	if tmdbID <= 0 {
		return "", fmt.Errorf("localmedia: invalid tmdb_id")
	}
	mt := normalizeMediaType(mediaType)
	if mt != "movie" && mt != "tv" {
		return "", fmt.Errorf("localmedia: invalid media_type %q", mediaType)
	}
	idx := m.Store.LoadIndex(serverID)

	// 收集待重绑的 FileBinding
	bindings := collectBindingsForRematch(idx, targetID, fileIDs)
	if len(bindings) == 0 {
		return "", fmt.Errorf("localmedia: no files found for target %q", targetID)
	}

	// 从旧位置摘除这些文件绑定
	for _, b := range bindings {
		removeFileBindingFromIndex(idx, b.FileID)
	}

	now := time.Now().Unix()
	rules := m.rules()
	var newItemID string

	if mt == "movie" {
		movie, err := m.TMDB.FetchMovieDetail(ctx, tmdbID)
		if err != nil {
			return "", err
		}
		newItemID = MovieItemID(tmdbID)
		if existing := idx.Movies[newItemID]; existing != nil {
			movie.Versions = existing.Versions
			movie.AddedAt = existing.AddedAt
		} else {
			movie.AddedAt = now
		}
		movie.Versions = AggregateMultiVersions(movie.Versions, bindings)
		movie.UpdatedAt = now
		idx.Movies[newItemID] = movie
		for _, b := range bindings {
			idx.FileMap[b.FileID] = newItemID
		}
	} else {
		series, err := m.TMDB.FetchTVDetail(ctx, tmdbID)
		if err != nil {
			return "", err
		}
		newItemID = SeriesItemID(tmdbID)
		if existing := idx.Series[newItemID]; existing != nil {
			series.Seasons = existing.Seasons
			series.AddedAt = existing.AddedAt
		} else {
			series.AddedAt = now
		}
		if series.Seasons == nil {
			series.Seasons = map[int]*SeasonItem{}
		}
		seasonMetas := map[int]*TMDBSeasonMeta{}
		for i, b := range bindings {
			pf := rules.ParseFile(b.RelPath)
			sNum := season
			if sNum <= 0 {
				sNum = pf.Season
			}
			if sNum <= 0 {
				sNum = 1
			}
			eNum := episode
			if eNum <= 0 || len(bindings) > 1 {
				if pf.HasEpisode && pf.Episode > 0 {
					eNum = pf.Episode
				} else if pf.HasBareNumber && pf.BareEpNumber > 0 {
					eNum = pf.BareEpNumber
				} else {
					eNum = i + 1
				}
			}
			if _, ok := seasonMetas[sNum]; !ok {
				sm, _ := m.TMDB.FetchSeasonDetail(ctx, tmdbID, sNum)
				seasonMetas[sNum] = sm
			}
			sn := series.Seasons[sNum]
			if sn == nil {
				sName := fmt.Sprintf("第 %d 季", sNum)
				sPoster := series.PosterURL
				if sm := seasonMetas[sNum]; sm != nil {
					if sm.Name != "" {
						sName = sm.Name
					}
					if sm.PosterURL != "" {
						sPoster = sm.PosterURL
					}
				}
				sn = &SeasonItem{
					ID:           SeasonItemID(tmdbID, sNum),
					SeriesID:     newItemID,
					SeasonNumber: sNum,
					Name:         sName,
					PosterURL:    sPoster,
					Episodes:     map[int]*EpisodeItem{},
				}
				series.Seasons[sNum] = sn
			}
			epID := EpisodeItemID(tmdbID, sNum, eNum)
			ep := sn.Episodes[eNum]
			if ep == nil {
				epName := fmt.Sprintf("第 %d 集", eNum)
				epOverview := ""
				epStill := ""
				epRuntime := series.RuntimeSecs
				if sm := seasonMetas[sNum]; sm != nil {
					if em, ok := sm.Episodes[eNum]; ok {
						if em.Name != "" {
							epName = em.Name
						}
						epOverview = em.Overview
						epStill = em.StillURL
						if em.RuntimeSecs > 0 {
							epRuntime = em.RuntimeSecs
						}
					}
				}
				ep = &EpisodeItem{
					ID:            epID,
					SeriesID:      newItemID,
					SeasonID:      sn.ID,
					SeasonNumber:  sNum,
					EpisodeNumber: eNum,
					Name:          epName,
					Overview:      epOverview,
					RuntimeSecs:   epRuntime,
					StillURL:      epStill,
					AddedAt:       now,
				}
				sn.Episodes[eNum] = ep
			}
			ep.Versions = AggregateMultiVersions(ep.Versions, []FileBinding{b})
			idx.FileMap[b.FileID] = epID
		}
		series.UpdatedAt = now
		idx.Series[newItemID] = series
	}

	if err := m.Store.SaveIndex(serverID, idx); err != nil {
		return "", err
	}
	return newItemID, nil
}
