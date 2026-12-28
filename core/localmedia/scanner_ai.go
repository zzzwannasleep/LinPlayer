package localmedia

import (
	"context"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"
)

func (m *ScanManager) prepareAIRecognizeUnmatched(serverID string) (*AIRecognizer, []FileBinding, error) {
	if strings.TrimSpace(serverID) == "" {
		return nil, nil, fmt.Errorf("localmedia: empty server_id")
	}
	settings := m.Store.GetSettings()
	aiRec := m.AI
	if aiRec == nil {
		aiRec = NewAIRecognizer(settings.AIModelOverride)
	}
	if err := aiRec.ResolveTranslateConfig().Validate(); err != nil {
		return nil, nil, errors.New(formatAIScanError(fmt.Errorf("%w: %v", ErrAIConfigInvalid, err)))
	}

	var unmatched []FileBinding
	m.Store.WithReadIndex(serverID, func(idx *MediaIndex) {
		unmatched = make([]FileBinding, 0, len(idx.Unmatched))
		for _, u := range idx.Unmatched {
			unmatched = append(unmatched, *u)
		}
	})
	sort.Slice(unmatched, func(i, j int) bool {
		if unmatched[i].RelPath != unmatched[j].RelPath {
			return unmatched[i].RelPath < unmatched[j].RelPath
		}
		return unmatched[i].FileID < unmatched[j].FileID
	})
	return aiRec, unmatched, nil
}

// AIRecognizeUnmatched 异步对当前源 idx.Unmatched 中的全部未识别文件执行批量 AI 识别与 TMDB 绑定入库。
// 先校验 AI 配置，未配置时直接返回清晰中文错误；无未识别条目时返回 started=false, total=0。
func (m *ScanManager) AIRecognizeUnmatched(parentCtx context.Context, serverID string) (bool, int, error) {
	aiRec, unmatched, err := m.prepareAIRecognizeUnmatched(serverID)
	if err != nil {
		return false, 0, err
	}
	total := len(unmatched)
	if total == 0 {
		return false, 0, nil
	}

	m.mu.Lock()
	if _, running := m.cancels[serverID]; running {
		m.mu.Unlock()
		return false, total, nil
	}
	ctx, cancel := context.WithCancel(context.Background())
	if parentCtx != nil {
		go func() {
			select {
			case <-parentCtx.Done():
				cancel()
			case <-ctx.Done():
			}
		}()
	}
	m.cancels[serverID] = cancel
	m.statuses[serverID] = &ScanStatus{
		ServerID:        serverID,
		State:           "scanning",
		Phase:           "ai",
		TotalDiscovered: total,
		Unmatched:       total,
	}
	m.mu.Unlock()

	go func() {
		defer func() {
			cancel()
			m.mu.Lock()
			delete(m.cancels, serverID)
			m.mu.Unlock()
		}()
		_, _ = m.runAIRecognizeUnmatched(ctx, serverID, aiRec, unmatched)
	}()
	return true, total, nil
}

// AIRecognizeUnmatchedSync 同步执行未识别条目批量 AI 识别（供单测与内部调用）。
func (m *ScanManager) AIRecognizeUnmatchedSync(ctx context.Context, serverID string) (int, int, error) {
	aiRec, unmatched, err := m.prepareAIRecognizeUnmatched(serverID)
	if err != nil {
		return 0, 0, err
	}
	total := len(unmatched)
	if total == 0 {
		return 0, 0, nil
	}

	m.mu.Lock()
	runCtx, cancel := context.WithCancel(ctx)
	m.cancels[serverID] = cancel
	m.statuses[serverID] = &ScanStatus{
		ServerID:        serverID,
		State:           "scanning",
		Phase:           "ai",
		TotalDiscovered: total,
		Unmatched:       total,
	}
	m.mu.Unlock()
	defer func() {
		cancel()
		m.mu.Lock()
		delete(m.cancels, serverID)
		m.mu.Unlock()
	}()

	matched, runErr := m.runAIRecognizeUnmatched(runCtx, serverID, aiRec, unmatched)
	return matched, total, runErr
}

func (m *ScanManager) runAIRecognizeUnmatched(
	ctx context.Context,
	serverID string,
	aiRec *AIRecognizer,
	unmatched []FileBinding,
) (int, error) {
	settings := m.Store.GetSettings()
	rules := m.rules()
	idx := m.Store.LoadIndex(serverID)
	total := len(unmatched)

	scanCtx, scanCancel := context.WithCancel(ctx)
	defer scanCancel()

	sched := NewScheduler(settings.Threads, FSCapabilities{}, WithCircuitTripCallback(func(reason string) {
		scanCancel()
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "paused"
			s.Error = reason
		}, true, true)
		m.emit("localmedia.scanProgress", st, true)
	}))

	var (
		processed    int
		matchedCount int
		scanErrMsg   string
		fatalTMDB    bool
	)
	recordErr := func(err error) {
		msg := formatScanError(err)
		if msg == "" {
			return
		}
		if scanErrMsg == "" {
			scanErrMsg = msg
		}
	}

	for start := 0; start < total; start += aiUnmatchedBatchSize {
		if ctx.Err() != nil || sched.IsTripped() || fatalTMDB {
			break
		}
		end := start + aiUnmatchedBatchSize
		if end > total {
			end = total
		}
		batch := unmatched[start:end]

		curName := batch[0].FileName
		if curName == "" {
			curName = batch[0].RelPath
		}
		m.setStatus(serverID, func(s *ScanStatus) {
			s.Phase = "ai"
			s.CurrentName = curName
			s.IndexUpdated = false
		}, true, false)

		relPaths := make([]string, len(batch))
		for i, fb := range batch {
			if strings.TrimSpace(fb.RelPath) != "" {
				relPaths[i] = fb.RelPath
			} else {
				relPaths[i] = fb.FileName
			}
		}

		var aiRes map[int]AIRecognizeItem
		aiErr := sched.DoAPI(scanCtx, func(c context.Context) error {
			var e error
			aiRes, e = aiRec.RecognizeBatch(c, relPaths)
			return e
		})
		if aiErr != nil {
			recordErr(&aiCallError{err: aiErr})
			if errors.Is(aiErr, context.Canceled) || sched.IsTripped() {
				break
			}
		}

		m.setStatus(serverID, func(s *ScanStatus) {
			s.Phase = "matching"
			s.IndexUpdated = false
		}, true, false)

		now := time.Now().Unix()
		for i, fb := range batch {
			if ctx.Err() != nil || sched.IsTripped() {
				break
			}
			it, ok := aiRes[i]
			if ok && (strings.TrimSpace(it.TMDBQuery) != "" || strings.TrimSpace(it.Title) != "" || strings.TrimSpace(it.OriginalTitle) != "") {
				best, searchErr := m.searchTMDBWithAIItem(scanCtx, sched, it, "", 0, "")
				if searchErr != nil {
					recordErr(searchErr)
					if errors.Is(searchErr, ErrTMDBKeyMissing) || errors.Is(searchErr, ErrTMDBUnauthorized) {
						fatalTMDB = true
						break
					}
				}
				if best != nil {
					if bindErr := m.bindUnmatchedFile(scanCtx, sched, rules, serverID, fb, it, best, now); bindErr != nil {
						recordErr(bindErr)
					} else {
						matchedCount++
					}
				}
			}
			processed++
		}

		_ = m.Store.SaveIndex(serverID, idx)
		var uCount int
		m.Store.WithReadIndex(serverID, func(cur *MediaIndex) {
			uCount = len(cur.Unmatched)
		})
		m.setStatus(serverID, func(s *ScanStatus) {
			s.ScannedFiles = processed
			s.Matched = matchedCount
			s.Unmatched = uCount
			if scanErrMsg != "" {
				s.Error = scanErrMsg
			}
			s.IndexUpdated = true
		}, true, true)
	}

	if errors.Is(ctx.Err(), context.Canceled) {
		_ = m.Store.SaveIndex(serverID, idx)
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "canceled"
			s.Phase = "done"
			s.IndexUpdated = false
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return matchedCount, context.Canceled
	}
	if sched.IsTripped() {
		_ = m.Store.SaveIndex(serverID, idx)
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "paused"
			s.Phase = "done"
			s.Error = "触发风控熔断，扫描已暂停"
			s.IndexUpdated = false
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return matchedCount, ErrCircuitBroken
	}

	_ = m.Store.SaveIndex(serverID, idx)
	var finalUnmatched int
	m.Store.WithReadIndex(serverID, func(cur *MediaIndex) {
		finalUnmatched = len(cur.Unmatched)
	})
	st := m.setStatus(serverID, func(s *ScanStatus) {
		s.State = "done"
		s.Phase = "done"
		s.TotalDiscovered = total
		s.ScannedFiles = processed
		s.Matched = matchedCount
		s.Unmatched = finalUnmatched
		s.CurrentName = ""
		if scanErrMsg != "" {
			s.Error = scanErrMsg
		}
		s.IndexUpdated = true
	}, false, true)
	m.emit("localmedia.scanFinished", st, true)
	return matchedCount, nil
}

func (m *ScanManager) bindUnmatchedFile(
	ctx context.Context,
	sched *Scheduler,
	rules *CompiledRules,
	serverID string,
	fb FileBinding,
	it AIRecognizeItem,
	best *MatchCandidate,
	now int64,
) error {
	if best == nil || best.TMDBID <= 0 {
		return nil
	}
	if best.MediaType == "tv" {
		seriesID := SeriesItemID(best.TMDBID)
		var exists bool
		m.Store.WithReadIndex(serverID, func(idx *MediaIndex) {
			exists = idx.Series[seriesID] != nil
		})
		var fetched *SeriesItem
		if !exists {
			err := sched.DoAPI(ctx, func(c context.Context) error {
				var e error
				fetched, e = m.TMDB.FetchTVDetail(c, best.TMDBID)
				return e
			})
			if err != nil {
				return err
			}
		}

		pf := rules.ParseFile(fb.RelPath)
		sNum := it.Season
		if sNum <= 0 {
			if pf.HasSeason {
				sNum = pf.Season
			} else {
				sNum = 1
			}
		}
		eNum := it.Episode
		if eNum <= 0 {
			if pf.HasEpisode && pf.Episode > 0 {
				eNum = pf.Episode
			} else if pf.HasBareNumber && pf.BareEpNumber > 0 {
				eNum = pf.BareEpNumber
			} else {
				eNum = 1
			}
		}

		var sMeta *TMDBSeasonMeta
		_ = sched.DoAPI(ctx, func(c context.Context) error {
			var e error
			sMeta, e = m.TMDB.FetchSeasonDetail(c, best.TMDBID, sNum)
			return e
		})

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
			sn := series.Seasons[sNum]
			if sn == nil {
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
					ID:           SeasonItemID(best.TMDBID, sNum),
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
			epID := EpisodeItemID(best.TMDBID, sNum, eNum)
			ep := sn.Episodes[eNum]
			if ep == nil {
				epName := fmt.Sprintf("第 %d 集", eNum)
				epOverview := ""
				epAirDate := ""
				epRuntime := series.RuntimeSecs
				epRating := 0.0
				epStill := ""
				if sMeta != nil {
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
			ep.Versions = AggregateMultiVersions(ep.Versions, []FileBinding{fb})
			delete(idx.Unmatched, fb.FileID)
			idx.FileMap[fb.FileID] = epID
			series.UpdatedAt = now
		})
		return nil
	}

	itemID := MovieItemID(best.TMDBID)
	var exists bool
	m.Store.WithReadIndex(serverID, func(idx *MediaIndex) {
		exists = idx.Movies[itemID] != nil
	})
	var fetched *MovieItem
	if !exists {
		err := sched.DoAPI(ctx, func(c context.Context) error {
			var e error
			fetched, e = m.TMDB.FetchMovieDetail(c, best.TMDBID)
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
		movie.Versions = AggregateMultiVersions(movie.Versions, []FileBinding{fb})
		delete(idx.Unmatched, fb.FileID)
		idx.FileMap[fb.FileID] = itemID
		movie.UpdatedAt = now
	})
	return nil
}

const (
	maxDirBatchSize      = 16
	aiUnmatchedBatchSize = 20
)

type aiCallError struct {
	err error
}

func (e *aiCallError) Error() string { return e.err.Error() }
func (e *aiCallError) Unwrap() error { return e.err }

func formatTMDBScanError(err error) string {
	if err == nil {
		return ""
	}
	switch {
	case errors.Is(err, ErrTMDBKeyMissing):
		return "TMDB API Key 未配置，请在设置中填写 TMDB API Key 后重新扫描"
	case errors.Is(err, ErrTMDBUnauthorized):
		return "TMDB API Key 无效或已过期 (HTTP 401)，请检查配置"
	case errors.Is(err, ErrRateLimited):
		return "TMDB 请求触发限流 (HTTP 429)，已自动退避"
	case errors.Is(err, ErrTMDBNetwork):
		return "TMDB 网络不可达或连接超时，请检查网络或代理设置"
	default:
		return ""
	}
}

func formatAIScanError(err error) string {
	if err == nil || errors.Is(err, context.Canceled) {
		return ""
	}
	if errors.Is(err, ErrAIConfigInvalid) {
		msg := err.Error()
		if strings.Contains(msg, "API Key") {
			return "AI 刮削未生效：未配置 AI API Key，请先在「设置 → AI 字幕翻译」中填写服务商与密钥"
		}
		detail := strings.TrimSpace(strings.TrimPrefix(msg, ErrAIConfigInvalid.Error()))
		detail = strings.TrimSpace(strings.TrimPrefix(detail, ":"))
		if detail != "" {
			return fmt.Sprintf("AI 刮削未生效：%s，请先在「设置 → AI 字幕翻译」中填写服务商与密钥", detail)
		}
		return "AI 刮削未生效：AI 配置不完整，请先在「设置 → AI 字幕翻译」中填写服务商与密钥"
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return "AI 刮削调用失败: 请求超时，请检查网络或模型响应速度"
	}
	detail := strings.TrimSpace(err.Error())
	detail = strings.TrimPrefix(detail, "localmedia: ")
	detail = strings.TrimPrefix(detail, "upstream rate limited: ")
	if runes := []rune(detail); len(runes) > 160 {
		detail = string(runes[:160]) + "..."
	}
	return fmt.Sprintf("AI 刮削调用失败: %s", detail)
}

func formatScanError(err error) string {
	if err == nil {
		return ""
	}
	var ae *aiCallError
	if errors.As(err, &ae) {
		return formatAIScanError(ae.err)
	}
	if errors.Is(err, ErrAIConfigInvalid) {
		return formatAIScanError(err)
	}
	return formatTMDBScanError(err)
}

func (m *ScanManager) enrichGroupsWithAI(ctx context.Context, sched *Scheduler, aiRec *AIRecognizer, mode string, groups []ClusterGroup) error {
	// 收集需要 AI 识别的代表路径（每个低置信组取首条路径；若命中目录模板缓存则直接复用）
	type targetRef struct {
		groupIdx int
		relPath  string
	}
	var pending []targetRef
	for i := range groups {
		g := &groups[i]
		if g.ExplicitTMDBID > 0 || g.ExplicitIMDBID != "" {
			continue
		}
		if mode == AIModeFallback && g.Confidence >= aiFallbackConfidence {
			continue
		}
		// 先查目录路径模板缓存
		if tpl, ok := aiRec.LookupDirTemplate(g.DirPath); ok {
			g.MediaType = tpl.MediaType
			if tpl.TMDBQuery != "" {
				g.Title = tpl.TMDBQuery
			} else {
				g.Title = tpl.Title
			}
			if tpl.Year > 0 {
				g.Year = tpl.Year
			}
			if tpl.Season > 0 {
				for j := range g.Items {
					if !g.Items[j].HasSeason && g.Items[j].Season == 0 {
						g.Items[j].Season = tpl.Season
						g.Items[j].HasSeason = true
					}
				}
			}
			g.Confidence = 0.85
			continue
		}
		if len(g.Items) > 0 {
			pending = append(pending, targetRef{groupIdx: i, relPath: g.Items[0].Node.RelPath})
		}
	}
	if len(pending) == 0 {
		return nil
	}
	relPaths := make([]string, len(pending))
	for i, p := range pending {
		relPaths[i] = p.relPath
	}
	var res map[int]AIRecognizeItem
	aiErr := sched.DoAPI(ctx, func(c context.Context) error {
		var err error
		res, err = aiRec.RecognizeBatch(c, relPaths)
		return err
	})
	for i, ref := range pending {
		it, ok := res[i]
		if !ok || it.Title == "" || it.Confidence < 0.45 {
			continue
		}
		g := &groups[ref.groupIdx]
		if it.MediaType == "movie" || it.MediaType == "tv" {
			g.MediaType = it.MediaType
		}
		if it.TMDBQuery != "" {
			g.Title = it.TMDBQuery
		} else {
			g.Title = it.Title
		}
		if it.Year > 0 {
			g.Year = it.Year
		}
		if it.MediaType == "tv" && it.Season >= 0 {
			for j := range g.Items {
				if !g.Items[j].HasSeason && it.Season > 0 {
					g.Items[j].Season = it.Season
					g.Items[j].HasSeason = true
				}
				if g.Items[j].Ep == 0 && len(g.Items) == 1 && it.Episode > 0 {
					g.Items[j].Ep = it.Episode
				}
			}
		}
		g.Confidence = it.Confidence
	}
	if aiErr != nil {
		return &aiCallError{err: aiErr}
	}
	return nil
}
