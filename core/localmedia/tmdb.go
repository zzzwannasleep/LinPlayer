package localmedia

import (
	"context"
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"

	"linplayer/core/fsx"
	"linplayer/core/httpx"
	"linplayer/core/paths"
	"linplayer/core/secrets"
)

const (
	tmdbCacheTTL      = 7 * 24 * time.Hour
	tmdbMinMatchScore = 0.45
)

var (
	// ErrTMDBKeyMissing 表示未配置 TMDB API Key。
	ErrTMDBKeyMissing = errors.New("localmedia: TMDB API key not configured")
	// ErrTMDBUnauthorized 表示 TMDB API Key 无效或被拒（HTTP 401）。
	ErrTMDBUnauthorized = errors.New("localmedia: TMDB API key invalid or unauthorized (HTTP 401)")
	// ErrTMDBNetwork 表示 TMDB 网络不可达或请求超时。
	ErrTMDBNetwork = errors.New("localmedia: TMDB network unreachable")
)

// MatchCandidate 手动重新识别与自动匹配共用的 TMDB 候选条目。
type MatchCandidate struct {
	TMDBID        int64   `json:"tmdb_id"`
	MediaType     string  `json:"media_type"` // "movie" | "tv"
	Title         string  `json:"title"`
	OriginalTitle string  `json:"original_title,omitempty"`
	Year          int     `json:"year,omitempty"`
	Overview      string  `json:"overview,omitempty"`
	PosterURL     string  `json:"poster_url,omitempty"`
	BackdropURL   string  `json:"backdrop_url,omitempty"`
	Rating        float64 `json:"rating,omitempty"`
	Popularity    float64 `json:"popularity,omitempty"`
	Score         float64 `json:"score,omitempty"`
}

// TMDBClient 封装 TMDB 查询、候选打分、整剧去重与 7 天磁盘缓存（SPEC §4.5）。
type TMDBClient struct {
	BaseURL    string
	ImgBaseURL string
	APIKey     string
	HTTPClient *http.Client
	CacheDir   string

	memMu sync.RWMutex
	mem   map[string]tmdbMemEntry
}

type tmdbMemEntry struct {
	At   int64
	Body []byte
}

type tmdbDiskEntry struct {
	At   int64           `json:"at"`
	Body json.RawMessage `json:"body"`
}

// NewTMDBClient 创建默认 TMDBClient（复用 core/secrets.TMDBKey 与 httpx.Client）。
func NewTMDBClient() *TMDBClient {
	base := "https://api.themoviedb.org/3"
	if v := strings.TrimSpace(os.Getenv("LP_RANKING_BASE_TMDB")); v != "" {
		base = strings.TrimRight(v, "/")
	}
	imgBase := "https://image.tmdb.org/t/p/w500"
	if v := strings.TrimSpace(os.Getenv("LP_RANKING_BASE_TMDBIMG")); v != "" {
		imgBase = strings.TrimRight(v, "/")
	}
	return &TMDBClient{
		BaseURL:    base,
		ImgBaseURL: imgBase,
		CacheDir:   filepath.Join(paths.CacheDir(), "localmedia_tmdb"),
		mem:        map[string]tmdbMemEntry{},
	}
}

func (c *TMDBClient) key() string {
	if strings.TrimSpace(c.APIKey) != "" {
		return strings.TrimSpace(c.APIKey)
	}
	return secrets.TMDBKey()
}

func (c *TMDBClient) imgURL(p, size string) string {
	p = strings.TrimSpace(p)
	if p == "" {
		return ""
	}
	if strings.HasPrefix(p, "http://") || strings.HasPrefix(p, "https://") {
		return p
	}
	base := c.ImgBaseURL
	if size != "" && strings.Contains(base, "/t/p/") {
		idx := strings.Index(base, "/t/p/")
		base = base[:idx] + "/t/p/" + size
	}
	return strings.TrimRight(base, "/") + p
}

func (c *TMDBClient) getCachedJSON(ctx context.Context, cacheKey, endpoint string) ([]byte, error) {
	now := time.Now().Unix()

	// 1. 内存缓存（整剧去重的核心：同次扫描内 40 集零重复请求）
	c.memMu.RLock()
	if e, ok := c.mem[cacheKey]; ok && now-e.At < int64(tmdbCacheTTL.Seconds()) {
		b := e.Body
		c.memMu.RUnlock()
		return b, nil
	}
	c.memMu.RUnlock()

	// 2. 磁盘缓存（7 天 TTL）
	if b, ok := c.readDiskCache(cacheKey, now); ok {
		c.memMu.Lock()
		c.mem[cacheKey] = tmdbMemEntry{At: now, Body: b}
		c.memMu.Unlock()
		return b, nil
	}

	// 3. 网络请求
	key := c.key()
	if key == "" {
		return nil, ErrTMDBKeyMissing
	}
	u := strings.TrimRight(c.BaseURL, "/") + endpoint
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return nil, err
	}
	if strings.Contains(key, ".") {
		req.Header.Set("Authorization", "Bearer "+key)
	} else {
		q := req.URL.Query()
		q.Set("api_key", key)
		req.URL.RawQuery = q.Encode()
	}
	req.Header.Set("Accept", "application/json")

	hc := c.HTTPClient
	if hc == nil {
		hc = httpx.Client()
	}
	resp, err := hc.Do(req)
	if err != nil {
		if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
			return nil, err
		}
		return nil, fmt.Errorf("%w: %v", ErrTMDBNetwork, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusUnauthorized {
		return nil, ErrTMDBUnauthorized
	}
	if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode == http.StatusForbidden {
		return nil, fmt.Errorf("%w: TMDB HTTP %d", ErrRateLimited, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrTMDBNetwork, err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("localmedia: TMDB HTTP %d", resp.StatusCode)
	}

	c.memMu.Lock()
	c.mem[cacheKey] = tmdbMemEntry{At: now, Body: body}
	c.memMu.Unlock()
	c.writeDiskCache(cacheKey, now, body)
	return body, nil
}

func (c *TMDBClient) diskPath(cacheKey string) string {
	if c.CacheDir == "" {
		return ""
	}
	h := sha1.Sum([]byte(cacheKey))
	return filepath.Join(c.CacheDir, hex.EncodeToString(h[:])+".json")
}

func (c *TMDBClient) readDiskCache(cacheKey string, now int64) ([]byte, bool) {
	p := c.diskPath(cacheKey)
	if p == "" {
		return nil, false
	}
	raw, err := os.ReadFile(p)
	if err != nil {
		return nil, false
	}
	var e tmdbDiskEntry
	if json.Unmarshal(raw, &e) != nil || len(e.Body) == 0 {
		return nil, false
	}
	if now-e.At >= int64(tmdbCacheTTL.Seconds()) {
		return nil, false
	}
	return e.Body, true
}

func (c *TMDBClient) writeDiskCache(cacheKey string, now int64, body []byte) {
	p := c.diskPath(cacheKey)
	if p == "" {
		return
	}
	e := tmdbDiskEntry{At: now, Body: json.RawMessage(body)}
	if b, err := json.Marshal(e); err == nil {
		_ = fsx.WriteFileAtomic(p, b, 0o644)
	}
}

// Search 按 mediaType ("movie" | "tv" | "all") 搜索 TMDB 并按候选打分降序返回。
// 支持年份放宽重试、中英混排标题拆分重试与 zh-CN -> en-US 语言回退。
func (c *TMDBClient) Search(ctx context.Context, query, mediaType string, year int) ([]MatchCandidate, error) {
	q := strings.TrimSpace(query)
	if q == "" {
		return []MatchCandidate{}, nil
	}
	mt := strings.ToLower(strings.TrimSpace(mediaType))
	if mt == "" {
		mt = "all"
	}

	all, err := c.searchOnce(ctx, q, mt, year, "zh-CN")
	if err != nil {
		return nil, err
	}
	// 年份严格过滤无结果时，放宽年份再搜（打分阶段仍用原 year 计算偏差）
	if len(all) == 0 && year > 0 {
		if relaxed, err2 := c.searchOnce(ctx, q, mt, 0, "zh-CN"); err2 == nil {
			all = relaxed
		}
	}
	// 中英双语片名（如 "奥本海默 Oppenheimer"）无结果时，拆分中文与英文子查询重试
	if len(all) == 0 {
		for _, subQ := range splitBilingualQueries(q) {
			subCands, err2 := c.searchOnce(ctx, subQ, mt, year, "zh-CN")
			if err2 == nil && len(subCands) == 0 && year > 0 {
				subCands, err2 = c.searchOnce(ctx, subQ, mt, 0, "zh-CN")
			}
			if err2 == nil && len(subCands) > 0 {
				all = append(all, subCands...)
				break
			}
		}
	}
	// zh-CN 仍无结果时回退 en-US
	if len(all) == 0 {
		if enCands, err2 := c.searchOnce(ctx, q, mt, 0, "en-US"); err2 == nil {
			all = enCands
		}
	}

	scoreQueries := append([]string{q}, splitBilingualQueries(q)...)
	for i := range all {
		bestScore := 0.0
		for _, sq := range scoreQueries {
			if sc := ScoreCandidate(sq, year, all[i]); sc > bestScore {
				bestScore = sc
			}
		}
		all[i].Score = bestScore
	}
	sort.SliceStable(all, func(i, j int) bool {
		if all[i].Score != all[j].Score {
			return all[i].Score > all[j].Score
		}
		return all[i].Popularity > all[j].Popularity
	})
	return all, nil
}

func (c *TMDBClient) searchOnce(ctx context.Context, q, mt string, year int, lang string) ([]MatchCandidate, error) {
	var all []MatchCandidate
	var firstErr error
	var okCalls int

	if mt == "movie" || mt == "all" {
		m, err := c.searchType(ctx, "movie", q, year, lang)
		if err != nil {
			if mt == "movie" || isFatalTMDBErr(err) {
				return nil, err
			}
			if firstErr == nil {
				firstErr = err
			}
		} else {
			okCalls++
			all = append(all, m...)
		}
	}
	if mt == "tv" || mt == "all" {
		t, err := c.searchType(ctx, "tv", q, year, lang)
		if err != nil {
			if mt == "tv" || isFatalTMDBErr(err) {
				return nil, err
			}
			if firstErr == nil {
				firstErr = err
			}
		} else {
			okCalls++
			all = append(all, t...)
		}
	}
	if okCalls == 0 && firstErr != nil {
		return nil, firstErr
	}
	return all, nil
}

func isFatalTMDBErr(err error) bool {
	return errors.Is(err, ErrTMDBKeyMissing) ||
		errors.Is(err, ErrTMDBUnauthorized) ||
		errors.Is(err, ErrRateLimited) ||
		errors.Is(err, context.Canceled)
}

func splitBilingualQueries(q string) []string {
	var cjkBuf, latinBuf strings.Builder
	hasCJK, hasLatin := false, false
	for _, r := range q {
		switch {
		case unicode.Is(unicode.Han, r) || unicode.Is(unicode.Hiragana, r) || unicode.Is(unicode.Katakana, r) || unicode.Is(unicode.Hangul, r):
			hasCJK = true
			cjkBuf.WriteRune(r)
		case (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z'):
			hasLatin = true
			latinBuf.WriteRune(r)
		case unicode.IsDigit(r) || r == ' ':
			cjkBuf.WriteRune(r)
			latinBuf.WriteRune(r)
		}
	}
	if !hasCJK || !hasLatin {
		return nil
	}
	var out []string
	cjk := strings.TrimSpace(multiSpaceRe.ReplaceAllString(cjkBuf.String(), " "))
	latin := strings.TrimSpace(multiSpaceRe.ReplaceAllString(latinBuf.String(), " "))
	if len([]rune(cjk)) >= 2 && cjk != q {
		out = append(out, cjk)
	}
	if len([]rune(latin)) >= 2 && latin != q {
		out = append(out, latin)
	}
	return out
}

func (c *TMDBClient) searchType(ctx context.Context, kind, query string, year int, lang string) ([]MatchCandidate, error) {
	if lang == "" {
		lang = "zh-CN"
	}
	vals := url.Values{}
	vals.Set("language", lang)
	vals.Set("query", query)
	vals.Set("page", "1")
	if year > 0 {
		if kind == "movie" {
			vals.Set("year", strconv.Itoa(year))
		} else {
			vals.Set("first_air_date_year", strconv.Itoa(year))
		}
	}
	endpoint := "/search/" + kind + "?" + vals.Encode()
	cacheKey := "search:" + lang + ":" + kind + ":" + strings.ToLower(query) + ":" + strconv.Itoa(year)
	body, err := c.getCachedJSON(ctx, cacheKey, endpoint)
	if err != nil {
		return nil, err
	}
	var resp struct {
		Results []struct {
			ID            int64   `json:"id"`
			Title         string  `json:"title"`
			Name          string  `json:"name"`
			OriginalTitle string  `json:"original_title"`
			OriginalName  string  `json:"original_name"`
			ReleaseDate   string  `json:"release_date"`
			FirstAirDate  string  `json:"first_air_date"`
			Overview      string  `json:"overview"`
			PosterPath    string  `json:"poster_path"`
			BackdropPath  string  `json:"backdrop_path"`
			VoteAverage   float64 `json:"vote_average"`
			Popularity    float64 `json:"popularity"`
		} `json:"results"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, err
	}
	out := make([]MatchCandidate, 0, len(resp.Results))
	for _, r := range resp.Results {
		title := strings.TrimSpace(r.Title)
		if title == "" {
			title = strings.TrimSpace(r.Name)
		}
		orig := strings.TrimSpace(r.OriginalTitle)
		if orig == "" {
			orig = strings.TrimSpace(r.OriginalName)
		}
		dateStr := r.ReleaseDate
		if dateStr == "" {
			dateStr = r.FirstAirDate
		}
		y := parseDateYear(dateStr)
		out = append(out, MatchCandidate{
			TMDBID:        r.ID,
			MediaType:     kind,
			Title:         title,
			OriginalTitle: orig,
			Year:          y,
			Overview:      strings.TrimSpace(r.Overview),
			PosterURL:     c.imgURL(r.PosterPath, "w500"),
			BackdropURL:   c.imgURL(r.BackdropPath, "w1280"),
			Rating:        r.VoteAverage,
			Popularity:    r.Popularity,
		})
	}
	return out, nil
}

// FindByIMDB 通过 IMDB ID 反查 TMDB 条目。
func (c *TMDBClient) FindByIMDB(ctx context.Context, imdbID string) (*MatchCandidate, error) {
	id := strings.TrimSpace(imdbID)
	if id == "" {
		return nil, fmt.Errorf("localmedia: empty imdb id")
	}
	endpoint := "/find/" + url.PathEscape(id) + "?external_source=imdb_id&language=zh-CN"
	body, err := c.getCachedJSON(ctx, "find:"+strings.ToLower(id), endpoint)
	if err != nil {
		return nil, err
	}
	var resp struct {
		MovieResults []struct {
			ID            int64   `json:"id"`
			Title         string  `json:"title"`
			OriginalTitle string  `json:"original_title"`
			ReleaseDate   string  `json:"release_date"`
			Overview      string  `json:"overview"`
			PosterPath    string  `json:"poster_path"`
			BackdropPath  string  `json:"backdrop_path"`
			VoteAverage   float64 `json:"vote_average"`
		} `json:"movie_results"`
		TVResults []struct {
			ID           int64   `json:"id"`
			Name         string  `json:"name"`
			OriginalName string  `json:"original_name"`
			FirstAirDate string  `json:"first_air_date"`
			Overview     string  `json:"overview"`
			PosterPath   string  `json:"poster_path"`
			BackdropPath string  `json:"backdrop_path"`
			VoteAverage  float64 `json:"vote_average"`
		} `json:"tv_results"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, err
	}
	if len(resp.MovieResults) > 0 {
		m := resp.MovieResults[0]
		return &MatchCandidate{
			TMDBID:        m.ID,
			MediaType:     "movie",
			Title:         m.Title,
			OriginalTitle: m.OriginalTitle,
			Year:          parseDateYear(m.ReleaseDate),
			Overview:      m.Overview,
			PosterURL:     c.imgURL(m.PosterPath, "w500"),
			BackdropURL:   c.imgURL(m.BackdropPath, "w1280"),
			Rating:        m.VoteAverage,
			Score:         1.0,
		}, nil
	}
	if len(resp.TVResults) > 0 {
		t := resp.TVResults[0]
		return &MatchCandidate{
			TMDBID:        t.ID,
			MediaType:     "tv",
			Title:         t.Name,
			OriginalTitle: t.OriginalName,
			Year:          parseDateYear(t.FirstAirDate),
			Overview:      t.Overview,
			PosterURL:     c.imgURL(t.PosterPath, "w500"),
			BackdropURL:   c.imgURL(t.BackdropPath, "w1280"),
			Rating:        t.VoteAverage,
			Score:         1.0,
		}, nil
	}
	return nil, fmt.Errorf("localmedia: imdb %s not found on TMDB", id)
}

// ScoreCandidate 综合标题相似度 + 原名匹配 + 年份偏差 + 热度计算候选分（0.0 ~ 1.0）。
func ScoreCandidate(query string, queryYear int, cand MatchCandidate) float64 {
	simTitle := TitleSimilarity(query, cand.Title)
	simOrig := TitleSimilarity(query, cand.OriginalTitle)
	titleSim := simTitle
	if simOrig > titleSim {
		titleSim = simOrig
	}
	// 标题权重 0.72
	score := titleSim * 0.72

	// 年份偏差权重 0.20
	if queryYear > 0 && cand.Year > 0 {
		diff := queryYear - cand.Year
		if diff < 0 {
			diff = -diff
		}
		switch {
		case diff == 0:
			score += 0.20
		case diff == 1:
			score += 0.14
		case diff == 2:
			score += 0.06
		default:
			score -= 0.12
		}
	} else if queryYear == 0 {
		// 未提供年份时给予小幅中性基线
		score += 0.08
	}

	// 热度加成（上限 0.08，避免冷门重名覆盖热门正片）
	if cand.Popularity > 0 {
		popBoost := math.Log10(cand.Popularity+1) / 3.0 * 0.08
		if popBoost > 0.08 {
			popBoost = 0.08
		}
		score += popBoost
	}

	if score < 0 {
		return 0
	}
	if score > 1 {
		return 1
	}
	return score
}

// PickBestCandidate 从候选列表中挑选最高分；低于阈值或歧义过大时返回 nil, ambiguous=true。
func PickBestCandidate(cands []MatchCandidate) (best *MatchCandidate, ambiguous bool) {
	if len(cands) == 0 {
		return nil, false
	}
	top := cands[0]
	if top.Score < tmdbMinMatchScore {
		return nil, false
	}
	if len(cands) >= 2 && top.Score < 0.85 && (top.Score-cands[1].Score) < 0.06 {
		// 分差过小且未达高置信，标记歧义（可供 AI fallback 消歧）
		return &top, true
	}
	return &top, false
}

// FetchMovieDetail 获取电影完整元数据（含演职员、external_ids 与 zh-CN -> en-US 回退）。
func (c *TMDBClient) FetchMovieDetail(ctx context.Context, tmdbID int64) (*MovieItem, error) {
	endpoint := fmt.Sprintf("/movie/%d?language=zh-CN&append_to_response=credits,external_ids,images&include_image_language=zh,en,null", tmdbID)
	body, err := c.getCachedJSON(ctx, fmt.Sprintf("movie:%d", tmdbID), endpoint)
	if err != nil {
		return nil, err
	}
	var raw struct {
		ID            int64   `json:"id"`
		Title         string  `json:"title"`
		OriginalTitle string  `json:"original_title"`
		Overview      string  `json:"overview"`
		Tagline       string  `json:"tagline"`
		ReleaseDate   string  `json:"release_date"`
		Runtime       int64   `json:"runtime"`
		VoteAverage   float64 `json:"vote_average"`
		PosterPath    string  `json:"poster_path"`
		BackdropPath  string  `json:"backdrop_path"`
		IMDBID        string  `json:"imdb_id"`
		Genres        []struct {
			Name string `json:"name"`
		} `json:"genres"`
		ProductionCompanies []struct {
			ID   int64  `json:"id"`
			Name string `json:"name"`
		} `json:"production_companies"`
		ExternalIDs struct {
			IMDBID string `json:"imdb_id"`
		} `json:"external_ids"`
		Images struct {
			Posters []struct {
				FilePath string `json:"file_path"`
			} `json:"posters"`
			Backdrops []struct {
				FilePath string `json:"file_path"`
			} `json:"backdrops"`
		} `json:"images"`
		Credits tmdbCredits `json:"credits"`
	}
	if err := json.Unmarshal(body, &raw); err != nil {
		return nil, err
	}
	imdb := strings.TrimSpace(raw.IMDBID)
	if imdb == "" {
		imdb = strings.TrimSpace(raw.ExternalIDs.IMDBID)
	}
	genres := make([]string, 0, len(raw.Genres))
	for _, g := range raw.Genres {
		if strings.TrimSpace(g.Name) != "" {
			genres = append(genres, strings.TrimSpace(g.Name))
		}
	}
	studios := make([]StudioInfo, 0, len(raw.ProductionCompanies))
	for _, s := range raw.ProductionCompanies {
		if strings.TrimSpace(s.Name) != "" {
			studios = append(studios, StudioInfo{ID: strconv.FormatInt(s.ID, 10), Name: strings.TrimSpace(s.Name)})
		}
	}
	posterPath := strings.TrimSpace(raw.PosterPath)
	if posterPath == "" && len(raw.Images.Posters) > 0 {
		posterPath = strings.TrimSpace(raw.Images.Posters[0].FilePath)
	}
	backdropPath := strings.TrimSpace(raw.BackdropPath)
	if backdropPath == "" && len(raw.Images.Backdrops) > 0 {
		backdropPath = strings.TrimSpace(raw.Images.Backdrops[0].FilePath)
	}

	item := &MovieItem{
		ID:            MovieItemID(raw.ID),
		TMDBID:        raw.ID,
		IMDBID:        imdb,
		Title:         strings.TrimSpace(raw.Title),
		OriginalTitle: strings.TrimSpace(raw.OriginalTitle),
		Overview:      strings.TrimSpace(raw.Overview),
		Tagline:       strings.TrimSpace(raw.Tagline),
		Year:          parseDateYear(raw.ReleaseDate),
		PremiereDate:  strings.TrimSpace(raw.ReleaseDate),
		Rating:        raw.VoteAverage,
		RuntimeSecs:   float64(raw.Runtime * 60),
		Genres:        genres,
		Studios:       studios,
		People:        c.extractPeople(raw.Credits),
		PosterURL:     c.imgURL(posterPath, "w500"),
		BackdropURL:   c.imgURL(backdropPath, "w1280"),
	}

	// zh-CN 标题或简介缺失时自动回退 en-US 补齐（海报/背景图已通过 include_image_language=zh,en,null 覆盖）
	if item.Title == "" || item.Overview == "" {
		enEndpoint := fmt.Sprintf("/movie/%d?language=en-US", tmdbID)
		if enBody, enErr := c.getCachedJSON(ctx, fmt.Sprintf("movie:%d:en", tmdbID), enEndpoint); enErr == nil {
			var enRaw struct {
				Title        string `json:"title"`
				Overview     string `json:"overview"`
				Tagline      string `json:"tagline"`
				PosterPath   string `json:"poster_path"`
				BackdropPath string `json:"backdrop_path"`
			}
			if json.Unmarshal(enBody, &enRaw) == nil {
				if item.Title == "" {
					item.Title = strings.TrimSpace(enRaw.Title)
				}
				if item.Overview == "" {
					item.Overview = strings.TrimSpace(enRaw.Overview)
				}
				if item.Tagline == "" {
					item.Tagline = strings.TrimSpace(enRaw.Tagline)
				}
				if item.PosterURL == "" {
					item.PosterURL = c.imgURL(enRaw.PosterPath, "w500")
				}
				if item.BackdropURL == "" {
					item.BackdropURL = c.imgURL(enRaw.BackdropPath, "w1280")
				}
			}
		}
	}
	return item, nil
}

// FetchTVDetail 获取剧集主元数据（1 次调用拿到演职员、external_ids 与 zh-CN -> en-US 回退）。
func (c *TMDBClient) FetchTVDetail(ctx context.Context, tmdbID int64) (*SeriesItem, error) {
	endpoint := fmt.Sprintf("/tv/%d?language=zh-CN&append_to_response=credits,external_ids,images&include_image_language=zh,en,null", tmdbID)
	body, err := c.getCachedJSON(ctx, fmt.Sprintf("tv:%d", tmdbID), endpoint)
	if err != nil {
		return nil, err
	}
	var raw struct {
		ID             int64   `json:"id"`
		Name           string  `json:"name"`
		OriginalName   string  `json:"original_name"`
		Overview       string  `json:"overview"`
		Tagline        string  `json:"tagline"`
		FirstAirDate   string  `json:"first_air_date"`
		Status         string  `json:"status"`
		VoteAverage    float64 `json:"vote_average"`
		EpisodeRunTime []int64 `json:"episode_run_time"`
		PosterPath     string  `json:"poster_path"`
		BackdropPath   string  `json:"backdrop_path"`
		Genres         []struct {
			Name string `json:"name"`
		} `json:"genres"`
		ProductionCompanies []struct {
			ID   int64  `json:"id"`
			Name string `json:"name"`
		} `json:"production_companies"`
		ExternalIDs struct {
			IMDBID string `json:"imdb_id"`
		} `json:"external_ids"`
		Images struct {
			Posters []struct {
				FilePath string `json:"file_path"`
			} `json:"posters"`
			Backdrops []struct {
				FilePath string `json:"file_path"`
			} `json:"backdrops"`
		} `json:"images"`
		Credits tmdbCredits `json:"credits"`
	}
	if err := json.Unmarshal(body, &raw); err != nil {
		return nil, err
	}
	genres := make([]string, 0, len(raw.Genres))
	for _, g := range raw.Genres {
		if strings.TrimSpace(g.Name) != "" {
			genres = append(genres, strings.TrimSpace(g.Name))
		}
	}
	studios := make([]StudioInfo, 0, len(raw.ProductionCompanies))
	for _, s := range raw.ProductionCompanies {
		if strings.TrimSpace(s.Name) != "" {
			studios = append(studios, StudioInfo{ID: strconv.FormatInt(s.ID, 10), Name: strings.TrimSpace(s.Name)})
		}
	}
	var epRuntime float64
	if len(raw.EpisodeRunTime) > 0 && raw.EpisodeRunTime[0] > 0 {
		epRuntime = float64(raw.EpisodeRunTime[0] * 60)
	}
	posterPath := strings.TrimSpace(raw.PosterPath)
	if posterPath == "" && len(raw.Images.Posters) > 0 {
		posterPath = strings.TrimSpace(raw.Images.Posters[0].FilePath)
	}
	backdropPath := strings.TrimSpace(raw.BackdropPath)
	if backdropPath == "" && len(raw.Images.Backdrops) > 0 {
		backdropPath = strings.TrimSpace(raw.Images.Backdrops[0].FilePath)
	}

	item := &SeriesItem{
		ID:            SeriesItemID(raw.ID),
		TMDBID:        raw.ID,
		IMDBID:        strings.TrimSpace(raw.ExternalIDs.IMDBID),
		Title:         strings.TrimSpace(raw.Name),
		OriginalTitle: strings.TrimSpace(raw.OriginalName),
		Overview:      strings.TrimSpace(raw.Overview),
		Tagline:       strings.TrimSpace(raw.Tagline),
		Year:          parseDateYear(raw.FirstAirDate),
		PremiereDate:  strings.TrimSpace(raw.FirstAirDate),
		Status:        strings.TrimSpace(raw.Status),
		Rating:        raw.VoteAverage,
		RuntimeSecs:   epRuntime,
		Genres:        genres,
		Studios:       studios,
		People:        c.extractPeople(raw.Credits),
		PosterURL:     c.imgURL(posterPath, "w500"),
		BackdropURL:   c.imgURL(backdropPath, "w1280"),
		Seasons:       map[int]*SeasonItem{},
	}

	// zh-CN 标题或简介缺失时自动回退 en-US 补齐（海报/背景图已通过 include_image_language=zh,en,null 覆盖）
	if item.Title == "" || item.Overview == "" {
		enEndpoint := fmt.Sprintf("/tv/%d?language=en-US", tmdbID)
		if enBody, enErr := c.getCachedJSON(ctx, fmt.Sprintf("tv:%d:en", tmdbID), enEndpoint); enErr == nil {
			var enRaw struct {
				Name         string `json:"name"`
				Overview     string `json:"overview"`
				Tagline      string `json:"tagline"`
				PosterPath   string `json:"poster_path"`
				BackdropPath string `json:"backdrop_path"`
			}
			if json.Unmarshal(enBody, &enRaw) == nil {
				if item.Title == "" {
					item.Title = strings.TrimSpace(enRaw.Name)
				}
				if item.Overview == "" {
					item.Overview = strings.TrimSpace(enRaw.Overview)
				}
				if item.Tagline == "" {
					item.Tagline = strings.TrimSpace(enRaw.Tagline)
				}
				if item.PosterURL == "" {
					item.PosterURL = c.imgURL(enRaw.PosterPath, "w500")
				}
				if item.BackdropURL == "" {
					item.BackdropURL = c.imgURL(enRaw.BackdropPath, "w1280")
				}
			}
		}
	}
	return item, nil
}

// TMDBSeasonMeta 单季元数据（整季 1 次请求拿到所有分集名、简介、播出日与剧照）。
type TMDBSeasonMeta struct {
	SeasonNumber int
	Name         string
	Overview     string
	PosterURL    string
	Episodes     map[int]TMDBEpisodeMeta
}

type TMDBEpisodeMeta struct {
	EpisodeNumber int
	Name          string
	Overview      string
	AirDate       string
	RuntimeSecs   float64
	Rating        float64
	StillURL      string
}

// FetchSeasonDetail 按实际出现的季号执行单次 /tv/{id}/season/{n} 请求。
func (c *TMDBClient) FetchSeasonDetail(ctx context.Context, tmdbID int64, seasonNum int) (*TMDBSeasonMeta, error) {
	endpoint := fmt.Sprintf("/tv/%d/season/%d?language=zh-CN", tmdbID, seasonNum)
	body, err := c.getCachedJSON(ctx, fmt.Sprintf("tv:%d:s:%d", tmdbID, seasonNum), endpoint)
	if err != nil {
		return nil, err
	}
	var raw struct {
		SeasonNumber int    `json:"season_number"`
		Name         string `json:"name"`
		Overview     string `json:"overview"`
		PosterPath   string `json:"poster_path"`
		Episodes     []struct {
			EpisodeNumber int     `json:"episode_number"`
			Name          string  `json:"name"`
			Overview      string  `json:"overview"`
			AirDate       string  `json:"air_date"`
			Runtime       int64   `json:"runtime"`
			VoteAverage   float64 `json:"vote_average"`
			StillPath     string  `json:"still_path"`
		} `json:"episodes"`
	}
	if err := json.Unmarshal(body, &raw); err != nil {
		return nil, err
	}
	eps := make(map[int]TMDBEpisodeMeta, len(raw.Episodes))
	for _, ep := range raw.Episodes {
		eps[ep.EpisodeNumber] = TMDBEpisodeMeta{
			EpisodeNumber: ep.EpisodeNumber,
			Name:          strings.TrimSpace(ep.Name),
			Overview:      strings.TrimSpace(ep.Overview),
			AirDate:       strings.TrimSpace(ep.AirDate),
			RuntimeSecs:   float64(ep.Runtime * 60),
			Rating:        ep.VoteAverage,
			StillURL:      c.imgURL(ep.StillPath, "w500"),
		}
	}
	meta := &TMDBSeasonMeta{
		SeasonNumber: seasonNum,
		Name:         strings.TrimSpace(raw.Name),
		Overview:     strings.TrimSpace(raw.Overview),
		PosterURL:    c.imgURL(raw.PosterPath, "w500"),
		Episodes:     eps,
	}

	// 若季名称或分集名称在 zh-CN 缺失，回退 en-US 补齐（避免在 zh-CN 完整时产生多余请求）
	needFallback := meta.Name == ""
	if !needFallback {
		for _, ep := range meta.Episodes {
			if ep.Name == "" {
				needFallback = true
				break
			}
		}
	}
	if needFallback {
		enEndpoint := fmt.Sprintf("/tv/%d/season/%d?language=en-US", tmdbID, seasonNum)
		if enBody, enErr := c.getCachedJSON(ctx, fmt.Sprintf("tv:%d:s:%d:en", tmdbID, seasonNum), enEndpoint); enErr == nil {
			var enRaw struct {
				Name       string `json:"name"`
				Overview   string `json:"overview"`
				PosterPath string `json:"poster_path"`
				Episodes   []struct {
					EpisodeNumber int     `json:"episode_number"`
					Name          string  `json:"name"`
					Overview      string  `json:"overview"`
					AirDate       string  `json:"air_date"`
					Runtime       int64   `json:"runtime"`
					VoteAverage   float64 `json:"vote_average"`
					StillPath     string  `json:"still_path"`
				} `json:"episodes"`
			}
			if json.Unmarshal(enBody, &enRaw) == nil {
				if meta.Name == "" {
					meta.Name = strings.TrimSpace(enRaw.Name)
				}
				if meta.Overview == "" {
					meta.Overview = strings.TrimSpace(enRaw.Overview)
				}
				if meta.PosterURL == "" {
					meta.PosterURL = c.imgURL(enRaw.PosterPath, "w500")
				}
				for _, ep := range enRaw.Episodes {
					cur, ok := meta.Episodes[ep.EpisodeNumber]
					if !ok {
						meta.Episodes[ep.EpisodeNumber] = TMDBEpisodeMeta{
							EpisodeNumber: ep.EpisodeNumber,
							Name:          strings.TrimSpace(ep.Name),
							Overview:      strings.TrimSpace(ep.Overview),
							AirDate:       strings.TrimSpace(ep.AirDate),
							RuntimeSecs:   float64(ep.Runtime * 60),
							Rating:        ep.VoteAverage,
							StillURL:      c.imgURL(ep.StillPath, "w500"),
						}
						continue
					}
					if cur.Name == "" {
						cur.Name = strings.TrimSpace(ep.Name)
					}
					if cur.Overview == "" {
						cur.Overview = strings.TrimSpace(ep.Overview)
					}
					if cur.AirDate == "" {
						cur.AirDate = strings.TrimSpace(ep.AirDate)
					}
					if cur.RuntimeSecs == 0 && ep.Runtime > 0 {
						cur.RuntimeSecs = float64(ep.Runtime * 60)
					}
					if cur.Rating == 0 && ep.VoteAverage > 0 {
						cur.Rating = ep.VoteAverage
					}
					if cur.StillURL == "" {
						cur.StillURL = c.imgURL(ep.StillPath, "w500")
					}
					meta.Episodes[ep.EpisodeNumber] = cur
				}
			}
		}
	}
	return meta, nil
}

type tmdbCredits struct {
	Cast []struct {
		ID          int64  `json:"id"`
		Name        string `json:"name"`
		Character   string `json:"character"`
		ProfilePath string `json:"profile_path"`
	} `json:"cast"`
	Crew []struct {
		ID          int64  `json:"id"`
		Name        string `json:"name"`
		Job         string `json:"job"`
		ProfilePath string `json:"profile_path"`
	} `json:"crew"`
}

func (c *TMDBClient) extractPeople(cr tmdbCredits) []PersonCredit {
	out := make([]PersonCredit, 0, 20)
	seen := map[string]bool{}
	for _, m := range cr.Crew {
		if m.Job != "Director" && m.Job != "Writer" && m.Job != "Screenplay" {
			continue
		}
		typ := "Director"
		if m.Job != "Director" {
			typ = "Writer"
		}
		key := strconv.FormatInt(m.ID, 10) + ":" + typ
		if seen[key] || strings.TrimSpace(m.Name) == "" {
			continue
		}
		seen[key] = true
		out = append(out, PersonCredit{
			ID:       "tmdb:person:" + strconv.FormatInt(m.ID, 10),
			TMDBID:   m.ID,
			Name:     strings.TrimSpace(m.Name),
			Role:     m.Job,
			Type:     typ,
			ImageURL: c.imgURL(m.ProfilePath, "w342"),
		})
	}
	limit := len(cr.Cast)
	if limit > 16 {
		limit = 16
	}
	for _, a := range cr.Cast[:limit] {
		if strings.TrimSpace(a.Name) == "" {
			continue
		}
		out = append(out, PersonCredit{
			ID:       "tmdb:person:" + strconv.FormatInt(a.ID, 10),
			TMDBID:   a.ID,
			Name:     strings.TrimSpace(a.Name),
			Role:     strings.TrimSpace(a.Character),
			Type:     "Actor",
			ImageURL: c.imgURL(a.ProfilePath, "w342"),
		})
	}
	return out
}

func parseDateYear(s string) int {
	if len(s) < 4 {
		return 0
	}
	y, err := strconv.Atoi(s[:4])
	if err != nil || y < 1880 || y > 2100 {
		return 0
	}
	return y
}
