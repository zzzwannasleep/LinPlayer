package localmedia

import (
	"context"
	"errors"
	"fmt"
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
	IndexUpdated    bool     `json:"index_updated,omitempty"`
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
	if m.ProgressThrottle > 0 {
		m.mu.Lock()
		now := time.Now()
		if !force {
			last := m.lastEmit[st.ServerID]
			if now.Sub(last) < m.ProgressThrottle {
				m.mu.Unlock()
				return
			}
		}
		m.lastEmit[st.ServerID] = now
		m.mu.Unlock()
	}
	mergeKey := ""
	if name == "localmedia.scanProgress" {
		if st.IndexUpdated {
			// 带 index_updated=true 的事件使用独立 mergeKey，防止被后续 index_updated=false 进度覆盖
			mergeKey = "localmedia.scanProgress:updated:" + st.ServerID
		} else {
			mergeKey = "localmedia.scanProgress:" + st.ServerID
		}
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

	scanCtx, scanCancel := context.WithCancel(ctx)
	defer scanCancel()

	sched := NewScheduler(settings.Threads, fs.Capabilities(), WithCircuitTripCallback(func(reason string) {
		scanCancel()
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
		if err := fs.ProbeRoot(scanCtx, serverID, r); err != nil {
			offlineRoots = append(offlineRoots, r)
			m.Store.MutateIndex(serverID, func(cur *MediaIndex) {
				cur.OfflineRoots[r] = time.Now().Unix()
			})
			continue
		}
		m.Store.MutateIndex(serverID, func(cur *MediaIndex) {
			delete(cur.OfflineRoots, r)
		})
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

	// 阶段 2 + 3 + 4 + 5：流式实时刮削（按小批边遍历、边聚类、多协程并发 AI/TMDB 匹配、边原子落盘推送）
	m.setStatus(serverID, func(s *ScanStatus) {
		s.Phase = "listing"
		s.OfflineRoots = offlineRoots
	}, true, true)

	aiRec := m.AI
	if aiRec == nil && settings.AIMode != AIModeOff {
		aiRec = NewAIRecognizer(settings.AIModelOverride)
	}

	var (
		seenByRoot = map[string]map[string]bool{}
		seenMu     sync.Mutex
		totalFound int
		totalMu    sync.Mutex
		walkErr    error
		walkErrMu  sync.Mutex
	)
	for _, r := range onlineRoots {
		seenByRoot[r] = map[string]bool{}
	}

	dirCh := make(chan []discoveredVideo, 64)

	var (
		progressMu     sync.Mutex
		processed      int
		matchedCount   int
		consumerStatus string
		scanErrMsg     string
		consumerWg     sync.WaitGroup
	)
	recordScanErr := func(err error) {
		msg := formatScanError(err)
		if msg == "" {
			return
		}
		progressMu.Lock()
		if scanErrMsg == "" {
			scanErrMsg = msg
		}
		progressMu.Unlock()
	}

	workerCount := sched.APIConcurrency()
	if workerCount < 1 {
		workerCount = 1
	}
	for w := 0; w < workerCount; w++ {
		consumerWg.Add(1)
		go func() {
			defer consumerWg.Done()
			for batch := range dirCh {
				if ctx.Err() != nil {
					progressMu.Lock()
					if consumerStatus == "" {
						consumerStatus = "canceled"
					}
					progressMu.Unlock()
					return
				}
				if sched.IsTripped() {
					progressMu.Lock()
					consumerStatus = "paused"
					progressMu.Unlock()
					return
				}
				if len(batch) == 0 {
					continue
				}

				// 增量指纹比对：跳过未变更且已识别的文件
				var toRecognize []discoveredVideo
				batchUnchanged := 0
				unmatchedSnapshot := 0
				m.Store.MutateIndex(serverID, func(cur *MediaIndex) {
					for _, dv := range batch {
						if !full && isUnchangedAndMatched(cur, dv.Node.ID, dv.Fingerprint) {
							batchUnchanged++
							updateBindingSubs(cur, dv.Node.ID, dv.ExternalSubs)
							continue
						}
						toRecognize = append(toRecognize, dv)
					}
					unmatchedSnapshot = len(cur.Unmatched)
				})
				if batchUnchanged > 0 {
					progressMu.Lock()
					processed += batchUnchanged
					matchedCount += batchUnchanged
					p, mc, errMsg := processed, matchedCount, scanErrMsg
					progressMu.Unlock()
					m.setStatus(serverID, func(s *ScanStatus) {
						s.ScannedFiles = p
						s.Matched = mc
						s.Unmatched = unmatchedSnapshot
						if errMsg != "" && s.Error == "" {
							s.Error = errMsg
						}
						s.IndexUpdated = false
					}, true, false)
				}
				if len(toRecognize) == 0 {
					continue
				}

				// 本批即时聚类 + 可选 AI + TMDB 匹配 + 实时原子落盘
				nodes := make([]FileNode, len(toRecognize))
				byID := make(map[string]discoveredVideo, len(toRecognize))
				for i, dv := range toRecognize {
					nodes[i] = dv.Node
					byID[dv.Node.ID] = dv
				}
				groups := ClusterFiles(nodes, rules)

				if aiRec != nil && settings.AIMode != AIModeOff {
					m.setStatus(serverID, func(s *ScanStatus) {
						s.Phase = "ai"
						s.IndexUpdated = false
					}, true, false)
					if aiErr := m.enrichGroupsWithAI(scanCtx, sched, aiRec, settings.AIMode, groups); aiErr != nil {
						recordScanErr(aiErr)
					}
				}

				m.setStatus(serverID, func(s *ScanStatus) {
					s.Phase = "matching"
					s.IndexUpdated = false
				}, true, false)

				for _, grp := range groups {
					if ctx.Err() != nil {
						progressMu.Lock()
						if consumerStatus == "" {
							consumerStatus = "canceled"
						}
						progressMu.Unlock()
						_ = m.Store.SaveIndex(serverID, idx)
						return
					}
					if sched.IsTripped() {
						progressMu.Lock()
						consumerStatus = "paused"
						progressMu.Unlock()
						_ = m.Store.SaveIndex(serverID, idx)
						return
					}

					curName := grp.Title
					if curName == "" && len(grp.Items) > 0 {
						curName = grp.Items[0].Node.Name
					}
					m.setStatus(serverID, func(s *ScanStatus) {
						s.CurrentName = curName
						s.IndexUpdated = false
					}, true, false)

					okCount, _, matchErr := m.matchAndBindGroup(scanCtx, sched, aiRec, settings.AIMode, serverID, grp, byID)
					recordScanErr(matchErr)

					// 扫到即原子落盘，让前端海报墙实时可见、立即可播
					_ = m.Store.SaveIndex(serverID, idx)

					var uCount int
					m.Store.WithReadIndex(serverID, func(cur *MediaIndex) {
						uCount = len(cur.Unmatched)
					})
					progressMu.Lock()
					processed += len(grp.Items)
					matchedCount += okCount
					p, mc, errMsg := processed, matchedCount, scanErrMsg
					progressMu.Unlock()

					m.setStatus(serverID, func(s *ScanStatus) {
						s.ScannedFiles = p
						s.Matched = mc
						s.Unmatched = uCount
						if errMsg != "" {
							s.Error = errMsg
						}
						s.IndexUpdated = okCount > 0
					}, true, okCount > 0)
				}
			}
		}()
	}

	for _, rootID := range onlineRoots {
		if scanCtx.Err() != nil || sched.IsTripped() {
			break
		}
		if err := m.walkRootBatch(scanCtx, fs, sched, rules, serverID, rootID, func(batch []discoveredVideo) {
			if len(batch) == 0 {
				return
			}
			seenMu.Lock()
			for _, dv := range batch {
				seenByRoot[rootID][dv.Node.ID] = true
			}
			seenMu.Unlock()

			totalMu.Lock()
			totalFound += len(batch)
			total := totalFound
			totalMu.Unlock()

			m.setStatus(serverID, func(s *ScanStatus) {
				s.TotalDiscovered = total
				s.CurrentName = batch[0].Node.Name
				s.IndexUpdated = false
			}, true, false)

			select {
			case dirCh <- batch:
			case <-scanCtx.Done():
			}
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
	close(dirCh)
	consumerWg.Wait()

	if errors.Is(ctx.Err(), context.Canceled) || consumerStatus == "canceled" {
		_ = m.Store.SaveIndex(serverID, idx)
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "canceled"
			s.Phase = "done"
			s.IndexUpdated = false
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return context.Canceled
	}
	if errors.Is(walkErr, ErrCircuitBroken) || sched.IsTripped() || consumerStatus == "paused" {
		_ = m.Store.SaveIndex(serverID, idx)
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "paused"
			s.Phase = "done"
			s.Error = "触发风控熔断，扫描已暂停"
			s.IndexUpdated = false
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return ErrCircuitBroken
	}

	// 仅对「确认在线」的根目录执行消失文件清理（保留 WatchStates）
	onlineSet := map[string]bool{}
	for _, r := range onlineRoots {
		onlineSet[r] = true
	}
	m.Store.MutateIndex(serverID, func(cur *MediaIndex) {
		pruneVanishedFiles(cur, onlineSet, seenByRoot)
	})

	m.setStatus(serverID, func(s *ScanStatus) {
		s.Phase = "saving"
		s.IndexUpdated = false
	}, true, false)
	if err := m.Store.SaveIndex(serverID, idx); err != nil {
		st := m.setStatus(serverID, func(s *ScanStatus) {
			s.State = "error"
			s.Phase = "done"
			s.Error = err.Error()
			s.IndexUpdated = false
		}, false, true)
		m.emit("localmedia.scanFinished", st, true)
		return err
	}

	var finalUnmatched int
	m.Store.WithReadIndex(serverID, func(cur *MediaIndex) {
		finalUnmatched = len(cur.Unmatched)
	})
	st := m.setStatus(serverID, func(s *ScanStatus) {
		s.State = "done"
		s.Phase = "done"
		s.TotalDiscovered = totalFound
		s.ScannedFiles = totalFound
		s.Matched = matchedCount
		s.Unmatched = finalUnmatched
		s.CurrentName = ""
		if scanErrMsg != "" {
			s.Error = scanErrMsg
		}
		s.IndexUpdated = true
	}, false, true)
	m.emit("localmedia.scanFinished", st, true)
	return nil
}
