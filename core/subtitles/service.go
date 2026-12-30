package subtitles

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"net/http/cookiejar"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"linplayer/core/httpx"
	"linplayer/core/paths"
)

type downloadedRecord struct {
	LocalPath string
	Ext       string
	Title     string
	Lang      string
	SHA256    string
}

type sessionState struct {
	hits      map[string]SubtitleHit
	byURL     map[string]downloadedRecord
	bySHA256  map[string]downloadedRecord
	updatedAt time.Time
}

type pendingChallenge struct {
	ID          string
	Source      string
	Kind        string
	Mirror      string
	SubmitURL   string
	DownURL     string
	SID         string
	SessionID   string
	PendingHit  *SubtitleHit
	FallbackURL string
	CreatedAt   time.Time
}

type persistedCookie struct {
	Origin  string `json:"origin"`
	Name    string `json:"name"`
	Value   string `json:"value"`
	Path    string `json:"path,omitempty"`
	Domain  string `json:"domain,omitempty"`
	Expires int64  `json:"expires,omitempty"`
	Secure  bool   `json:"secure,omitempty"`
}

type verifyRecord struct {
	State      string `json:"state"`
	VerifiedAt int64  `json:"verified_at,omitempty"`
	Mirror     string `json:"mirror,omitempty"`
}

type persistedState struct {
	Cookies      []persistedCookie       `json:"cookies"`
	VerifyStates map[string]verifyRecord `json:"verify_states"`
}

// Service 在线字幕统一编排服务：聚合搜索、会话去重、临时文件生命周期与 Cookie 持久化。
type Service struct {
	apiClient *http.Client
	jar       *cookiejar.Jar
	jarClient *http.Client

	cacheRoot string

	mu                 sync.RWMutex
	sessions           map[string]*sessionState
	challenges         map[string]pendingChallenge
	verifyStates       map[string]verifyRecord
	cookieOrigins      map[string]bool
	activeSubHDMirror  string
	activeZimukuMirror string
	osJWT              string
	osJWTUser          string
	osJWTExp           time.Time

	idSeq atomic.Uint64

	// 测试注入钩子（生产为空，走默认上游地址）。
	xunleiSearchBase      string
	xunleiCIDBase         string
	xunleiAllowedHost     string
	assrtBase             string
	openSubtitlesBase     string
	shooterURL            string
	subHDMirrorsOverride  []string
	zimukuMirrorsOverride []string
}

var (
	defaultOnce sync.Once
	defaultSvc  *Service
)

// DefaultService 返回全局单例在线字幕服务。
func DefaultService() *Service {
	defaultOnce.Do(func() {
		defaultSvc = NewService("")
	})
	return defaultSvc
}

// NewService 创建在线字幕服务实例。cacheRoot 为空时默认使用 <CacheDir>/subtitles。
func NewService(cacheRoot string) *Service {
	jar, _ := cookiejar.New(nil)
	tr := httpx.ProxyTransport()
	apiCli := &http.Client{
		Transport: tr,
		Timeout:   25 * time.Second,
	}
	jarCli := &http.Client{
		Transport: tr,
		Jar:       jar,
		Timeout:   25 * time.Second,
	}
	s := &Service{
		apiClient:     apiCli,
		jar:           jar,
		jarClient:     jarCli,
		cacheRoot:     cacheRoot,
		sessions:      make(map[string]*sessionState),
		challenges:    make(map[string]pendingChallenge),
		verifyStates:  make(map[string]verifyRecord),
		cookieOrigins: make(map[string]bool),
	}
	s.loadCookies()
	return s
}

func (s *Service) rootDir() string {
	if s.cacheRoot != "" {
		return s.cacheRoot
	}
	return filepath.Join(paths.CacheDir(), "subtitles")
}

func (s *Service) cookiesFilePath() string {
	return filepath.Join(s.rootDir(), "cookies.json")
}

func (s *Service) nextID(prefix string) string {
	n := s.idSeq.Add(1)
	return fmt.Sprintf("%s_%d_%d", prefix, time.Now().UnixNano(), n)
}

func (s *Service) getOrCreateSession(sessionID string) (string, *sessionState) {
	sid := sanitizeSessionID(sessionID)
	s.mu.Lock()
	defer s.mu.Unlock()
	st, ok := s.sessions[sid]
	if !ok {
		st = &sessionState{
			hits:     make(map[string]SubtitleHit),
			byURL:    make(map[string]downloadedRecord),
			bySHA256: make(map[string]downloadedRecord),
		}
		s.sessions[sid] = st
	}
	st.updatedAt = time.Now()
	return sid, st
}

func sanitizeSessionID(raw string) string {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return "default"
	}
	var b strings.Builder
	for _, r := range raw {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_' {
			b.WriteRune(r)
		} else {
			b.WriteByte('_')
		}
	}
	out := b.String()
	if len(out) > 64 {
		out = out[:64]
	}
	if out == "" {
		return "default"
	}
	return out
}

// Search 执行在线字幕搜索（支持 "all" 聚合免验证源或单源搜索）。
func (s *Service) Search(ctx context.Context, cfg Config, req SearchRequest) (SearchResponse, error) {
	source := strings.ToLower(strings.TrimSpace(req.Source))
	if source == "" {
		source = SourceAll
	}
	queries := collectSearchQueries(req)
	titles := strings.Join(queries, "|")
	primaryQuery := ""
	if len(queries) > 0 {
		primaryQuery = queries[0]
	}

	season, episode := req.Season, req.Episode
	if !req.IsMovie && (season <= 0 || episode <= 0) && primaryQuery != "" {
		_, ps, pe := ParseQuery(primaryQuery, false)
		if season <= 0 {
			season = ps
		}
		if episode <= 0 {
			episode = pe
		}
	}

	if source == SourceAll {
		return s.searchAll(ctx, cfg, req, queries, titles, season, episode)
	}
	return s.searchSingle(ctx, cfg, source, req, queries, titles, season, episode)
}

func collectSearchQueries(req SearchRequest) []string {
	var out []string
	seen := make(map[string]bool)
	add := func(raw string) {
		for _, part := range strings.Split(raw, "|") {
			p := strings.TrimSpace(part)
			if p == "" {
				continue
			}
			k := strings.ToLower(p)
			if !seen[k] {
				seen[k] = true
				out = append(out, p)
			}
		}
	}
	add(req.Query)
	for _, a := range req.Aliases {
		add(a)
	}
	if len(out) == 0 && req.FileName != "" {
		for _, a := range BuildSearchAliases("", "", req.FileName, req.IsMovie) {
			add(a)
		}
	}
	if len(out) > 3 {
		out = out[:3]
	}
	return out
}

func (s *Service) isSourceEnabled(cfg Config, id string) bool {
	for _, e := range cfg.EnabledSources {
		if e == id {
			return true
		}
	}
	return false
}

func (s *Service) searchAll(ctx context.Context, cfg Config, req SearchRequest, queries []string, titles string, season, episode int) (SearchResponse, error) {
	var targets []string
	if s.isSourceEnabled(cfg, SourceXunlei) {
		targets = append(targets, SourceXunlei)
	}
	if s.isSourceEnabled(cfg, SourceAssrt) {
		targets = append(targets, SourceAssrt)
	}
	if s.isSourceEnabled(cfg, SourceOpenSubtitles) && strings.TrimSpace(cfg.OpenSubtitlesAPIKey) != "" {
		targets = append(targets, SourceOpenSubtitles)
	}
	if s.isSourceEnabled(cfg, SourceShooter) && strings.TrimSpace(req.LocalPath) != "" && !strings.Contains(req.LocalPath, "://") {
		targets = append(targets, SourceShooter)
	}
	if len(targets) == 0 {
		return SearchResponse{Hits: []SubtitleHit{}, Message: "当前没有已启用的免验证字幕源"}, nil
	}

	type partRes struct {
		hits []SubtitleHit
		err  error
	}
	results := make([]partRes, len(targets))
	var wg sync.WaitGroup
	for i, src := range targets {
		wg.Add(1)
		go func(idx int, sourceID string) {
			defer wg.Done()
			res, err := s.searchSingle(ctx, cfg, sourceID, req, queries, titles, season, episode)
			results[idx] = partRes{hits: res.Hits, err: err}
		}(i, src)
	}
	wg.Wait()

	var merged []SubtitleHit
	var errMsgs []string
	seen := make(map[string]bool)
	for _, r := range results {
		if r.err != nil {
			errMsgs = append(errMsgs, r.err.Error())
		}
		for _, h := range r.hits {
			k := h.Source + "\x00" + strings.ToLower(h.Title) + "\x00" + h.LangLabel
			if seen[k] {
				continue
			}
			seen[k] = true
			merged = append(merged, h)
		}
	}

	// 聚合结果排序：直接可下载 > 需展开，同版优先，简中/双语优先。
	sort.SliceStable(merged, func(i, j int) bool {
		return aggregateRank(merged[i]) < aggregateRank(merged[j])
	})

	msg := ""
	if len(merged) == 0 && len(errMsgs) > 0 {
		msg = strings.Join(errMsgs, "；")
	}
	if merged == nil {
		merged = []SubtitleHit{}
	}
	return SearchResponse{Hits: merged, Message: msg}, nil
}

func aggregateRank(h SubtitleHit) int {
	score := 0
	if h.Action != ActionDownload {
		score += 1000
	}
	if !h.ExactMatch {
		score += 100
	}
	switch {
	case strings.Contains(h.LangLabel, "简中") && strings.Contains(h.LangLabel, "+"):
		score += 0
	case strings.Contains(h.LangLabel, "简中"):
		score += 10
	case strings.Contains(h.LangLabel, "繁中") || strings.Contains(h.LangLabel, "中文"):
		score += 20
	default:
		score += 40
	}
	return score
}

func (s *Service) searchSingle(ctx context.Context, cfg Config, source string, req SearchRequest, queries []string, titles string, season, episode int) (SearchResponse, error) {
	primaryQuery := ""
	if len(queries) > 0 {
		primaryQuery = queries[0]
	}

	var rawHits []SubtitleHit
	var challenge *SubtitleChallenge
	var err error

	switch source {
	case SourceXunlei:
		for _, q := range queries {
			list, e := s.searchXunlei(ctx, req, q)
			if e != nil && err == nil {
				err = e
			}
			rawHits = append(rawHits, list...)
		}
	case SourceAssrt:
		rawHits, err = s.searchAssrt(ctx, cfg, primaryQuery)
	case SourceOpenSubtitles:
		rawHits, err = s.searchOpenSubtitles(ctx, cfg, req, primaryQuery)
	case SourceShooter:
		rawHits, err = s.searchShooter(ctx, req)
	case SourceSubHD:
		rawHits, err = s.searchSubHD(ctx, cfg, primaryQuery)
	case SourceZimuku:
		rawHits, challenge, err = s.searchZimuku(ctx, cfg, primaryQuery, req.SessionID)
	default:
		return SearchResponse{Hits: []SubtitleHit{}}, fmt.Errorf("未知字幕源: %s", source)
	}

	if challenge != nil {
		return SearchResponse{Hits: []SubtitleHit{}, Challenge: challenge, Message: challenge.Hint}, nil
	}
	if len(rawHits) == 0 && err != nil {
		return SearchResponse{Hits: []SubtitleHit{}, Message: err.Error()}, err
	}

	// 将可直下结果过 PR #71 匹配与时长筛选；需展开的影片/目录节点直接保留。
	var downloadable, expandable []SubtitleHit
	for _, h := range rawHits {
		h.season = season
		h.episode = episode
		h.titles = titles
		h.fileName = req.FileName
		if h.Action == ActionDownload {
			downloadable = append(downloadable, h)
		} else {
			expandable = append(expandable, h)
		}
	}

	if len(downloadable) > 0 && source != SourceShooter {
		baseTitle, _, _ := ParseQuery(primaryQuery, req.IsMovie)
		downloadable = FilterKind(downloadable, req.IsMovie, !req.IsMovie && episode > 0, baseTitle, titles)
		if req.IsMovie {
			downloadable = PreferComplete(downloadable, float64(req.DurationMs)/1000.0)
		} else if episode > 0 {
			downloadable = PreferComplete(downloadable, float64(req.DurationMs)/1000.0)
			if season <= 0 {
				season = 1
			}
			filtered := FilterEpisodes(downloadable, season, episode, titles, req.FileName)
			if len(filtered) > 0 {
				downloadable = filtered
			}
		}
	}

	combined := append(downloadable, expandable...)
	_, sess := s.getOrCreateSession(req.SessionID)
	s.mu.Lock()
	for i := range combined {
		EnrichHit(&combined[i], primaryQuery, titles, req.FileName, req.IsMovie)
		combined[i].ID = s.nextID("hit")
		sess.hits[combined[i].ID] = combined[i]
	}
	s.mu.Unlock()

	if combined == nil {
		combined = []SubtitleHit{}
	}
	return SearchResponse{Hits: combined}, nil
}

func (s *Service) lookupHit(sessionID, hitID string) (SubtitleHit, string, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	sid := sanitizeSessionID(sessionID)
	if st, ok := s.sessions[sid]; ok {
		if h, found := st.hits[hitID]; found {
			return h, sid, true
		}
	}
	for k, st := range s.sessions {
		if h, found := st.hits[hitID]; found {
			return h, k, true
		}
	}
	return SubtitleHit{}, sid, false
}

// Expand 展开影片页、Assrt filelist 或多文件压缩包。
func (s *Service) Expand(ctx context.Context, cfg Config, req ExpandRequest) (ExpandResponse, error) {
	hit, sid, ok := s.lookupHit(req.SessionID, req.HitID)
	if !ok {
		return ExpandResponse{Hits: []SubtitleHit{}}, errors.New("未找到对应的字幕条目，请重新搜索")
	}
	src := hit.Source
	if req.Source != "" {
		src = strings.ToLower(strings.TrimSpace(req.Source))
	}

	var children []SubtitleHit
	var challenge *SubtitleChallenge
	var err error

	switch src {
	case SourceAssrt:
		children, err = s.expandAssrt(ctx, cfg, hit)
	case SourceSubHD:
		children, err = s.expandSubHD(ctx, cfg, hit)
	case SourceZimuku:
		children, challenge, err = s.expandZimuku(ctx, cfg, hit, sid)
	default:
		return ExpandResponse{Hits: []SubtitleHit{}}, fmt.Errorf("字幕源 %s 不支持展开操作", src)
	}

	if challenge != nil {
		return ExpandResponse{Hits: []SubtitleHit{}, Challenge: challenge, Message: challenge.Hint}, nil
	}
	if err != nil {
		return ExpandResponse{Hits: []SubtitleHit{}, Message: err.Error()}, err
	}

	_, sess := s.getOrCreateSession(sid)
	s.mu.Lock()
	for i := range children {
		EnrichHit(&children[i], hit.titles, hit.titles, hit.fileName, hit.episode == 0)
		children[i].ID = s.nextID("hit")
		sess.hits[children[i].ID] = children[i]
	}
	s.mu.Unlock()

	if children == nil {
		children = []SubtitleHit{}
	}
	return ExpandResponse{Hits: children}, nil
}

// Download 下载、解包、校验并落盘指定字幕条目。
func (s *Service) Download(ctx context.Context, cfg Config, req DownloadRequest) (DownloadResult, error) {
	hit, sid, ok := s.lookupHit(req.SessionID, req.HitID)
	if !ok {
		return DownloadResult{}, errors.New("未找到对应的字幕条目，请重新搜索")
	}

	// 情况 1：用户从已下载的多文件压缩包中指定了某个内部字幕条目。
	if hit.archivePath != "" && hit.archiveEntry != "" {
		return s.extractCachedArchiveEntry(hit, sid)
	}

	var note string
	switch hit.Source {
	case SourceOpenSubtitles:
		dlURL, n, err := s.resolveOpenSubtitlesDownload(ctx, cfg, hit)
		if err != nil {
			return DownloadResult{}, err
		}
		hit.rawURL = dlURL
		note = n
	case SourceSubHD:
		dlURL, ch, err := s.resolveSubHDDownload(ctx, cfg, hit, sid)
		if err != nil {
			return DownloadResult{}, err
		}
		if ch != nil {
			return DownloadResult{Status: "challenge", Challenge: ch, Message: ch.Hint}, nil
		}
		hit.rawURL = dlURL
	case SourceZimuku:
		dlURL, ref, ch, err := s.resolveZimukuDownload(ctx, cfg, hit, sid)
		if err != nil {
			return DownloadResult{}, err
		}
		if ch != nil {
			return DownloadResult{Status: "challenge", Challenge: ch, Message: ch.Hint}, nil
		}
		hit.rawURL = dlURL
		hit.referer = ref
	}

	res, err := s.downloadDirectHit(ctx, hit, sid)
	if err != nil {
		return DownloadResult{}, err
	}
	if note != "" && res.Message == "" {
		res.Message = note
	}
	return res, nil
}

func (s *Service) downloadDirectHit(ctx context.Context, hit SubtitleHit, sessionID string) (DownloadResult, error) {
	if strings.TrimSpace(hit.rawURL) == "" {
		return DownloadResult{}, errors.New("缺少字幕下载地址")
	}
	sid, sess := s.getOrCreateSession(sessionID)

	// 会话 URL 去重。
	s.mu.RLock()
	if rec, exists := sess.byURL[hit.rawURL]; exists {
		if _, statErr := os.Stat(rec.LocalPath); statErr == nil {
			s.mu.RUnlock()
			return DownloadResult{
				Status:    "duplicate",
				LocalPath: rec.LocalPath,
				Ext:       rec.Ext,
				Title:     rec.Title,
				Lang:      rec.Lang,
				SHA256:    rec.SHA256,
				Message:   "该字幕已在本会话加载",
			}, nil
		}
	}
	s.mu.RUnlock()

	cli := s.apiClient
	hdr := make(http.Header)
	if hit.Source == SourceSubHD || hit.Source == SourceZimuku {
		cli = s.jarClient
		hdr = subHDBrowserHeaders(hit.referer)
	}
	if hit.referer != "" {
		hdr.Set("Referer", hit.referer)
	}

	rawBytes, status, err := s.httpGetBytes(ctx, cli, hit.rawURL, hdr, MaxArchiveBytes)
	if err != nil {
		return DownloadResult{}, err
	}
	if status < 200 || status >= 300 {
		return DownloadResult{}, fmt.Errorf("字幕下载失败 (HTTP %d)", status)
	}

	var (
		subBytes     []byte
		subExt       string
		subTitle     = hit.Title
		archiveFiles []SubtitleHit
	)

	if archFmt := DetectArchiveFormat(hit.Title, rawBytes); archFmt != "" {
		entries, err := ExtractArchiveSubtitles(archFmt, rawBytes)
		if err != nil {
			return DownloadResult{}, err
		}
		bestIdx, ordered := PickBestArchiveEntry(entries, hit.season, hit.episode, hit.titles, hit.fileName)
		best := ordered[bestIdx]
		subBytes = best.Data
		subExt = best.Ext
		subTitle = path.Base(best.Name)

		// 若压缩包内含多个字幕文件，落盘原压缩包到会话缓存并返回可切换列表。
		if len(ordered) > 1 {
			archDir := filepath.Join(s.rootDir(), sid, "archives")
			if os.MkdirAll(archDir, 0o755) == nil {
				archSum := sha256.Sum256(rawBytes)
				archPath := filepath.Join(archDir, hex.EncodeToString(archSum[:6])+"."+archFmt)
				if os.WriteFile(archPath, rawBytes, 0o644) == nil {
					s.mu.Lock()
					for _, e := range ordered {
						child := SubtitleHit{
							ID:           s.nextID("arc"),
							Source:       hit.Source,
							Title:        path.Base(e.Name),
							Lang:         hit.Lang,
							Ext:          e.Ext,
							Action:       ActionDownload,
							archivePath:  archPath,
							archiveEntry: e.Name,
							season:       hit.season,
							episode:      hit.episode,
							titles:       hit.titles,
							fileName:     hit.fileName,
						}
						EnrichHit(&child, hit.titles, hit.titles, hit.fileName, hit.episode == 0)
						sess.hits[child.ID] = child
						archiveFiles = append(archiveFiles, child)
					}
					s.mu.Unlock()
				}
			}
		}
	} else {
		if len(rawBytes) > MaxSubtitleFileBytes {
			return DownloadResult{}, errors.New("字幕文件过大（超过 5 MiB）")
		}
		if !HasValidCues(rawBytes) {
			return DownloadResult{}, errors.New("字幕格式无效或为错误页面，请更换版本")
		}
		subBytes = rawBytes
		subExt = DetectSubtitleExt(hit.Title, rawBytes)
	}

	return s.persistSubtitleBytes(sid, sess, hit.rawURL, subTitle, hit.LangLabel, subExt, subBytes, archiveFiles)
}

func (s *Service) extractCachedArchiveEntry(hit SubtitleHit, sessionID string) (DownloadResult, error) {
	rawBytes, err := os.ReadFile(hit.archivePath)
	if err != nil {
		return DownloadResult{}, fmt.Errorf("读取缓存压缩包失败: %w", err)
	}
	archFmt := DetectArchiveFormat(hit.archivePath, rawBytes)
	entries, err := ExtractArchiveSubtitles(archFmt, rawBytes)
	if err != nil {
		return DownloadResult{}, err
	}
	sid, sess := s.getOrCreateSession(sessionID)
	for _, e := range entries {
		if e.Name == hit.archiveEntry {
			return s.persistSubtitleBytes(sid, sess, "", path.Base(e.Name), hit.LangLabel, e.Ext, e.Data, nil)
		}
	}
	return DownloadResult{}, errors.New("压缩包内未找到指定字幕文件")
}

func (s *Service) persistSubtitleBytes(sid string, sess *sessionState, srcURL, title, lang, ext string, data []byte, archiveFiles []SubtitleHit) (DownloadResult, error) {
	sum := sha256.Sum256(data)
	shaHex := hex.EncodeToString(sum[:])

	// 会话 SHA256 内容去重。
	s.mu.RLock()
	if rec, exists := sess.bySHA256[shaHex]; exists {
		if _, statErr := os.Stat(rec.LocalPath); statErr == nil {
			s.mu.RUnlock()
			return DownloadResult{
				Status:       "duplicate",
				LocalPath:    rec.LocalPath,
				Ext:          rec.Ext,
				Title:        rec.Title,
				Lang:         rec.Lang,
				SHA256:       rec.SHA256,
				ArchiveFiles: archiveFiles,
				Message:      "相同内容的字幕已在本会话加载",
			}, nil
		}
	}
	s.mu.RUnlock()

	sessionDir := filepath.Join(s.rootDir(), sid)
	if err := os.MkdirAll(sessionDir, 0o755); err != nil {
		return DownloadResult{}, fmt.Errorf("创建字幕缓存目录失败: %w", err)
	}
	if !IsSubtitleExt(ext) {
		ext = "srt"
	}
	outPath := filepath.Join(sessionDir, shaHex[:12]+"."+ext)
	if err := os.WriteFile(outPath, data, 0o644); err != nil {
		return DownloadResult{}, fmt.Errorf("写入字幕缓存文件失败: %w", err)
	}

	rec := downloadedRecord{
		LocalPath: outPath,
		Ext:       ext,
		Title:     title,
		Lang:      lang,
		SHA256:    shaHex,
	}
	s.mu.Lock()
	sess.bySHA256[shaHex] = rec
	if srcURL != "" {
		sess.byURL[srcURL] = rec
	}
	s.mu.Unlock()

	return DownloadResult{
		Status:       "ok",
		LocalPath:    outPath,
		Ext:          ext,
		Title:        title,
		Lang:         lang,
		SHA256:       shaHex,
		ArchiveFiles: archiveFiles,
	}, nil
}

// BeginVerify 供设置页提前验证 SubHD / Zimuku 或刷新验证码。
func (s *Service) BeginVerify(ctx context.Context, cfg Config, req BeginVerifyRequest) (BeginVerifyResponse, error) {
	src := strings.ToLower(strings.TrimSpace(req.Source))
	switch src {
	case SourceSubHD:
		return s.beginSubHDVerify(ctx, cfg)
	case SourceZimuku:
		return s.beginZimukuVerify(ctx, cfg, req.Refresh)
	default:
		return BeginVerifyResponse{}, fmt.Errorf("字幕源 %s 不需要人工验证", src)
	}
}

// VerifyChallenge 提交用户输入的验证码并续跑挂起操作。
func (s *Service) VerifyChallenge(ctx context.Context, cfg Config, req VerifyRequest) (VerifyResult, error) {
	s.mu.RLock()
	pc, ok := s.challenges[strings.TrimSpace(req.ChallengeID)]
	s.mu.RUnlock()
	if !ok {
		return VerifyResult{OK: false, Message: "验证会话已过期，请重新触发验证"}, nil
	}

	var res VerifyResult
	var err error
	switch pc.Source {
	case SourceSubHD:
		res, err = s.verifySubHDChallenge(ctx, cfg, pc, req.Code)
	case SourceZimuku:
		res, err = s.verifyZimukuChallenge(ctx, cfg, pc, req.Code)
	default:
		return VerifyResult{OK: false, Message: "未知验证来源"}, nil
	}
	if res.OK {
		s.mu.Lock()
		delete(s.challenges, pc.ID)
		s.mu.Unlock()
	}
	return res, err
}

// Cleanup 清理指定会话目录或全部缓存会话目录（保留 cookies.json）。
func (s *Service) Cleanup(req CleanupRequest) CleanupResponse {
	removed := 0
	if strings.TrimSpace(req.SessionID) != "" {
		sid := sanitizeSessionID(req.SessionID)
		dir := filepath.Join(s.rootDir(), sid)
		removed = countFiles(dir)
		_ = os.RemoveAll(dir)
		s.mu.Lock()
		delete(s.sessions, sid)
		s.mu.Unlock()
		return CleanupResponse{RemovedFiles: removed}
	}

	entries, err := os.ReadDir(s.rootDir())
	if err != nil {
		return CleanupResponse{RemovedFiles: 0}
	}
	for _, e := range entries {
		if !e.IsDir() {
			continue // 保留 cookies.json
		}
		dir := filepath.Join(s.rootDir(), e.Name())
		removed += countFiles(dir)
		_ = os.RemoveAll(dir)
	}
	s.mu.Lock()
	s.sessions = make(map[string]*sessionState)
	s.mu.Unlock()
	return CleanupResponse{RemovedFiles: removed}
}

// SuggestZh 无中文字幕轨时，静默搜索一条高置信度中文字幕供轻量浮条提示。
func (s *Service) SuggestZh(ctx context.Context, cfg Config, req SuggestZhRequest) (SuggestZhResponse, error) {
	res, err := s.Search(ctx, cfg, SearchRequest{
		Source:     SourceAll,
		Query:      req.Query,
		Aliases:    req.Aliases,
		FileName:   req.FileName,
		LocalPath:  req.LocalPath,
		TMDBID:     req.TMDBID,
		IMDBID:     req.IMDBID,
		IsMovie:    req.IsMovie,
		Season:     req.Season,
		Episode:    req.Episode,
		DurationMs: req.DurationMs,
		SessionID:  req.SessionID,
	})
	if err != nil || len(res.Hits) == 0 {
		return SuggestZhResponse{Found: false}, nil
	}
	for i := range res.Hits {
		h := res.Hits[i]
		if h.Action != ActionDownload {
			continue
		}
		if strings.HasPrefix(h.Title, "季集待核对") {
			continue
		}
		if IsChineseLabel(h.LangLabel) {
			hitCopy := h
			return SuggestZhResponse{Found: true, Hit: &hitCopy}, nil
		}
	}
	return SuggestZhResponse{Found: false}, nil
}
