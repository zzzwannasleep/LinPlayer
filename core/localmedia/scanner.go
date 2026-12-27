package localmedia

import (
	"context"
	"errors"
	"fmt"
	"path"
	"sort"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
)

// ScanStatus 扫描实时状态（对应 SPEC §9 localmedia.scanStatus 与推送事件载荷）。
type ScanStatus struct {
	ServerID        string   `json:"server_id"`
	State           string   `json:"state"` // idle | scanning | done | canceled | paused | error
	Phase           string   `json:"phase"` // idle | probing | listing | clustering | ai | matching | saving | done
	ScannedFiles    int      `json:"scanned_files"`
	Matched         int      `json:"matched"`
	Unmatched       int      `json:"unmatched"`
	TotalDiscovered int      `json:"total_discovered"`
	CurrentName     string   `json:"current_name,omitempty"`
	Error           string   `json:"error,omitempty"`
	OfflineRoots    []string `json:"offline_roots,omitempty"`
}

// ScanManager 管理各源的增量扫描任务、取消控制与进度推送。
type ScanManager struct {
	Store            *Store
	TMDB             *TMDBClient
	AI               *AIRecognizer
	Rules            *CompiledRules
	EmitEvent        func(name string, data any, mergeKey string)
	ProgressThrottle time.Duration
	// FSResolver 可选注入（测试用）；为 nil 时按账号 SourceKind 从全局 FS 注册表查找。
	FSResolver func(serverID string) (MediaFS, error)

	mu       sync.Mutex
	statuses map[string]*ScanStatus
	cancels  map[string]context.CancelFunc
	lastEmit map[string]time.Time
}

var (
	defaultScannerMu sync.Mutex
	defaultScanner   *ScanManager
)

// DefaultScanner 返回全局 ScanManager 单例。
func DefaultScanner() *ScanManager {
	defaultScannerMu.Lock()
	defer defaultScannerMu.Unlock()
	if defaultScanner == nil {
		defaultScanner = NewScanManager(DefaultStore(), NewTMDBClient(), nil)
	}
	return defaultScanner
}

// NewScanManager 创建 ScanManager。
func NewScanManager(store *Store, tmdb *TMDBClient, ai *AIRecognizer) *ScanManager {
	if store == nil {
		store = DefaultStore()
	}
	if tmdb == nil {
		tmdb = NewTMDBClient()
	}
	return &ScanManager{
		Store:            store,
		TMDB:             tmdb,
		AI:               ai,
		EmitEvent:        bus.Emit,
		ProgressThrottle: 300 * time.Millisecond,
		statuses:         map[string]*ScanStatus{},
		cancels:          map[string]context.CancelFunc{},
		lastEmit:         map[string]time.Time{},
	}
}

func (m *ScanManager) resolveFS(serverID string) (MediaFS, error) {
	if m.FSResolver != nil {
		return m.FSResolver(serverID)
	}
	kind := "local"
	if acc := config.Current().Resolve(serverID); acc != nil {
		if k := acc.SourceKind(); k != "" && k != "emby" {
			kind = k
		}
	}
	fs, ok := GetFS(kind)
	if !ok {
		return nil, fmt.Errorf("localmedia: no MediaFS registered for kind %q", kind)
	}
	return fs, nil
}

func (m *ScanManager) rules() *CompiledRules {
	if m.Rules != nil {
		return m.Rules
	}
	return CurrentRules()
}

func (m *ScanManager) emit(name string, st ScanStatus, force bool) {
	if m.EmitEvent == nil {
		return
	}
	if !force && m.ProgressThrottle > 0 {
		m.mu.Lock()
		last := m.lastEmit[st.ServerID]
		now := time.Now()
		if now.Sub(last) < m.ProgressThrottle {
			m.mu.Unlock()
			return
		}
		m.lastEmit[st.ServerID] = now
		m.mu.Unlock()
	}
	mergeKey := ""
	if name == "localmedia.scanProgress" {
		mergeKey = "localmedia.scanProgress:" + st.ServerID
	}
	m.EmitEvent(name, st, mergeKey)
}

func (m *ScanManager) setStatus(serverID string, fn func(st *ScanStatus), emitProgress bool, force bool) ScanStatus {
	m.mu.Lock()
	st, ok := m.statuses[serverID]
	if !ok {
		st = &ScanStatus{ServerID: serverID, State: "idle", Phase: "idle"}
		m.statuses[serverID] = st
	}
	fn(st)
	cp := *st
	if len(st.OfflineRoots) > 0 {
		cp.OfflineRoots = append([]string(nil), st.OfflineRoots...)
	}
	m.mu.Unlock()
	if emitProgress {
		m.emit("localmedia.scanProgress", cp, force)
	}
	return cp
}

// Status 查询指定源的当前扫描状态。
func (m *ScanManager) Status(serverID string) ScanStatus {
	m.mu.Lock()
	defer m.mu.Unlock()
	if st, ok := m.statuses[serverID]; ok {
		cp := *st
		if len(st.OfflineRoots) > 0 {
			cp.OfflineRoots = append([]string(nil), st.OfflineRoots...)
		}
		return cp
	}
	return ScanStatus{ServerID: serverID, State: "idle", Phase: "idle"}
}

// CancelScan 取消指定源正在进行的扫描。
func (m *ScanManager) CancelScan(serverID string) bool {
	m.mu.Lock()
	cancel, ok := m.cancels[serverID]
	m.mu.Unlock()
	if !ok || cancel == nil {
		return false
	}
	cancel()
	return true
}

// StartScan 异步启动指定源的增量/全量扫描；若该源已在扫描中则返回 started=false。
func (m *ScanManager) StartScan(parentCtx context.Context, serverID string, full bool) (bool, error) {
	if strings.TrimSpace(serverID) == "" {
		return false, fmt.Errorf("localmedia: empty server_id")
	}
	m.mu.Lock()
	if _, running := m.cancels[serverID]; running {
		m.mu.Unlock()
		return false, nil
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
		ServerID: serverID,
		State:    "scanning",
		Phase:    "probing",
	}
	m.mu.Unlock()

	go func() {
		defer func() {
			cancel()
			m.mu.Lock()
			delete(m.cancels, serverID)
			m.mu.Unlock()
		}()
		_ = m.runScan(ctx, serverID, full)
	}()
	return true, nil
}

// RunScanSync 同步执行一次完整扫描（供单测与内部调用）。
func (m *ScanManager) RunScanSync(ctx context.Context, serverID string, full bool) error {
	m.mu.Lock()
	ctx, cancel := context.WithCancel(ctx)
	m.cancels[serverID] = cancel
	m.statuses[serverID] = &ScanStatus{
		ServerID: serverID,
		State:    "scanning",
		Phase:    "probing",
	}
	m.mu.Unlock()
	defer func() {
		cancel()
		m.mu.Lock()
		delete(m.cancels, serverID)
		m.mu.Unlock()
	}()
	return m.runScan(ctx, serverID, full)
}

type discoveredVideo struct {
	RootID        string
	Node          FileNode
	Fingerprint   string
	ExternalSubs  []string
	LocalPoster   string
	LocalBackdrop string
}

func (m *ScanManager) runScan(ctx context.Context, serverID string, full bool) error {
	fs, err := m.resolveFS(serverID)
	if err != nil {
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "error"
			s.Phase = "done"
			s.Error = err.Error()
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return err
	}

	settings := m.Store.GetSettings()
	srcCfg := m.Store.GetSourceConfig(serverID)
	rules := m.rules()
	idx := m.Store.LoadIndex(serverID)

	roots := srcCfg.ScanRoots
	if len(roots) == 0 {
		roots = []string{""}
	}

	sched := NewScheduler(settings.Threads, fs.Capabilities(), WithCircuitTripCallback(func(reason string) {
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "paused"
			s.Error = reason
		}, true, true)
		m.emit("localmedia.scanProgress", st, true)
	}))

	// 阶段 1：ProbeRoot 离线挂载保护
	onlineRoots := make([]string, 0, len(roots))
	offlineRoots := make([]string, 0)
	for _, r := range roots {
		if err := fs.ProbeRoot(ctx, serverID, r); err != nil {
			if errors.Is(err, ErrRootOffline) {
				offlineRoots = append(offlineRoots, r)
				idx.OfflineRoots[r] = time.Now().Unix()
				continue
			}
			// 非离线错误也按离线保护处理，绝不误删索引
			offlineRoots = append(offlineRoots, r)
			idx.OfflineRoots[r] = time.Now().Unix()
			continue
		}
		delete(idx.OfflineRoots, r)
		onlineRoots = append(onlineRoots, r)
	}

	if len(onlineRoots) == 0 {
		_ = m.Store.SaveIndex(serverID, idx)
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "error"
			s.Phase = "done"
			s.OfflineRoots = offlineRoots
			s.Error = "扫描目录当前离线或不可访问，已保留全部既有媒体库索引"
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return ErrRootOffline
	}

	// 阶段 2：递归 ListDir 遍历（并发受 Scheduler 控制）
	m.setStatus(serverID, func(s *ScanStatus) {
		s.Phase = "listing"
		s.OfflineRoots = offlineRoots
	}, true, true)

	var (
		videos     []discoveredVideo
		videosMu   sync.Mutex
		walkErr    error
		walkErrMu  sync.Mutex
		seenByRoot = map[string]map[string]bool{}
	)
	for _, r := range onlineRoots {
		seenByRoot[r] = map[string]bool{}
	}

	for _, rootID := range onlineRoots {
		if ctx.Err() != nil || sched.IsTripped() {
			break
		}
		if err := m.walkRoot(ctx, fs, sched, rules, serverID, rootID, func(dv discoveredVideo) {
			videosMu.Lock()
			videos = append(videos, dv)
			seenByRoot[rootID][dv.Node.ID] = true
			total := len(videos)
			videosMu.Unlock()
			m.setStatus(serverID, func(s *ScanStatus) {
				s.TotalDiscovered = total
				s.CurrentName = dv.Node.Name
			}, true, false)
		}); err != nil {
			walkErrMu.Lock()
			if walkErr == nil {
				walkErr = err
			}
			walkErrMu.Unlock()
			if errors.Is(err, ErrCircuitBroken) || errors.Is(err, context.Canceled) {
				break
			}
		}
	}

	if errors.Is(ctx.Err(), context.Canceled) {
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "canceled"
			s.Phase = "done"
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return context.Canceled
	}
	if errors.Is(walkErr, ErrCircuitBroken) || sched.IsTripped() {
		_ = m.Store.SaveIndex(serverID, idx)
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "paused"
			s.Phase = "done"
			s.Error = "触发风控熔断，扫描已暂停"
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return ErrCircuitBroken
	}

	// 仅对「确认在线」的根目录执行消失文件清理（保留 WatchStates）
	onlineSet := map[string]bool{}
	for _, r := range onlineRoots {
		onlineSet[r] = true
	}
	pruneVanishedFiles(idx, onlineSet, seenByRoot)

	// 阶段 3：增量指纹比对，过滤出需要识别的文件
	var toRecognize []discoveredVideo
	existingMatched := 0
	for _, dv := range videos {
		if !full && isUnchangedAndMatched(idx, dv.Node.ID, dv.Fingerprint) {
			existingMatched++
			// 顺手更新外挂字幕列表
			updateBindingSubs(idx, dv.Node.ID, dv.ExternalSubs)
			continue
		}
		toRecognize = append(toRecognize, dv)
	}

	m.setStatus(serverID, func(s *ScanStatus) {
		s.Phase = "clustering"
		s.TotalDiscovered = len(videos)
		s.ScannedFiles = existingMatched
		s.Matched = existingMatched
	}, true, true)

	if len(toRecognize) == 0 {
		_ = m.Store.SaveIndex(serverID, idx)
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "done"
			s.Phase = "done"
			s.Unmatched = len(idx.Unmatched)
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return nil
	}

	// 构造 FileNode 列表并聚类
	nodes := make([]FileNode, len(toRecognize))
	byID := make(map[string]discoveredVideo, len(toRecognize))
	for i, dv := range toRecognize {
		nodes[i] = dv.Node
		byID[dv.Node.ID] = dv
	}
	groups := ClusterFiles(nodes, rules)

	// 阶段 4：可选 AI 语义识别（always 模式 或 fallback 模式下低置信组）
	aiRec := m.AI
	if aiRec == nil && settings.AIMode != AIModeOff {
		aiRec = NewAIRecognizer(settings.AIModelOverride)
	}
	if aiRec != nil && settings.AIMode != AIModeOff {
		m.setStatus(serverID, func(s *ScanStatus) { s.Phase = "ai" }, true, false)
		m.enrichGroupsWithAI(ctx, sched, aiRec, settings.AIMode, groups)
	}

	// 阶段 5：TMDB 查询与整剧去重入库
	m.setStatus(serverID, func(s *ScanStatus) { s.Phase = "matching" }, true, true)

	processed := existingMatched
	matchedCount := existingMatched
	unmatchedCount := 0
	checkpointCounter := 0

	for _, grp := range groups {
		if ctx.Err() != nil {
			_ = m.Store.SaveIndex(serverID, idx)
			st := m.setStatus(serverID, func(s *ScanStatus) {
				s.State = "canceled"
				s.Phase = "done"
			}, false, true)
			m.emit("localmedia.scanFinished", st, true)
			return context.Canceled
		}
		if sched.IsTripped() {
			_ = m.Store.SaveIndex(serverID, idx)
			st := m.setStatus(serverID, func(s *ScanStatus) {
				s.State = "paused"
				s.Phase = "done"
				s.Error = "触发限流熔断，已保存阶段性进度"
			}, false, true)
			m.emit("localmedia.scanFinished", st, true)
			return ErrCircuitBroken
		}

		m.setStatus(serverID, func(s *ScanStatus) {
			s.CurrentName = grp.Title
			if s.CurrentName == "" && len(grp.Items) > 0 {
				s.CurrentName = grp.Items[0].Node.Name
			}
		}, true, false)

		okCount, failCount := m.matchAndBindGroup(ctx, sched, aiRec, settings.AIMode, idx, grp, byID)
		processed += len(grp.Items)
		matchedCount += okCount
		unmatchedCount += failCount
		checkpointCounter += len(grp.Items)

		m.setStatus(serverID, func(s *ScanStatus) {
			s.ScannedFiles = processed
			s.Matched = matchedCount
			s.Unmatched = len(idx.Unmatched)
		}, true, false)

		// 每处理 20 个文件做一次实时落盘断点续扫
		if checkpointCounter >= 20 {
			checkpointCounter = 0
			_ = m.Store.SaveIndex(serverID, idx)
		}
	}

	m.setStatus(serverID, func(s *ScanStatus) { s.Phase = "saving" }, true, false)
	if err := m.Store.SaveIndex(serverID, idx); err != nil {
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "error"
			s.Phase = "done"
			s.Error = err.Error()
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return err
	}

	st := m.setStatus(serverID, func(s *ScanStatus) {
		s.State = "done"
		s.Phase = "done"
		s.ScannedFiles = len(videos)
		s.Matched = matchedCount
		s.Unmatched = len(idx.Unmatched)
		s.CurrentName = ""
	}, false, true)
	m.emit("localmedia.scanFinished", st, true)
	return nil
}

func (m *ScanManager) walkRoot(
	ctx context.Context,
	fs MediaFS,
	sched *Scheduler,
	rules *CompiledRules,
	serverID, rootID string,
	onVideo func(discoveredVideo),
) error {
	var wg sync.WaitGroup
	var errMu sync.Mutex
	var firstErr error
	recordErr := func(err error) {
		if err == nil {
			return
		}
		errMu.Lock()
		if firstErr == nil {
			firstErr = err
		}
		errMu.Unlock()
	}

	var visit func(dirID string)
	visit = func(dirID string) {
		defer wg.Done()
		if ctx.Err() != nil || sched.IsTripped() {
			return
		}
		var children []FileNode
		err := sched.DoFS(ctx, func(c context.Context) error {
			var e error
			children, e = fs.ListDir(c, serverID, dirID)
			return e
		})
		if err != nil {
			if errors.Is(err, ErrCircuitBroken) || errors.Is(err, context.Canceled) {
				recordErr(err)
			}
			return
		}

		var dirVideos []FileNode
		var dirSubs []FileNode
		var subDirs []FileNode
		var localPoster, localBackdrop string

		for _, ch := range children {
			if ch.IsDir {
				lower := strings.ToLower(ch.Name)
				if lower == "subs" || lower == "subtitles" {
					// 扫描外挂字幕子目录（不递归深入视频）
					if fs.Capabilities().SupportsSubtitle {
						var subChildren []FileNode
						_ = sched.DoFS(ctx, func(c context.Context) error {
							var e error
							subChildren, e = fs.ListDir(c, serverID, ch.ID)
							return e
						})
						for _, sc := range subChildren {
							if !sc.IsDir && IsSubtitleFile(sc.Name) {
								dirSubs = append(dirSubs, sc)
							}
						}
					}
					continue
				}
				if rules.ShouldIgnoreDir(ch.Name) {
					continue
				}
				subDirs = append(subDirs, ch)
				continue
			}

			if IsVideoFile(ch.Name) {
				if !rules.ShouldIgnoreFile(ch.Name, ch.Size) {
					dirVideos = append(dirVideos, ch)
				}
				continue
			}
			if fs.Capabilities().SupportsSubtitle && IsSubtitleFile(ch.Name) {
				dirSubs = append(dirSubs, ch)
				continue
			}
			switch LocalArtworkKind(ch.Name) {
			case "poster":
				if localPoster == "" {
					localPoster = ch.RelPath
				}
			case "backdrop":
				if localBackdrop == "" {
					localBackdrop = ch.RelPath
				}
			}
		}

		for _, v := range dirVideos {
			matchedSubs := matchSubtitlesForVideo(v.Name, dirSubs)
			onVideo(discoveredVideo{
				RootID:        rootID,
				Node:          v,
				Fingerprint:   ComputeFingerprint(v.RelPath, v.Size, v.ModTime, v.ETag),
				ExternalSubs:  matchedSubs,
				LocalPoster:   localPoster,
				LocalBackdrop: localBackdrop,
			})
		}

		for _, sd := range subDirs {
			wg.Add(1)
			go visit(sd.ID)
		}
	}

	wg.Add(1)
	visit(rootID)
	wg.Wait()
	return firstErr
}

func matchSubtitlesForVideo(videoName string, subs []FileNode) []string {
	if len(subs) == 0 {
		return nil
	}
	vStem := strings.ToLower(strings.TrimSuffix(videoName, path.Ext(videoName)))
	var matched []string
	for _, s := range subs {
		sStem := strings.ToLower(strings.TrimSuffix(s.Name, path.Ext(s.Name)))
		if sStem == vStem || strings.HasPrefix(sStem, vStem+".") || strings.HasPrefix(sStem, vStem+"_") || strings.HasPrefix(sStem, vStem+"-") {
			matched = append(matched, s.RelPath)
		}
	}
	sort.Strings(matched)
	return matched
}

func (m *ScanManager) enrichGroupsWithAI(ctx context.Context, sched *Scheduler, aiRec *AIRecognizer, mode string, groups []ClusterGroup) {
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
			g.Title = tpl.Title
			if tpl.Year > 0 {
				g.Year = tpl.Year
			}
			if tpl.Season > 0 {
				for j := range g.Items {
					if g.Items[j].Season == 0 {
						g.Items[j].Season = tpl.Season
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
		return
	}
	relPaths := make([]string, len(pending))
	for i, p := range pending {
		relPaths[i] = p.relPath
	}
	var res map[int]AIRecognizeItem
	_ = sched.DoAPI(ctx, func(c context.Context) error {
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
		if it.MediaType == "tv" && it.Season > 0 {
			for j := range g.Items {
				if g.Items[j].Season == 0 {
					g.Items[j].Season = it.Season
				}
				if g.Items[j].Ep == 0 && len(g.Items) == 1 && it.Episode > 0 {
					g.Items[j].Ep = it.Episode
				}
			}
		}
		g.Confidence = it.Confidence
	}
}

func (m *ScanManager) matchAndBindGroup(
	ctx context.Context,
	sched *Scheduler,
	aiRec *AIRecognizer,
	aiMode string,
	idx *MediaIndex,
	grp ClusterGroup,
	byID map[string]discoveredVideo,
) (matched, unmatched int) {
	markUnmatched := func() (int, int) {
		for _, it := range grp.Items {
			dv := byID[it.Node.ID]
			fb := buildFileBinding(dv, it.Parsed)
			idx.Unmatched[fb.FileID] = &fb
			idx.FileMap[fb.FileID] = UnmatchedItemID(fb.FileID)
		}
		return 0, len(grp.Items)
	}

	mediaType := grp.MediaType
	tmdbID := grp.ExplicitTMDBID

	// 1. 显式 IMDB ID 反查
	if tmdbID == 0 && grp.ExplicitIMDBID != "" {
		var cand *MatchCandidate
		_ = sched.DoAPI(ctx, func(c context.Context) error {
			var err error
			cand, err = m.TMDB.FindByIMDB(c, grp.ExplicitIMDBID)
			return err
		})
		if cand != nil {
			tmdbID = cand.TMDBID
			mediaType = cand.MediaType
		}
	}

	// 2. TMDB 搜索与候选打分
	if tmdbID == 0 && strings.TrimSpace(grp.Title) != "" {
		searchKind := mediaType
		if searchKind != "movie" && searchKind != "tv" {
			searchKind = "all"
		}
		var cands []MatchCandidate
		_ = sched.DoAPI(ctx, func(c context.Context) error {
			var err error
			cands, err = m.TMDB.Search(c, grp.Title, searchKind, grp.Year)
			return err
		})
		best, ambiguous := PickBestCandidate(cands)

		// 若 fallback 模式且初次搜索失败或候选歧义过大，触发 AI 二次识别再查 TMDB
		if (best == nil || ambiguous) && aiRec != nil && aiMode == AIModeFallback && len(grp.Items) > 0 {
			var aiRes map[int]AIRecognizeItem
			_ = sched.DoAPI(ctx, func(c context.Context) error {
				var err error
				aiRes, err = aiRec.RecognizeBatch(c, []string{grp.Items[0].Node.RelPath})
				return err
			})
			if it, ok := aiRes[0]; ok && it.TMDBQuery != "" && it.TMDBQuery != grp.Title {
				var cands2 []MatchCandidate
				_ = sched.DoAPI(ctx, func(c context.Context) error {
					var err error
					cands2, err = m.TMDB.Search(c, it.TMDBQuery, it.MediaType, it.Year)
					return err
				})
				if b2, _ := PickBestCandidate(cands2); b2 != nil {
					best = b2
				}
			}
		}

		if best != nil {
			tmdbID = best.TMDBID
			mediaType = best.MediaType
		}
	}

	if tmdbID == 0 {
		return markUnmatched()
	}

	// 3. 拉取 TMDB 详情并入库（整剧去重）
	now := time.Now().Unix()
	if mediaType == "tv" {
		if err := m.bindTVGroup(ctx, sched, idx, tmdbID, grp, byID, now); err != nil {
			return markUnmatched()
		}
		return len(grp.Items), 0
	}
	if err := m.bindMovieGroup(ctx, sched, idx, tmdbID, grp, byID, now); err != nil {
		return markUnmatched()
	}
	return len(grp.Items), 0
}

func (m *ScanManager) bindMovieGroup(
	ctx context.Context,
	sched *Scheduler,
	idx *MediaIndex,
	tmdbID int64,
	grp ClusterGroup,
	byID map[string]discoveredVideo,
	now int64,
) error {
	itemID := MovieItemID(tmdbID)
	movie := idx.Movies[itemID]
	if movie == nil {
		var fetched *MovieItem
		err := sched.DoAPI(ctx, func(c context.Context) error {
			var e error
			fetched, e = m.TMDB.FetchMovieDetail(c, tmdbID)
			return e
		})
		if err != nil {
			return err
		}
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
	return nil
}

func (m *ScanManager) bindTVGroup(
	ctx context.Context,
	sched *Scheduler,
	idx *MediaIndex,
	tmdbID int64,
	grp ClusterGroup,
	byID map[string]discoveredVideo,
	now int64,
) error {
	seriesID := SeriesItemID(tmdbID)
	series := idx.Series[seriesID]
	if series == nil {
		var fetched *SeriesItem
		err := sched.DoAPI(ctx, func(c context.Context) error {
			var e error
			fetched, e = m.TMDB.FetchTVDetail(c, tmdbID)
			return e
		})
		if err != nil {
			return err
		}
		series = fetched
		series.AddedAt = now
		idx.Series[seriesID] = series
	}
	if series.Seasons == nil {
		series.Seasons = map[int]*SeasonItem{}
	}

	// 统计本组实际出现的季号，每季只拉 1 次 /tv/{id}/season/{n}
	seasonCache := map[int]*TMDBSeasonMeta{}
	for _, it := range grp.Items {
		sNum := it.Season
		if sNum <= 0 {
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

	for _, it := range grp.Items {
		dv := byID[it.Node.ID]
		sNum := it.Season
		if sNum <= 0 {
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

func buildFileBinding(dv discoveredVideo, pf ParsedFile) FileBinding {
	return FileBinding{
		FileID:       dv.Node.ID,
		RootID:       dv.RootID,
		RelPath:      dv.Node.RelPath,
		FileName:     dv.Node.Name,
		SizeBytes:    dv.Node.Size,
		ModTime:      dv.Node.ModTime,
		Fingerprint:  dv.Fingerprint,
		AddedAt:      time.Now().Unix(),
		ExternalSubs: dv.ExternalSubs,
		ParsedHeight: pf.ParsedHeight,
		ParsedRange:  pf.ParsedRange,
	}
}

func isUnchangedAndMatched(idx *MediaIndex, fileID, fp string) bool {
	itemID, ok := idx.FileMap[fileID]
	if !ok || strings.HasPrefix(itemID, "unmatched:") {
		return false
	}
	b := findBindingForReport(idx, itemID, fileID)
	return b != nil && b.Fingerprint == fp
}

func updateBindingSubs(idx *MediaIndex, fileID string, subs []string) {
	if len(subs) == 0 {
		return
	}
	if b := findBindingForReport(idx, idx.FileMap[fileID], fileID); b != nil {
		b.ExternalSubs = subs
	}
}

func pruneVanishedFiles(idx *MediaIndex, onlineRoots map[string]bool, seenByRoot map[string]map[string]bool) {
	isVanished := func(b FileBinding) bool {
		if !onlineRoots[b.RootID] {
			// 该文件所属根目录离线 → 绝不删除
			return false
		}
		return !seenByRoot[b.RootID][b.FileID]
	}

	for fid, u := range idx.Unmatched {
		if isVanished(*u) {
			delete(idx.Unmatched, fid)
			delete(idx.FileMap, fid)
		}
	}
	for mid, mov := range idx.Movies {
		kept := mov.Versions[:0]
		for _, v := range mov.Versions {
			if isVanished(v) {
				delete(idx.FileMap, v.FileID)
				continue
			}
			kept = append(kept, v)
		}
		if len(kept) == 0 {
			delete(idx.Movies, mid)
		} else {
			mov.Versions = kept
		}
	}
	for sid, ser := range idx.Series {
		for sNum, sn := range ser.Seasons {
			for eNum, ep := range sn.Episodes {
				kept := ep.Versions[:0]
				for _, v := range ep.Versions {
					if isVanished(v) {
						delete(idx.FileMap, v.FileID)
						continue
					}
					kept = append(kept, v)
				}
				if len(kept) == 0 {
					delete(sn.Episodes, eNum)
				} else {
					ep.Versions = kept
				}
			}
			if len(sn.Episodes) == 0 {
				delete(ser.Seasons, sNum)
			}
		}
		if len(ser.Seasons) == 0 {
			delete(idx.Series, sid)
		}
	}
}

func collectBindingsForRematch(idx *MediaIndex, targetID string, fileIDs []string) []FileBinding {
	seen := map[string]bool{}
	var out []FileBinding
	add := func(b FileBinding) {
		if b.FileID == "" || seen[b.FileID] {
			return
		}
		seen[b.FileID] = true
		out = append(out, b)
	}
	for _, fid := range fileIDs {
		if b := findBindingForReport(idx, "", fid); b != nil {
			add(*b)
		}
	}
	if len(out) > 0 || targetID == "" {
		return out
	}
	if strings.HasPrefix(targetID, "unmatched:") {
		fid := strings.TrimPrefix(targetID, "unmatched:")
		if u, ok := idx.Unmatched[fid]; ok {
			add(*u)
		}
		return out
	}
	if m, ok := idx.Movies[targetID]; ok {
		for _, v := range m.Versions {
			add(v)
		}
		return out
	}
	if s, ok := idx.Series[targetID]; ok {
		for _, sn := range s.Seasons {
			for _, ep := range sn.Episodes {
				for _, v := range ep.Versions {
					add(v)
				}
			}
		}
		return out
	}
	if ep := findEpisodeByID(idx, targetID); ep != nil {
		for _, v := range ep.Versions {
			add(v)
		}
	}
	return out
}

func removeFileBindingFromIndex(idx *MediaIndex, fileID string) {
	delete(idx.Unmatched, fileID)
	delete(idx.FileMap, fileID)
	for mid, mov := range idx.Movies {
		kept := mov.Versions[:0]
		for _, v := range mov.Versions {
			if v.FileID != fileID {
				kept = append(kept, v)
			}
		}
		if len(kept) == 0 {
			delete(idx.Movies, mid)
		} else {
			mov.Versions = kept
		}
	}
	for sid, ser := range idx.Series {
		for sNum, sn := range ser.Seasons {
			for eNum, ep := range sn.Episodes {
				kept := ep.Versions[:0]
				for _, v := range ep.Versions {
					if v.FileID != fileID {
						kept = append(kept, v)
					}
				}
				if len(kept) == 0 {
					delete(sn.Episodes, eNum)
				} else {
					ep.Versions = kept
				}
			}
			if len(sn.Episodes) == 0 {
				delete(ser.Seasons, sNum)
			}
		}
		if len(ser.Seasons) == 0 {
			delete(idx.Series, sid)
		}
	}
}
