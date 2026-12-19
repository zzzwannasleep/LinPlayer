package uhd

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/account"
	"linplayer/core/config"
	"linplayer/core/danmaku"
	"linplayer/core/emby"
	"linplayer/core/httpx"
)

type itemMeta struct {
	Kind       string // "movie" | "tv" | "season" | "episode" | "person"
	SeriesID   string
	SeriesName string
	SeasonID   string
	SeasonNo   int64
}

// Adapter 将 UHD 流媒体 API 适配为 emby.Provider，使现有 Emby UI 完整复用于 UHD 账号。
type Adapter struct {
	client *Client

	metaMu sync.RWMutex
	meta   map[string]itemMeta

	cursorMu sync.Mutex
	cursors  map[string]map[int]string // queryKey -> startIndex -> cursor

	genreMu    sync.RWMutex
	genreNames map[string][]string // apiBase -> genre names

	statesMu    sync.Mutex
	statesKey   string
	statesLimit int
	statesAt    time.Time
	statesData  *PlaybackStatesData

	clockOnce    sync.Once
	clockMu      sync.RWMutex
	clockOffsets map[string]int64 // origin -> (serverUnix - clientUnix) 秒
}

type clockTrackingTransport struct {
	base    http.RoundTripper // nil 时动态取 httpx.EmbyClient().Transport
	adapter *Adapter
}

func (t *clockTrackingTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	rt := t.base
	if rt == nil {
		rt = httpx.EmbyClient().Transport
	}
	if rt == nil {
		rt = http.DefaultTransport
	}
	resp, err := rt.RoundTrip(req)
	if resp != nil && req != nil && req.URL != nil && t.adapter != nil {
		if d := resp.Header.Get("Date"); d != "" {
			t.adapter.recordServerDate(req.URL.Scheme+"://"+req.URL.Host, d, time.Now())
		}
	}
	return resp, err
}

func originKeyOf(rawURL string) string {
	s := strings.TrimSpace(rawURL)
	if s == "" {
		return ""
	}
	u, err := url.Parse(s)
	if err != nil || u.Scheme == "" || u.Host == "" {
		return config.CanonicalServer(s)
	}
	return config.CanonicalServer(u.Scheme + "://" + u.Host)
}

func (a *Adapter) ensureClockClient() {
	if a == nil || a.client == nil {
		return
	}
	a.clockOnce.Do(func() {
		if a.client.httpClient == nil {
			a.client.httpClient = &http.Client{
				Transport: &clockTrackingTransport{adapter: a},
			}
			return
		}
		if _, already := a.client.httpClient.Transport.(*clockTrackingTransport); already {
			return
		}
		orig := a.client.httpClient
		cp := *orig
		cp.Transport = &clockTrackingTransport{
			base:    orig.Transport,
			adapter: a,
		}
		a.client.httpClient = &cp
	})
}

func (a *Adapter) recordServerDate(serverURL, dateHeader string, localNow time.Time) {
	if a == nil {
		return
	}
	srvTime, err := http.ParseTime(strings.TrimSpace(dateHeader))
	if err != nil {
		return
	}
	key := originKeyOf(serverURL)
	if key == "" {
		return
	}
	sample := srvTime.Unix() - localNow.Unix()
	a.clockMu.Lock()
	if a.clockOffsets == nil {
		a.clockOffsets = map[string]int64{}
	}
	prev, ok := a.clockOffsets[key]
	if !ok {
		a.clockOffsets[key] = sample
	} else {
		diff := sample - prev
		if diff < 0 {
			diff = -diff
		}
		if diff >= 120 {
			// 大幅跳变（用户校准系统时间或切时区）直接跟新值
			a.clockOffsets[key] = sample
		} else {
			a.clockOffsets[key] = int64(float64(prev)*0.7 + float64(sample)*0.3)
		}
	}
	a.clockMu.Unlock()
}

func (a *Adapter) clockOffsetFor(serverURL string) int64 {
	if a == nil {
		return 0
	}
	key := originKeyOf(serverURL)
	if key == "" {
		return 0
	}
	a.clockMu.RLock()
	off := a.clockOffsets[key]
	a.clockMu.RUnlock()
	return off
}

var defaultAdapter *Adapter

// Default 返回全局 UHD Client。
func Default() *Client {
	if defaultAdapter == nil {
		return NewClient()
	}
	return defaultAdapter.client
}

// initAdapter 初始化适配器并向 emby / account / danmaku 注册钩子。
func initAdapter() {
	defaultAdapter = &Adapter{
		client:       NewClient(),
		meta:         map[string]itemMeta{},
		cursors:      map[string]map[int]string{},
		genreNames:   map[string][]string{},
		clockOffsets: map[string]int64{},
	}
	defaultAdapter.ensureClockClient()
	emby.RegisterBackend("uhd", defaultAdapter)

	account.SyncLinesHook = func(ctx context.Context, acc *config.Account) (int, error) {
		n, err := defaultAdapter.SyncLines(ctx, acc)
		if err != nil {
			return n, classifyUHDErr(err)
		}
		return n, nil
	}
	account.ProbeAccountHook = func(ctx context.Context, acc *config.Account, lineURL string) *int64 {
		return defaultAdapter.ProbeLine(ctx, acc, lineURL)
	}
	danmaku.ExtraSourcesFunc = func() []danmaku.SourceConfig {
		CleanupLegacyDanmuSource()
		acc := config.Current().ActiveAccount()
		if acc == nil || !acc.IsUHD() || acc.Token == "" {
			return nil
		}
		if !AllowDanmu() {
			return nil
		}
		apiBase := strings.TrimRight(acc.ActiveLineURL(), "/")
		if apiBase == "" {
			return nil
		}
		return []danmaku.SourceConfig{
			{
				ID:       "uhd-builtin",
				Name:     "UHD 内置弹幕",
				APIURL:   apiBase + "/api/v1/danmu/" + url.PathEscape(acc.Token),
				AuthType: danmaku.AuthNone,
			},
		}
	}
}

func (a *Adapter) remember(id string, m itemMeta) {
	if id == "" || m.Kind == "" {
		return
	}
	a.metaMu.Lock()
	if len(a.meta) > 10000 {
		a.meta = map[string]itemMeta{}
	}
	prev := a.meta[id]
	if m.SeriesID == "" {
		m.SeriesID = prev.SeriesID
	}
	if m.SeriesName == "" {
		m.SeriesName = prev.SeriesName
	}
	if m.SeasonID == "" {
		m.SeasonID = prev.SeasonID
	}
	if m.SeasonNo == 0 {
		m.SeasonNo = prev.SeasonNo
	}
	a.meta[id] = m
	a.metaMu.Unlock()
}

func (a *Adapter) lookup(id string) (itemMeta, bool) {
	a.metaMu.RLock()
	defer a.metaMu.RUnlock()
	m, ok := a.meta[id]
	return m, ok
}

var errDanmuNoChange = errors.New("no legacy uhd-builtin entry")

// CleanupLegacyDanmuSource 幂等清除旧版本持久化写入 config.json / danmaku_sources 中的 uhd-builtin 条目。
// 运行时 UHD 弹幕源完全由 danmaku.ExtraSourcesFunc 动态注入，避免含 Token 的 URL 落盘泄露。
func CleanupLegacyDanmuSource() int {
	snap := config.Snapshot()
	if snap == nil || !bytes.Contains(snap.DanmakuSources, []byte("uhd-builtin")) {
		return 0
	}
	removed := 0
	err := config.Update(func(c *config.AppConfig) error {
		if len(c.DanmakuSources) == 0 {
			return errDanmuNoChange
		}
		var list []danmaku.SourceConfig
		if err := json.Unmarshal(c.DanmakuSources, &list); err != nil {
			return errDanmuNoChange
		}
		kept := make([]danmaku.SourceConfig, 0, len(list))
		for _, s := range list {
			if s.ID == "uhd-builtin" {
				removed++
				continue
			}
			kept = append(kept, s)
		}
		if removed == 0 {
			return errDanmuNoChange
		}
		b, err := json.Marshal(kept)
		if err != nil {
			return err
		}
		c.DanmakuSources = b
		return nil
	})
	if err != nil && !errors.Is(err, errDanmuNoChange) && !errors.Is(err, config.ErrNotLoaded) {
		log.Printf("uhd: 清理遗留 uhd-builtin 弹幕源失败: %v", err)
		return 0
	}
	return removed
}

// SyncDanmuSource 计算当前 UHD 账号的运行时弹幕 API 地址（不再将含 Token 的 uhd-builtin 写入配置持久化），
// 并顺便幂等清理旧版本遗留在配置中的 uhd-builtin 持久化条目。
func SyncDanmuSource(acc *config.Account) string {
	CleanupLegacyDanmuSource()
	if acc == nil || !acc.IsUHD() || acc.Token == "" {
		return ""
	}
	apiBase := strings.TrimRight(acc.ActiveLineURL(), "/")
	if apiBase == "" {
		return ""
	}
	return apiBase + "/api/v1/danmu/" + url.PathEscape(acc.Token)
}

// AccountMode 读取账号保存的馆模式（normal / anime），默认 normal。
func AccountMode(acc *config.Account) string {
	if acc == nil {
		return "normal"
	}
	raw := acc.RestValue("uhd_mode")
	if len(raw) == 0 {
		return "normal"
	}
	s := strings.Trim(string(raw), `"`)
	if s == "anime" {
		return "anime"
	}
	return "normal"
}

func (a *Adapter) modeOf(s *emby.Session) string {
	if acc := config.Current().Resolve(s.Server); acc != nil {
		return AccountMode(acc)
	}
	return "normal"
}

// SyncLines 从 UHD_BASE 拉取最新播放线路列表并合入账号（保留各线路真实 domain ID）。
func (a *Adapter) SyncLines(ctx context.Context, acc *config.Account) (int, error) {
	a.ensureClockClient()
	domains, err := a.client.PlaybackDomains(ctx, acc.Server, acc.Token)
	if err != nil {
		return 0, err
	}
	sort.SliceStable(domains, func(i, j int) bool {
		return domains[i].SortOrder < domains[j].SortOrder
	})
	activeURL := config.NormLineURL(acc.DirectLineURL())
	existingByURL := map[string]int{}
	for i, l := range acc.Lines {
		existingByURL[config.NormLineURL(l.URL)] = i
	}
	added := 0
	for _, d := range domains {
		u := config.NormLineURL(d.Domain)
		if u == "" {
			continue
		}
		remark := d.Description
		if remark == "" {
			remark = "UHD 线路"
		}
		if idx, ok := existingByURL[u]; ok {
			// 更新真实 domain ID（供 /playback/domains/{domain_id}/resolve 使用）
			acc.Lines[idx].ID = d.ID
			if acc.Lines[idx].Name == "" {
				acc.Lines[idx].Name = d.Name
			}
			continue
		}
		r := remark
		name := d.Name
		if name == "" {
			name = d.ID
		}
		acc.Lines = append(acc.Lines, config.ServerLine{
			ID:     d.ID,
			Name:   name,
			URL:    u,
			Remark: &r,
		})
		existingByURL[u] = len(acc.Lines) - 1
		added++
	}
	// 如果之前没设过线路且刚拉到线路，自动切到排序第一条 API_BASE
	if len(acc.Lines) > 0 {
		found := false
		for i, l := range acc.Lines {
			if config.NormLineURL(l.URL) == activeURL {
				acc.ActiveLine = i
				found = true
				break
			}
		}
		if !found {
			acc.ActiveLine = 0
		}
	}
	SyncDanmuSource(acc)
	return added, nil
}

// ProbeLine 探测单条 UHD API 线路延迟（使用 /api/v1/stream/traffic/me）。
func (a *Adapter) ProbeLine(ctx context.Context, acc *config.Account, lineURL string) *int64 {
	pctx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	u := strings.TrimRight(strings.TrimSpace(lineURL), "/") + "/api/v1/stream/traffic/me"
	req, err := http.NewRequestWithContext(pctx, http.MethodGet, u, nil)
	if err != nil {
		return nil
	}
	req.Header.Set("Authorization", acc.Token)
	req.Header.Set("User-Agent", httpx.UA())
	t0 := time.Now()
	resp, err := httpx.EmbyClient().Do(req)
	if err != nil {
		return nil
	}
	defer resp.Body.Close()
	if d := resp.Header.Get("Date"); d != "" {
		a.recordServerDate(u, d, time.Now())
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil
	}
	ms := time.Since(t0).Milliseconds()
	return &ms
}

// ResolveMediaBase 解析当前线路的 MEDIA_BASE（绝不长期缓存，404 自动刷新线路重试一次）。
func (a *Adapter) ResolveMediaBase(ctx context.Context, acc *config.Account, domainID string) (string, error) {
	apiBase := strings.TrimRight(acc.ActiveLineURL(), "/")
	if domainID == "" {
		domainID = acc.ActiveLineID()
	}
	if domainID == "" || domainID == "origin" || strings.HasPrefix(domainID, "http://") || strings.HasPrefix(domainID, "https://") {
		_, _ = a.SyncLines(ctx, acc)
		domainID = acc.ActiveLineID()
		apiBase = strings.TrimRight(acc.ActiveLineURL(), "/")
	}
	if domainID == "" {
		return apiBase, nil
	}
	mediaBase, err := a.client.ResolveDomain(ctx, apiBase, acc.Token, domainID)
	if err != nil {
		var ae *APIError
		if errorsAsAPI(err, &ae) && ae.Status == 404 {
			if _, serr := a.SyncLines(ctx, acc); serr == nil {
				if newID := acc.ActiveLineID(); newID != "" {
					if mb, err2 := a.client.ResolveDomain(ctx, acc.ActiveLineURL(), acc.Token, newID); err2 == nil {
						return mb, nil
					}
				}
			}
		}
		return apiBase, nil
	}
	return mediaBase, nil
}

func errorsAsAPI(err error, dst **APIError) bool {
	if ae, ok := err.(*APIError); ok {
		*dst = ae
		return true
	}
	return false
}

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

func (a *Adapter) fetchAssets(ctx context.Context, s *emby.Session, itemID string) (kind string, assets *AssetResponse, err error) {
	kind = a.resolveKind(ctx, s, itemID)
	switch kind {
	case "episode":
		ar, err := a.client.EpisodeAssets(ctx, s.Server, s.Token, itemID)
		return "episode", ar, err
	default:
		ar, err := a.client.MovieAssets(ctx, s.Server, s.Token, itemID)
		if err != nil {
			// 若缓存误判为 movie，再试一次 episode
			if ar2, err2 := a.client.EpisodeAssets(ctx, s.Server, s.Token, itemID); err2 == nil {
				a.remember(itemID, itemMeta{Kind: "episode"})
				return "episode", ar2, nil
			}
			return "movie", nil, err
		}
		return "movie", ar, nil
	}
}

func (a *Adapter) MediaVersions(ctx context.Context, s *emby.Session, itemID, versionRegex string) ([]emby.MediaVersion, error) {
	_, assets, err := a.fetchAssets(ctx, s, itemID)
	if err != nil || assets == nil {
		return nil, err
	}
	var re *regexp.Regexp
	if strings.TrimSpace(versionRegex) != "" {
		re, _ = regexp.Compile("(?i)" + versionRegex)
	}
	out := make([]emby.MediaVersion, 0, len(assets.Videos))
	preferredIdx := -1
	for i, v := range assets.Videos {
		streams := make([]emby.StreamInfo, 0, 1+len(v.AudioTracks)+len(v.SubtitleTracks)+len(assets.Subtitles))
		w, h := v.Width, v.Height
		if h == 0 && v.Resolution > 0 {
			h = int64(v.Resolution)
		}
		var vbr *int64
		if v.VideoBitRate > 0 {
			b := v.VideoBitRate
			vbr = &b
		} else if v.BitRate > 0 {
			b := v.BitRate
			vbr = &b
		}
		streams = append(streams, emby.StreamInfo{
			Index:         0,
			Type:          "Video",
			Codec:         v.Encoding,
			Profile:       strPtr(v.Profile),
			Width:         &w,
			Height:        &h,
			Bitrate:       vbr,
			FrameRate:     parseFrameRate(v.FrameRate),
			VideoRange:    strPtr(v.VideoRange),
			VideoRangeTyp: videoRangeTypeOf(v),
			IsDefault:     true,
		})
		for _, at := range v.AudioTracks {
			var br, ch *int64
			if at.BitRate > 0 {
				b := at.BitRate
				br = &b
			}
			if at.Channels > 0 {
				c := at.Channels
				ch = &c
			}
			disp := strings.TrimSpace(strings.Join(nonEmptySlice(at.Title, at.Language, at.CodecName, at.ChannelLayout), " · "))
			streams = append(streams, emby.StreamInfo{
				Index:         at.Index,
				Type:          "Audio",
				Codec:         at.CodecName,
				Title:         strPtr(at.Title),
				DisplayTitle:  strPtr(disp),
				Language:      strPtr(at.Language),
				Bitrate:       br,
				Channels:      ch,
				ChannelLayout: strPtr(at.ChannelLayout),
				IsDefault:     at.IsDefault,
			})
		}
		for _, st := range v.SubtitleTracks {
			disp := strings.TrimSpace(strings.Join(nonEmptySlice(st.Title, st.Language, st.CodecName), " · "))
			streams = append(streams, emby.StreamInfo{
				Index:        st.Index,
				Type:         "Subtitle",
				Codec:        st.CodecName,
				Title:        strPtr(st.Title),
				DisplayTitle: strPtr(disp),
				Language:     strPtr(st.Language),
				IsDefault:    st.IsDefault,
				IsExternal:   false,
			})
		}
		for j, ext := range assets.Subtitles {
			lang := strings.Join(ext.Languages, ",")
			title := firstNonEmpty(ext.DisplayName, ext.Name, lang)
			streams = append(streams, emby.StreamInfo{
				Index:        int64(1000 + j),
				Type:         "Subtitle",
				Codec:        ext.Format,
				Title:        strPtr(title),
				DisplayTitle: strPtr(title),
				Language:     strPtr(lang),
				IsExternal:   true,
				DeliveryURL:  strPtr(ext.PlayURL),
			})
		}
		name := firstNonEmpty(v.DisplayName, v.Name, v.AssetID)
		if preferredIdx < 0 && re != nil && re.MatchString(name) {
			preferredIdx = i
		}
		var sz, br *int64
		if v.FileSize > 0 {
			n := v.FileSize
			sz = &n
		}
		if v.BitRate > 0 {
			n := v.BitRate
			br = &n
		}
		out = append(out, emby.MediaVersion{
			ID:          v.AssetID,
			Name:        name,
			Container:   strPtr(v.Container),
			SizeBytes:   sz,
			Bitrate:     br,
			RuntimeSecs: float64(v.Duration),
			Streams:     streams,
		})
	}
	if preferredIdx >= 0 && preferredIdx < len(out) {
		out[preferredIdx].Preferred = true
	}
	return out, nil
}

func nonEmptySlice(vals ...string) []string {
	out := make([]string, 0, len(vals))
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			out = append(out, strings.TrimSpace(v))
		}
	}
	return out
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

func (a *Adapter) SetFavorite(ctx context.Context, s *emby.Session, itemID string, fav bool) error {
	kind := a.resolveKind(ctx, s, itemID)
	if kind == "episode" || kind == "season" {
		if m, ok := a.lookup(itemID); ok && m.SeriesID != "" {
			itemID = m.SeriesID
			kind = "tv"
		}
	}
	if kind != "movie" && kind != "tv" && kind != "person" {
		kind = "movie"
	}
	return a.client.SetFavorite(ctx, s.Server, s.Token, kind, itemID, fav)
}

func (a *Adapter) SetPlayed(ctx context.Context, s *emby.Session, itemID string, played bool) error {
	a.invalidateStatesCache()
	kind := a.resolveKind(ctx, s, itemID)
	if kind != "movie" && kind != "tv" && kind != "season" && kind != "episode" {
		kind = "movie"
	}
	if err := a.client.SetPlayed(ctx, s.Server, s.Token, kind, itemID, played); err != nil {
		return err
	}
	if m, ok := a.lookup(itemID); ok && m.SeriesID != "" {
		emby.UnhideResumeOnPlay(s, itemID, m.SeriesID)
	}
	return nil
}

func (a *Adapter) HideResume(ctx context.Context, s *emby.Session, itemID, seriesID string, hide bool) error {
	a.invalidateStatesCache()
	if seriesID == "" {
		if m, ok := a.lookup(itemID); ok && m.SeriesID != "" {
			seriesID = m.SeriesID
		}
	}
	if seriesID != "" {
		emby.SetHiddenResume(s, itemID, seriesID, hide)
	}
	return nil
}

func (a *Adapter) Permissions(ctx context.Context, s *emby.Session) (map[string]any, error) {
	sub, err := a.client.Subscription(ctx, s.Server, s.Token)
	if err != nil {
		return map[string]any{"is_admin": false, "can_download": true}, nil
	}
	return map[string]any{
		"is_admin":     false,
		"can_download": sub.AllowDownload,
	}, nil
}

func (a *Adapter) Relogin(ctx context.Context, acc *config.Account, username, password string) (string, error) {
	res, err := a.client.Login(ctx, acc.Server, username, password)
	if err != nil {
		return "", err
	}
	return res.Token, nil
}

func (a *Adapter) Logout(ctx context.Context, s *emby.Session) error {
	return a.client.Logout(ctx, s.Server, s.Token)
}

func appendQueryToken(baseURL, relPath, key, token string) string {
	full := ResolveImageURL(baseURL, relPath)
	if token == "" {
		return full
	}
	sep := "?"
	if strings.Contains(full, "?") {
		sep = "&"
	}
	return full + sep + key + "=" + url.QueryEscape(token)
}

func (a *Adapter) ResolveStream(ctx context.Context, s *emby.Session, itemID, mediaSourceID, versionRegex string) (*emby.PlaybackTarget, error) {
	kind, assets, err := a.fetchAssets(ctx, s, itemID)
	if err != nil {
		return nil, err
	}
	if assets == nil || len(assets.Videos) == 0 {
		return nil, fmt.Errorf("当前条目没有可播放的视频资源")
	}

	var chosen *VideoAsset
	if mediaSourceID != "" {
		for i := range assets.Videos {
			if assets.Videos[i].AssetID == mediaSourceID {
				chosen = &assets.Videos[i]
				break
			}
		}
	}
	if chosen == nil && strings.TrimSpace(versionRegex) != "" {
		if re, err := regexp.Compile("(?i)" + versionRegex); err == nil {
			for i := range assets.Videos {
				if re.MatchString(firstNonEmpty(assets.Videos[i].DisplayName, assets.Videos[i].Name)) {
					chosen = &assets.Videos[i]
					break
				}
			}
		}
	}
	if chosen == nil {
		chosen = &assets.Videos[0]
	}

	mediaBase := s.Server
	if acc := config.Current().Resolve(s.Server); acc != nil {
		if mb, rerr := a.ResolveMediaBase(ctx, acc, acc.ActiveLineID()); rerr == nil && mb != "" {
			mediaBase = mb
		}
	}

	playURL := appendQueryToken(mediaBase, chosen.PlayURL, "token", s.Token)
	subs := make([]emby.ExternalSub, 0, len(assets.Subtitles))
	for _, sub := range assets.Subtitles {
		lang := strings.Join(sub.Languages, ",")
		subs = append(subs, emby.ExternalSub{
			URL:   appendQueryToken(mediaBase, sub.PlayURL, "token", s.Token),
			Title: firstNonEmpty(sub.DisplayName, sub.Name, lang, "外挂字幕"),
			Lang:  strPtr(lang),
		})
	}

	uhdItemType := "movie"
	if kind == "episode" {
		uhdItemType = "episode"
	}

	return &emby.PlaybackTarget{
		URL:           playURL,
		ItemID:        itemID,
		MediaSourceID: chosen.AssetID,
		PlaySessionID: chosen.AssetID,
		PlayMethod:    "DirectStream",
		IsDolbyVision: chosen.DolbyVision != nil,
		ExternalSubs:  subs,
		Headers: map[string]string{
			"Authorization": s.Token,
		},
		UHDItemType: uhdItemType,
		UHDAssetID:  chosen.AssetID,
	}, nil
}

func (a *Adapter) ReportStart(ctx context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64) error {
	if target == nil || target.UHDAssetID == "" {
		return nil
	}
	if m, ok := a.lookup(target.ItemID); ok && m.SeriesID != "" {
		emby.UnhideResumeOnPlay(s, target.ItemID, m.SeriesID)
	}
	// UHD 没有单独的 start 端点，起播时若位置 > 3s 可直接上报一次 progress
	if posSecs > 3 {
		_, err := a.client.ReportPlayback(ctx, s.Server, s.Token, "progress", target.UHDItemType, target.ItemID, target.UHDAssetID, int64(posSecs*1000))
		return err
	}
	return nil
}

func (a *Adapter) ReportProgress(ctx context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64, paused bool) error {
	if target == nil || target.UHDAssetID == "" {
		return nil
	}
	if m, ok := a.lookup(target.ItemID); ok && m.SeriesID != "" {
		emby.UnhideResumeOnPlay(s, target.ItemID, m.SeriesID)
	}
	_, err := a.client.ReportPlayback(ctx, s.Server, s.Token, "progress", target.UHDItemType, target.ItemID, target.UHDAssetID, int64(posSecs*1000))
	return err
}

func (a *Adapter) ReportStopped(ctx context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64, finished bool) error {
	a.invalidateStatesCache()
	if target == nil || target.UHDAssetID == "" {
		return nil
	}
	if m, ok := a.lookup(target.ItemID); ok && m.SeriesID != "" {
		emby.UnhideResumeOnPlay(s, target.ItemID, m.SeriesID)
	}
	action := "stopped"
	if finished {
		action = "finished"
	}
	_, err := a.client.ReportPlayback(ctx, s.Server, s.Token, action, target.UHDItemType, target.ItemID, target.UHDAssetID, int64(posSecs*1000))
	return err
}

func (a *Adapter) ResolveDownloadURL(ctx context.Context, acc *config.Account, itemID, assetID string) (string, string, error) {
	sess := &emby.Session{
		Server:     acc.ActiveLineURL(),
		Token:      acc.Token,
		UserID:     acc.UserID,
		SourceKind: "uhd",
	}
	_, assets, err := a.fetchAssets(ctx, sess, itemID)
	if err != nil {
		return "", "", err
	}
	if assets == nil || len(assets.Videos) == 0 {
		return "", "", fmt.Errorf("未找到可下载的视频资源")
	}
	chosen := &assets.Videos[0]
	if assetID != "" {
		for i := range assets.Videos {
			if assets.Videos[i].AssetID == assetID {
				chosen = &assets.Videos[i]
				break
			}
		}
	}
	mediaBase, err := a.ResolveMediaBase(ctx, acc, acc.ActiveLineID())
	if err != nil || mediaBase == "" {
		mediaBase = acc.ActiveLineURL()
	}
	return appendQueryToken(mediaBase, chosen.DownloadURL, "api_key", acc.Token), chosen.Container, nil
}
