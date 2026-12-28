package emby

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"
)

const (
	defaultSuggestLimit = 8
	maxSuggestLimit     = 15
	suggestTimeout      = 2500 * time.Millisecond
	suggestCacheTTL     = 5 * time.Minute
	suggestCacheMax     = 256
	suggestUserAgent    = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

// iqiyiSuggestBase 可在单测中指向 httptest.Server。
var iqiyiSuggestBase = "https://suggest.video.iqiyi.com/?if=pcw&key="

type suggestCacheEntry struct {
	items     []string
	expiresAt time.Time
}

type suggestCache struct {
	mu      sync.Mutex
	entries map[string]suggestCacheEntry
}

var defaultSuggestCache = &suggestCache{
	entries: make(map[string]suggestCacheEntry),
}

func (sc *suggestCache) get(key string) ([]string, bool) {
	sc.mu.Lock()
	defer sc.mu.Unlock()
	ent, ok := sc.entries[key]
	if !ok {
		return nil, false
	}
	if time.Now().After(ent.expiresAt) {
		delete(sc.entries, key)
		return nil, false
	}
	out := make([]string, len(ent.items))
	copy(out, ent.items)
	return out, true
}

func (sc *suggestCache) set(key string, items []string) {
	sc.mu.Lock()
	defer sc.mu.Unlock()
	now := time.Now()
	if len(sc.entries) >= suggestCacheMax {
		for k, v := range sc.entries {
			if now.After(v.expiresAt) {
				delete(sc.entries, k)
			}
		}
		if len(sc.entries) >= suggestCacheMax {
			var oldestKey string
			var oldestExp time.Time
			for k, v := range sc.entries {
				if oldestKey == "" || v.expiresAt.Before(oldestExp) {
					oldestKey = k
					oldestExp = v.expiresAt
				}
			}
			if oldestKey != "" {
				delete(sc.entries, oldestKey)
			}
		}
	}
	cp := make([]string, len(items))
	copy(cp, items)
	sc.entries[key] = suggestCacheEntry{
		items:     cp,
		expiresAt: now.Add(suggestCacheTTL),
	}
}

func (sc *suggestCache) clear() {
	sc.mu.Lock()
	defer sc.mu.Unlock()
	clear(sc.entries)
}

type iqiyiSuggestResp struct {
	Code string `json:"code"`
	Data []struct {
		Name string `json:"name"`
	} `json:"data"`
}

// 仅剥离末尾明显属于搜索长尾 SEO 的垃圾尾巴，不伤及正常片名。
var suggestNoiseSuffixes = []string{
	"免费观看电视剧",
	"免费观看电影",
	"免费观看完整版",
	"在线观看免费",
	"电影完整版中文",
	"电影完整版",
	"完整版中文",
	"高清完整版",
	"爱奇艺免费",
	"免费观看",
	"免费全集",
	"在线观看",
	"免费播放",
	"未删减版",
	"完整版",
	"免费",
}

var suggestTrailingEpRe = regexp.MustCompile(`\s*\d+集全$`)

func cleanSuggestTitle(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	for range 2 {
		changed := false
		for _, suf := range suggestNoiseSuffixes {
			if strings.HasSuffix(s, suf) {
				trimmed := strings.TrimSpace(strings.TrimSuffix(s, suf))
				if trimmed != "" {
					s = trimmed
					changed = true
					break
				}
			}
		}
		if next := strings.TrimSpace(suggestTrailingEpRe.ReplaceAllString(s, "")); next != "" && next != s {
			s = next
			changed = true
		}
		if !changed {
			break
		}
	}
	return s
}

func normalizeSuggestItems(rawNames []string, limit int) []string {
	if limit <= 0 {
		limit = defaultSuggestLimit
	}
	if limit > maxSuggestLimit {
		limit = maxSuggestLimit
	}
	seen := make(map[string]struct{}, limit)
	out := make([]string, 0, limit)
	for _, raw := range rawNames {
		cleaned := cleanSuggestTitle(raw)
		if cleaned == "" {
			continue
		}
		key := strings.ToLower(cleaned)
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}
		out = append(out, cleaned)
		if len(out) >= limit {
			break
		}
	}
	return out
}

// SearchSuggest 使用爱奇艺搜索联想接口获取首字母/关键词联想词。
// 任意非空输入（含单字母、中文、英文）都会触发；网络/上游异常时静默返回空切片。
func (c *Client) SearchSuggest(ctx context.Context, query string, limit int) []string {
	q := strings.TrimSpace(query)
	if q == "" {
		return []string{}
	}
	if limit <= 0 {
		limit = defaultSuggestLimit
	}
	if limit > maxSuggestLimit {
		limit = maxSuggestLimit
	}

	cacheKey := strings.ToLower(q)
	if cached, ok := defaultSuggestCache.get(cacheKey); ok {
		if len(cached) > limit {
			return cached[:limit]
		}
		return cached
	}

	reqCtx, cancel := context.WithTimeout(ctx, suggestTimeout)
	defer cancel()

	reqURL := iqiyiSuggestBase + url.QueryEscape(q)
	req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, reqURL, nil)
	if err != nil {
		return []string{}
	}
	req.Header.Set("User-Agent", suggestUserAgent)
	req.Header.Set("Referer", "https://www.iqiyi.com/")
	req.Header.Set("Accept", "application/json, text/plain, */*")

	httpClient := http.DefaultClient
	if c != nil && c.HTTP != nil {
		httpClient = c.HTTP
	}

	resp, err := httpClient.Do(req)
	if err != nil {
		return []string{}
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return []string{}
	}

	body, err := io.ReadAll(io.LimitReader(resp.Body, 256*1024))
	if err != nil {
		return []string{}
	}

	var parsed iqiyiSuggestResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return []string{}
	}

	rawNames := make([]string, 0, len(parsed.Data))
	for _, it := range parsed.Data {
		rawNames = append(rawNames, it.Name)
	}

	full := normalizeSuggestItems(rawNames, maxSuggestLimit)
	if len(full) > 0 {
		defaultSuggestCache.set(cacheKey, full)
	}
	if len(full) > limit {
		return full[:limit]
	}
	return full
}
