package sync

// Trakt → Ducklog 一键记录迁移。
//
// 关键防错配约定（来自 Ducklog 接入文档 §5.3）：
//   - Ducklog 中 `ids.trakt` 直接等于 TMDB ID，而 Trakt 返回的 `ids.trakt` 是 Trakt 内部 ID。
//   - 迁移写入 Ducklog 时必须**剥离 `ids.trakt` 与 `ids.slug`**，仅保留 `tmdb` / `imdb` / `tvdb`，
//     让 Ducklog 按 `tmdb → imdb → tvdb` 精确匹配，杜绝错配。
//   - Ducklog POST 限流：突发 10 次、每秒恢复 1 次，单请求上限 4 MiB。
//     按批提交并自动处理 429 Retry-After；重复项由 Ducklog 服务端自动去重，天然幂等。

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"

	"linplayer/core/bus"
	"linplayer/core/httpx"
)

// MigrateTraktToDucklogOptions 迁移可选项（由前端二次确认弹窗传入）。
type MigrateTraktToDucklogOptions struct {
	IncludeHistory   bool `json:"include_history"`
	IncludeWatchlist bool `json:"include_watchlist"`
	IncludeFavorites bool `json:"include_favorites"`
}

// MigrateTraktToDucklogResult 迁移结果汇总。
type MigrateTraktToDucklogResult struct {
	HistoryMoviesAdded    int      `json:"history_movies_added"`
	HistoryEpisodesAdded  int      `json:"history_episodes_added"`
	HistoryNotFound       int      `json:"history_not_found"`
	WatchlistMoviesAdded  int      `json:"watchlist_movies_added"`
	WatchlistShowsAdded   int      `json:"watchlist_shows_added"`
	WatchlistExisting     int      `json:"watchlist_existing"`
	WatchlistNotFound     int      `json:"watchlist_not_found"`
	FavoritesAdded        int      `json:"favorites_added"`
	FavoritesExisting     int      `json:"favorites_existing"`
	FavoritesSkippedLimit int      `json:"favorites_skipped_limit"`
	FavoritesNotFound     int      `json:"favorites_not_found"`
	Warnings              []string `json:"warnings,omitempty"`
}

const (
	migratePageLimit       = 100
	migrateMaxPages        = 200
	migrateBatchSize       = 200
	ducklogFavoritesMaxCap = 100
)

func boolArgDefault(a map[string]any, k string, def bool) bool {
	if a == nil {
		return def
	}
	v, ok := a[k]
	if !ok || v == nil {
		return def
	}
	if b, ok := v.(bool); ok {
		return b
	}
	return def
}

// cleanExternalIDs 剥离 ids.trakt 和 ids.slug，仅保留 tmdb / imdb / tvdb。
func cleanExternalIDs(raw any) map[string]any {
	m, _ := raw.(map[string]any)
	if len(m) == 0 {
		return nil
	}
	out := map[string]any{}
	if v, ok := m["tmdb"].(float64); ok && v > 0 {
		out["tmdb"] = int64(v)
	}
	if v, ok := m["imdb"].(string); ok && strings.TrimSpace(v) != "" {
		out["imdb"] = strings.TrimSpace(v)
	}
	if v, ok := m["tvdb"].(float64); ok && v > 0 {
		out["tvdb"] = int64(v)
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

func externalIDKey(ids map[string]any) string {
	if v, ok := ids["tmdb"].(int64); ok && v > 0 {
		return fmt.Sprintf("tmdb:%d", v)
	}
	if v, ok := ids["imdb"].(string); ok && v != "" {
		return "imdb:" + v
	}
	if v, ok := ids["tvdb"].(int64); ok && v > 0 {
		return fmt.Sprintf("tvdb:%d", v)
	}
	return ""
}

// MigrateTraktToDucklog 执行 Trakt → Ducklog 迁移。
func MigrateTraktToDucklog(ctx context.Context, opt MigrateTraktToDucklogOptions) (*MigrateTraktToDucklogResult, error) {
	if !opt.IncludeHistory && !opt.IncludeWatchlist && !opt.IncludeFavorites {
		return nil, bus.NewErr(bus.EInvalid, "请至少勾选一项要迁移的数据")
	}
	traktAcc := Load("trakt")
	if traktAcc == nil {
		return nil, bus.NewErr(bus.EAuth, "还没有连接 Trakt，请先登录 Trakt")
	}
	duckAcc := Load("ducklog")
	if duckAcc == nil {
		return nil, bus.NewErr(bus.EAuth, "还没有连接 Ducklog，请先登录 Ducklog")
	}
	traktAcc = TraktEnsureValid(ctx, traktAcc)
	if traktAcc == nil {
		return nil, bus.NewErr(bus.EAuth, "Trakt 登录已过期，请重新连接")
	}
	duckAcc = DucklogEnsureValid(ctx, duckAcc)
	if duckAcc == nil {
		return nil, bus.NewErr(bus.EAuth, "Ducklog 登录已过期，请重新连接")
	}

	res := &MigrateTraktToDucklogResult{}

	if opt.IncludeHistory {
		if err := migrateTraktHistory(ctx, traktAcc, duckAcc, res); err != nil {
			return nil, err
		}
	}
	if opt.IncludeWatchlist {
		if err := migrateTraktWatchlist(ctx, traktAcc, duckAcc, res); err != nil {
			return nil, err
		}
	}
	if opt.IncludeFavorites {
		if err := migrateTraktFavorites(ctx, traktAcc, duckAcc, res); err != nil {
			return nil, err
		}
	}

	return res, nil
}

func migrateTraktHistory(ctx context.Context, traktAcc, duckAcc *Account, res *MigrateTraktToDucklogResult) error {
	// 1. 电影观看历史
	movieRows, err := fetchTraktAllPages(ctx, traktAcc, "/sync/history/movies")
	if err != nil {
		return bus.NewErr(bus.EUpstream, "读取 Trakt 电影观看历史失败: %v", err)
	}
	movies := make([]map[string]any, 0, len(movieRows))
	for _, row := range movieRows {
		m, _ := row["movie"].(map[string]any)
		if m == nil {
			continue
		}
		ids := cleanExternalIDs(m["ids"])
		if ids == nil {
			res.HistoryNotFound++
			continue
		}
		entry := map[string]any{"ids": ids}
		if t := jstr(m, "title"); t != "" {
			entry["title"] = t
		}
		if y, ok := m["year"].(float64); ok && y > 0 {
			entry["year"] = int(y)
		}
		if wa := jstr(row, "watched_at"); wa != "" {
			entry["watched_at"] = wa
		}
		movies = append(movies, entry)
	}
	for i := 0; i < len(movies); i += migrateBatchSize {
		end := i + migrateBatchSize
		if end > len(movies) {
			end = len(movies)
		}
		resp, err := postDucklogAPI(ctx, duckAcc, "/sync/history", map[string]any{"movies": movies[i:end]})
		if err != nil {
			return bus.NewErr(bus.EUpstream, "写入 Ducklog 电影历史失败: %v", err)
		}
		res.HistoryMoviesAdded += nestedInt(resp, "added", "movies")
		res.HistoryNotFound += nestedLen(resp, "not_found", "movies")
	}

	// 2. 剧集单集观看历史（按 show -> season -> episodes 分组，保留每条 watched_at）
	epRows, err := fetchTraktAllPages(ctx, traktAcc, "/sync/history/episodes")
	if err != nil {
		return bus.NewErr(bus.EUpstream, "读取 Trakt 剧集观看历史失败: %v", err)
	}

	type epItem struct {
		number    int
		watchedAt string
	}
	type showGroup struct {
		ids     map[string]any
		title   string
		year    int
		seasons map[int][]epItem
	}
	var showOrder []string
	groups := map[string]*showGroup{}

	for _, row := range epRows {
		show, _ := row["show"].(map[string]any)
		ep, _ := row["episode"].(map[string]any)
		if show == nil || ep == nil {
			continue
		}
		ids := cleanExternalIDs(show["ids"])
		if ids == nil {
			res.HistoryNotFound++
			continue
		}
		sNum, hasS := ep["season"].(float64)
		eNum, hasE := ep["number"].(float64)
		if !hasS || !hasE {
			res.HistoryNotFound++
			continue
		}
		key := externalIDKey(ids)
		g, exists := groups[key]
		if !exists {
			g = &showGroup{
				ids:     ids,
				title:   jstr(show, "title"),
				seasons: map[int][]epItem{},
			}
			if y, ok := show["year"].(float64); ok && y > 0 {
				g.year = int(y)
			}
			groups[key] = g
			showOrder = append(showOrder, key)
		}
		sn := int(sNum)
		g.seasons[sn] = append(g.seasons[sn], epItem{
			number:    int(eNum),
			watchedAt: jstr(row, "watched_at"),
		})
	}

	// 按每个 batch 约 migrateBatchSize 集切分提交，避免单请求过大
	var batchShows []map[string]any
	batchEpCount := 0
	flushShows := func() error {
		if len(batchShows) == 0 {
			return nil
		}
		resp, err := postDucklogAPI(ctx, duckAcc, "/sync/history", map[string]any{"shows": batchShows})
		if err != nil {
			return bus.NewErr(bus.EUpstream, "写入 Ducklog 剧集历史失败: %v", err)
		}
		res.HistoryEpisodesAdded += nestedInt(resp, "added", "episodes")
		res.HistoryNotFound += nestedLen(resp, "not_found", "shows") + nestedLen(resp, "not_found", "episodes")
		batchShows = nil
		batchEpCount = 0
		return nil
	}

	for _, key := range showOrder {
		g := groups[key]
		curSeasons := make([]map[string]any, 0, len(g.seasons))
		curCount := 0
		for sn, eps := range g.seasons {
			epList := make([]map[string]any, 0, len(eps))
			for _, e := range eps {
				item := map[string]any{"number": e.number}
				if e.watchedAt != "" {
					item["watched_at"] = e.watchedAt
				}
				epList = append(epList, item)
			}
			curSeasons = append(curSeasons, map[string]any{
				"number":   sn,
				"episodes": epList,
			})
			curCount += len(epList)
		}
		if batchEpCount > 0 && batchEpCount+curCount > migrateBatchSize {
			if err := flushShows(); err != nil {
				return err
			}
		}
		showObj := map[string]any{
			"ids":     g.ids,
			"seasons": curSeasons,
		}
		if g.title != "" {
			showObj["title"] = g.title
		}
		if g.year > 0 {
			showObj["year"] = g.year
		}
		batchShows = append(batchShows, showObj)
		batchEpCount += curCount
		if batchEpCount >= migrateBatchSize {
			if err := flushShows(); err != nil {
				return err
			}
		}
	}
	return flushShows()
}

func migrateTraktWatchlist(ctx context.Context, traktAcc, duckAcc *Account, res *MigrateTraktToDucklogResult) error {
	movieRows, err := fetchTraktAllPages(ctx, traktAcc, "/sync/watchlist/movies")
	if err != nil {
		return bus.NewErr(bus.EUpstream, "读取 Trakt 电影待看失败: %v", err)
	}
	showRows, err := fetchTraktAllPages(ctx, traktAcc, "/sync/watchlist/shows")
	if err != nil {
		return bus.NewErr(bus.EUpstream, "读取 Trakt 剧集待看失败: %v", err)
	}

	movies := extractMediaItems(movieRows, "movie", &res.WatchlistNotFound)
	shows := extractMediaItems(showRows, "show", &res.WatchlistNotFound)

	for i := 0; i < len(movies); i += migrateBatchSize {
		end := i + migrateBatchSize
		if end > len(movies) {
			end = len(movies)
		}
		resp, err := postDucklogAPI(ctx, duckAcc, "/sync/watchlist", map[string]any{"movies": movies[i:end]})
		if err != nil {
			return bus.NewErr(bus.EUpstream, "写入 Ducklog 电影待看失败: %v", err)
		}
		res.WatchlistMoviesAdded += nestedInt(resp, "added", "movies")
		res.WatchlistExisting += nestedInt(resp, "existing", "movies")
		res.WatchlistNotFound += nestedLen(resp, "not_found", "movies")
	}
	for i := 0; i < len(shows); i += migrateBatchSize {
		end := i + migrateBatchSize
		if end > len(shows) {
			end = len(shows)
		}
		resp, err := postDucklogAPI(ctx, duckAcc, "/sync/watchlist", map[string]any{"shows": shows[i:end]})
		if err != nil {
			return bus.NewErr(bus.EUpstream, "写入 Ducklog 剧集待看失败: %v", err)
		}
		res.WatchlistShowsAdded += nestedInt(resp, "added", "shows")
		res.WatchlistExisting += nestedInt(resp, "existing", "shows")
		res.WatchlistNotFound += nestedLen(resp, "not_found", "shows")
	}
	return nil
}

func migrateTraktFavorites(ctx context.Context, traktAcc, duckAcc *Account, res *MigrateTraktToDucklogResult) error {
	movieRows, err := fetchTraktAllPages(ctx, traktAcc, "/sync/favorites/movies")
	if err != nil {
		// 部分旧账号或 Trakt 侧异常时降级为 warning，不阻断整体迁移
		res.Warnings = append(res.Warnings, fmt.Sprintf("读取 Trakt 电影收藏失败: %v", err))
		movieRows = nil
	}
	showRows, err := fetchTraktAllPages(ctx, traktAcc, "/sync/favorites/shows")
	if err != nil {
		res.Warnings = append(res.Warnings, fmt.Sprintf("读取 Trakt 剧集收藏失败: %v", err))
		showRows = nil
	}

	movies := extractMediaItems(movieRows, "movie", &res.FavoritesNotFound)
	shows := extractMediaItems(showRows, "show", &res.FavoritesNotFound)
	total := len(movies) + len(shows)
	if total == 0 {
		return nil
	}
	// Ducklog 收藏上限 100 部（超出整批返回 420），这里主动截断并提示。
	if total > ducklogFavoritesMaxCap {
		res.FavoritesSkippedLimit = total - ducklogFavoritesMaxCap
		if len(movies) >= ducklogFavoritesMaxCap {
			movies = movies[:ducklogFavoritesMaxCap]
			shows = nil
		} else {
			shows = shows[:ducklogFavoritesMaxCap-len(movies)]
		}
		res.Warnings = append(res.Warnings, fmt.Sprintf("Ducklog 收藏上限为 100 部，已跳过超出上限的 %d 部作品", res.FavoritesSkippedLimit))
	}

	payload := map[string]any{}
	if len(movies) > 0 {
		payload["movies"] = movies
	}
	if len(shows) > 0 {
		payload["shows"] = shows
	}
	resp, status, err := postDucklogAPIRaw(ctx, duckAcc, "/sync/favorites", payload)
	if err != nil {
		if status == 420 {
			res.Warnings = append(res.Warnings, "Ducklog 收藏已达 100 部上限，未能写入更多收藏")
			return nil
		}
		return bus.NewErr(bus.EUpstream, "写入 Ducklog 收藏失败: %v", err)
	}
	res.FavoritesAdded += nestedInt(resp, "added", "movies") + nestedInt(resp, "added", "shows")
	res.FavoritesExisting += nestedInt(resp, "existing", "movies") + nestedInt(resp, "existing", "shows")
	res.FavoritesNotFound += nestedLen(resp, "not_found", "movies") + nestedLen(resp, "not_found", "shows")
	return nil
}

func extractMediaItems(rows []map[string]any, field string, notFound *int) []map[string]any {
	out := make([]map[string]any, 0, len(rows))
	for _, row := range rows {
		m, _ := row[field].(map[string]any)
		if m == nil {
			continue
		}
		ids := cleanExternalIDs(m["ids"])
		if ids == nil {
			*notFound++
			continue
		}
		item := map[string]any{"ids": ids}
		if t := jstr(m, "title"); t != "" {
			item["title"] = t
		}
		if y, ok := m["year"].(float64); ok && y > 0 {
			item["year"] = int(y)
		}
		out = append(out, item)
	}
	return out
}

func fetchTraktAllPages(ctx context.Context, acc *Account, apiPath string) ([]map[string]any, error) {
	var all []map[string]any
	cur := acc
	for page := 1; page <= migrateMaxPages; page++ {
		u := fmt.Sprintf("%s%s?page=%d&limit=%d", strings.TrimRight(TraktAPI, "/"), apiPath, page, migratePageLimit)
		rows, pageCount, nextAcc, err := traktGetPage(ctx, cur, u)
		if err != nil {
			return nil, err
		}
		cur = nextAcc
		all = append(all, rows...)
		if pageCount > 0 {
			if page >= pageCount {
				break
			}
		} else if len(rows) < migratePageLimit {
			break
		}
	}
	return all, nil
}

func traktGetPage(ctx context.Context, acc *Account, u string) ([]map[string]any, int, *Account, error) {
	cur := acc
	for attempt := 0; attempt < 3; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
		if err != nil {
			return nil, 0, cur, err
		}
		req.Header = toHeader(traktAPIHeaders(cur.AccessToken))
		resp, err := httpx.Client().Do(req)
		if err != nil {
			return nil, 0, cur, err
		}
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
		resp.Body.Close()

		if resp.StatusCode == 401 && attempt == 0 {
			if fresh := TraktForceRefresh(ctx, cur); fresh != nil {
				cur = fresh
				continue
			}
		}
		if resp.StatusCode == 429 && attempt < 2 {
			if err := sleepRetryAfter(ctx, resp.Header.Get("Retry-After")); err != nil {
				return nil, 0, cur, err
			}
			continue
		}
		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			return nil, 0, cur, fmt.Errorf("HTTP %d", resp.StatusCode)
		}
		var rows []map[string]any
		if len(bytes.TrimSpace(raw)) > 0 {
			if err := json.Unmarshal(raw, &rows); err != nil {
				return nil, 0, cur, err
			}
		}
		pageCount, _ := strconv.Atoi(strings.TrimSpace(resp.Header.Get("X-Pagination-Page-Count")))
		return rows, pageCount, cur, nil
	}
	return nil, 0, cur, fmt.Errorf("Trakt 请求重试次数已用尽")
}

func postDucklogAPI(ctx context.Context, acc *Account, apiPath string, payload any) (map[string]any, error) {
	res, _, err := postDucklogAPIRaw(ctx, acc, apiPath, payload)
	return res, err
}

func postDucklogAPIRaw(ctx context.Context, acc *Account, apiPath string, payload any) (map[string]any, int, error) {
	bodyBytes, err := json.Marshal(payload)
	if err != nil {
		return nil, 0, err
	}
	u := strings.TrimRight(DucklogAPI, "/") + apiPath
	cur := acc
	for attempt := 0; attempt < 4; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, bytes.NewReader(bodyBytes))
		if err != nil {
			return nil, 0, err
		}
		req.Header = toHeader(ducklogAPIHeaders(cur.AccessToken))
		resp, err := httpx.Client().Do(req)
		if err != nil {
			return nil, 0, err
		}
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
		resp.Body.Close()

		if resp.StatusCode == 401 && attempt == 0 {
			if fresh := DucklogForceRefresh(ctx, cur); fresh != nil {
				cur = fresh
				continue
			}
		}
		if resp.StatusCode == 429 && attempt < 3 {
			if err := sleepRetryAfter(ctx, resp.Header.Get("Retry-After")); err != nil {
				return nil, 429, err
			}
			continue
		}
		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			return nil, resp.StatusCode, fmt.Errorf("HTTP %d: %s", resp.StatusCode, extractProxyError(raw, truncate(string(raw), 160)))
		}
		var out map[string]any
		if len(bytes.TrimSpace(raw)) > 0 {
			_ = json.Unmarshal(raw, &out)
		}
		return out, resp.StatusCode, nil
	}
	return nil, 429, fmt.Errorf("Ducklog 触发限流，请稍后再试")
}

func sleepRetryAfter(ctx context.Context, header string) error {
	sec, err := strconv.Atoi(strings.TrimSpace(header))
	if err != nil || sec <= 0 {
		sec = 1
	}
	if sec > 15 {
		sec = 15
	}
	t := time.NewTimer(time.Duration(sec) * time.Second)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

func nestedInt(m map[string]any, k1, k2 string) int {
	if m == nil {
		return 0
	}
	sub, _ := m[k1].(map[string]any)
	if sub == nil {
		return 0
	}
	if v, ok := sub[k2].(float64); ok {
		return int(v)
	}
	return 0
}

func nestedLen(m map[string]any, k1, k2 string) int {
	if m == nil {
		return 0
	}
	sub, _ := m[k1].(map[string]any)
	if sub == nil {
		return 0
	}
	if arr, ok := sub[k2].([]any); ok {
		return len(arr)
	}
	return 0
}
