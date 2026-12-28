package localmedia

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/config"
	"linplayer/core/fsx"
	"linplayer/core/httpx"
	"linplayer/core/paths"
	"linplayer/core/translate"
)

const (
	AIModeOff      = "off"
	AIModeFallback = "fallback"
	AIModeAlways   = "always"

	aiBatchSize           = 40
	aiFallbackConfidence  = 0.60
	defaultAIBatchTimeout = 45 * time.Second
)

// ErrAIConfigInvalid 表示 AI 翻译/识别配置未填写完整（如缺少 API Key / BaseURL / Model）。
var ErrAIConfigInvalid = errors.New("localmedia: AI config invalid")

var (
	aiCodeFenceRe = regexp.MustCompile("(?s)```(?:json)?\\s*(.*?)\\s*```")
	aiDigitsRe    = regexp.MustCompile(`-?\d+`)
)

// AIRecognizeItem AI 批量语义识别返回的单条结构化结果（SPEC §4.4）。
// AI 只负责理解路径语义，绝不生成简介/演员/海报（元数据真相源统一为 TMDB）。
type AIRecognizeItem struct {
	Idx           int     `json:"idx"`
	MediaType     string  `json:"media_type"` // "movie" | "tv" | "unknown"
	Title         string  `json:"title"`
	OriginalTitle string  `json:"original_title,omitempty"`
	Year          int     `json:"year,omitempty"`
	Season        int     `json:"season,omitempty"`
	Episode       int     `json:"episode,omitempty"`
	TMDBQuery     string  `json:"tmdb_query,omitempty"`
	Confidence    float64 `json:"confidence"`
}

// AITemplateEntry 目录级路径模板缓存条目，避免同目录新增分集重复消耗 Token。
type AITemplateEntry struct {
	MediaType     string `json:"media_type"`
	Title         string `json:"title"`
	OriginalTitle string `json:"original_title,omitempty"`
	Year          int    `json:"year,omitempty"`
	Season        int    `json:"season,omitempty"`
	TMDBQuery     string `json:"tmdb_query,omitempty"`
	UpdatedAt     int64  `json:"updated_at"`
}

// AIRecognizer 复用 core/translate 的 OpenAI-Compatible LLM 配置进行批量路径语义识别。
type AIRecognizer struct {
	HTTPClient     *http.Client
	ConfigProvider func() translate.Config
	ModelOverride  string
	CachePath      string
	BatchTimeout   time.Duration // 单批请求超时，默认 45s

	cacheMu   sync.Mutex
	templates map[string]AITemplateEntry
	loaded    bool
}

// NewAIRecognizer 创建 AI 批量识别器。
func NewAIRecognizer(modelOverride string) *AIRecognizer {
	return &AIRecognizer{
		ModelOverride: strings.TrimSpace(modelOverride),
		CachePath:     filepath.Join(paths.Root(), "local_media", "ai_template_cache.json"),
	}
}

// ResolveTranslateConfig 从 core/config 读取用户已配置的 AI 翻译 LLM 配置，并应用可选模型覆写。
func (r *AIRecognizer) ResolveTranslateConfig() translate.Config {
	var cfg translate.Config
	if r != nil && r.ConfigProvider != nil {
		cfg = r.ConfigProvider()
	} else {
		p := config.Current().PrefsOf().AITranslateOf().Clamped()
		cfg = translate.Config{
			Provider: p.Provider,
			BaseURL:  p.BaseURL,
			APIKey:   p.APIKey,
			Model:    p.Model,
		}
	}
	cfg = cfg.Normalized()
	if r != nil && strings.TrimSpace(r.ModelOverride) != "" {
		cfg.Model = strings.TrimSpace(r.ModelOverride)
	}
	return cfg
}

// LookupDirTemplate 查询目录路径模板缓存（如某剧集目录先前已被 AI 识别过）。
func (r *AIRecognizer) LookupDirTemplate(dirPath string) (AITemplateEntry, bool) {
	if r == nil {
		return AITemplateEntry{}, false
	}
	key := normalizeDirTemplateKey(dirPath)
	if key == "" {
		return AITemplateEntry{}, false
	}
	r.cacheMu.Lock()
	defer r.cacheMu.Unlock()
	r.ensureCacheLoadedLocked()
	e, ok := r.templates[key]
	return e, ok
}

// SaveDirTemplate 写入目录路径模板缓存并原子落盘。
func (r *AIRecognizer) SaveDirTemplate(dirPath string, entry AITemplateEntry) {
	if r == nil || strings.TrimSpace(entry.Title) == "" {
		return
	}
	key := normalizeDirTemplateKey(dirPath)
	if key == "" {
		return
	}
	entry.UpdatedAt = time.Now().Unix()
	r.cacheMu.Lock()
	r.ensureCacheLoadedLocked()
	r.templates[key] = entry
	snapshot := make(map[string]AITemplateEntry, len(r.templates))
	for k, v := range r.templates {
		snapshot[k] = v
	}
	cachePath := r.CachePath
	r.cacheMu.Unlock()

	if cachePath != "" {
		if b, err := json.MarshalIndent(snapshot, "", "  "); err == nil {
			_ = fsx.WriteFileAtomic(cachePath, b, 0o644)
		}
	}
}

func (r *AIRecognizer) ensureCacheLoadedLocked() {
	if r.loaded {
		return
	}
	r.loaded = true
	r.templates = map[string]AITemplateEntry{}
	if r.CachePath == "" {
		return
	}
	b, err := os.ReadFile(r.CachePath)
	if err != nil {
		return
	}
	var m map[string]AITemplateEntry
	if json.Unmarshal(b, &m) == nil && m != nil {
		r.templates = m
	}
}

func normalizeDirTemplateKey(dirPath string) string {
	d := strings.Trim(strings.ReplaceAll(strings.TrimSpace(dirPath), "\\", "/"), "/")
	if d == "" || d == "." {
		return ""
	}
	// 禁止把通用容器目录（如 Downloads / Movies / TV）写入目录级模板缓存，防止污染不同影视
	if isGenericContainerDir(path.Base(d)) {
		return ""
	}
	return strings.ToLower(d)
}

// RecognizeBatch 将一组相对路径（自动按 40 条分批）提交给 LLM 识别结构化影视信息。
// 返回下标 -> AIRecognizeItem 映射。单批非限流/非取消失败自动降级继续处理后续批次，不阻塞整次扫描。
func (r *AIRecognizer) RecognizeBatch(ctx context.Context, relPaths []string) (map[int]AIRecognizeItem, error) {
	if len(relPaths) == 0 {
		return map[int]AIRecognizeItem{}, nil
	}
	cfg := r.ResolveTranslateConfig()
	if err := cfg.Validate(); err != nil {
		return nil, fmt.Errorf("%w: %v", ErrAIConfigInvalid, err)
	}

	timeout := r.BatchTimeout
	if timeout <= 0 {
		timeout = defaultAIBatchTimeout
	}

	out := make(map[int]AIRecognizeItem, len(relPaths))
	var lastErr error
	for start := 0; start < len(relPaths); start += aiBatchSize {
		if ctx.Err() != nil {
			return out, ctx.Err()
		}
		end := start + aiBatchSize
		if end > len(relPaths) {
			end = len(relPaths)
		}
		chunk := relPaths[start:end]
		batchCtx, cancel := context.WithTimeout(ctx, timeout)
		items, err := r.callBatch(batchCtx, cfg, chunk)
		cancel()
		if err != nil {
			if errors.Is(err, ErrRateLimited) || errors.Is(err, context.Canceled) {
				return out, err
			}
			// 单批超时或返回异常时降级跳过，不中断后续批次与整次扫描
			lastErr = err
			continue
		}
		for _, it := range items {
			if it.Idx < 0 || it.Idx >= len(chunk) {
				continue
			}
			globalIdx := start + it.Idx
			it.Idx = globalIdx
			it.MediaType = normalizeMediaType(it.MediaType)
			it.Title = strings.TrimSpace(it.Title)
			it.OriginalTitle = strings.TrimSpace(it.OriginalTitle)
			it.TMDBQuery = strings.TrimSpace(it.TMDBQuery)
			if it.TMDBQuery == "" {
				it.TMDBQuery = it.Title
			}
			out[globalIdx] = it

			// 为非通用剧集目录写入路径模板缓存
			if it.MediaType == "tv" && it.Title != "" && it.Confidence >= 0.70 {
				dir := path.Dir(strings.ReplaceAll(chunk[it.Idx-start], "\\", "/"))
				if dir != "" && dir != "." {
					r.SaveDirTemplate(dir, AITemplateEntry{
						MediaType:     "tv",
						Title:         it.Title,
						OriginalTitle: it.OriginalTitle,
						Year:          it.Year,
						Season:        it.Season,
						TMDBQuery:     it.TMDBQuery,
					})
				}
			}
		}
	}
	if len(out) == 0 && lastErr != nil {
		return out, lastErr
	}
	return out, nil
}

func (r *AIRecognizer) callBatch(ctx context.Context, cfg translate.Config, chunk []string) ([]AIRecognizeItem, error) {
	type inputLine struct {
		Idx  int    `json:"idx"`
		Path string `json:"path"`
	}
	lines := make([]inputLine, len(chunk))
	for i, p := range chunk {
		lines[i] = inputLine{Idx: i, Path: p}
	}
	userPayload, _ := json.Marshal(lines)

	sysPrompt := `You are a precision media filename & folder path parser for a Chinese/international video library (TMDB matching).
Given a JSON array of {"idx": number, "path": string} relative video paths, infer structured movie/TV metadata strictly from the path text.
Rules:
1. Extract ONLY: idx (int), media_type ("movie" | "tv" | "unknown"), title (clean official title without fansub/resolution/codec/subtitle/edition noise), original_title (optional), year (int, 0 if unknown), season (int, 0 for OVA/SP/Specials, 1+ for regular seasons), episode (int, 0 for movies), tmdb_query (the cleanest title string best for TMDB search), confidence (float 0.0-1.0).
2. Handle Chinese fansub tags (e.g. [VCB-Studio], [Ma10p_1080p]), Chinese season/episode (第一季, 第01集, 第12话, 全24集), bare numbers (01.mp4, 01v2.mkv using parent folder), OVA/SP/Specials (season=0), and bilingual titles (split cleanly into title + original_title, never concatenate both in tmdb_query).
3. NEVER invent plot synopsis, cast, or poster URLs.
4. Output ONLY strictly valid JSON object with no markdown or prose:
{"items":[{"idx":0,"media_type":"tv","title":"...","original_title":"...","year":2023,"season":1,"episode":1,"tmdb_query":"...","confidence":0.9}]}`

	reqBody := map[string]any{
		"model":       cfg.Model,
		"temperature": 0.1,
		"messages": []map[string]string{
			{"role": "system", "content": sysPrompt},
			{"role": "user", "content": string(userPayload)},
		},
	}
	rawReq, err := json.Marshal(reqBody)
	if err != nil {
		return nil, err
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, cfg.ChatCompletionsURL(), bytes.NewReader(rawReq))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if cfg.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+cfg.APIKey)
	}

	hc := r.HTTPClient
	if hc == nil {
		hc = httpx.Client()
	}
	resp, err := hc.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode == http.StatusForbidden {
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		if msg := strings.TrimSpace(string(body)); msg != "" {
			return nil, fmt.Errorf("%w: AI HTTP %d: %s", ErrRateLimited, resp.StatusCode, msg)
		}
		return nil, fmt.Errorf("%w: AI HTTP %d", ErrRateLimited, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 2<<20))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("localmedia: AI HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}

	var chatResp struct {
		Choices []struct {
			Message struct {
				Content string `json:"content"`
			} `json:"message"`
		} `json:"choices"`
	}
	if err := json.Unmarshal(body, &chatResp); err != nil {
		return nil, fmt.Errorf("localmedia: AI response decode failed: %w", err)
	}
	if len(chatResp.Choices) == 0 {
		return nil, fmt.Errorf("localmedia: AI returned empty choices")
	}
	return ParseAIRecognizeJSON(chatResp.Choices[0].Message.Content)
}

// ParseAIRecognizeJSON 从模型文本中容错提取识别结果：
// 兼容 ```json 代码块、前后废话文本、裸数组 [...]、字段类型偏差（如字符串数字/clean_title）及截断修复。
func ParseAIRecognizeJSON(raw string) ([]AIRecognizeItem, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return nil, fmt.Errorf("localmedia: empty AI response")
	}

	// 1. 优先提取任意位置的 ```json ... ``` 代码块（容忍前后废话文本）
	if m := aiCodeFenceRe.FindStringSubmatch(s); len(m) == 2 && strings.TrimSpace(m[1]) != "" {
		s = strings.TrimSpace(m[1])
	}

	// 2. 尝试标准解析：{"items":[...]} / {"results":[...]} / {"data":[...]} 或裸数组 [...]
	if items, ok := tryDecodeAIJSONPayload(s); ok {
		return items, nil
	}

	// 3. 尝试截取最外层 {...} 或 [...] 后再解析
	if sub := extractOuterJSON(s); sub != "" && sub != s {
		if items, ok := tryDecodeAIJSONPayload(sub); ok {
			return items, nil
		}
	}

	// 4. 截断/尾逗号容错修复：逐个提取完整的 JSON 对象 {...}
	if recovered := recoverCompleteAIItems(s); len(recovered) > 0 {
		return recovered, nil
	}

	return nil, fmt.Errorf("localmedia: parse AI JSON items failed")
}

func tryDecodeAIJSONPayload(s string) ([]AIRecognizeItem, bool) {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil, false
	}
	// 裸数组 [...]
	if strings.HasPrefix(s, "[") {
		var rawList []map[string]any
		if json.Unmarshal([]byte(s), &rawList) == nil {
			return convertRawAIItems(rawList), true
		}
		return nil, false
	}
	// 包装对象 {"items": [...]} / {"results": [...]} / {"data": [...]}
	var obj map[string]json.RawMessage
	if json.Unmarshal([]byte(s), &obj) != nil {
		return nil, false
	}
	for _, key := range []string{"items", "results", "data"} {
		rawArr, ok := obj[key]
		if !ok {
			continue
		}
		var rawList []map[string]any
		if json.Unmarshal(rawArr, &rawList) == nil {
			return convertRawAIItems(rawList), true
		}
	}
	return nil, false
}

func extractOuterJSON(s string) string {
	objStart := strings.IndexByte(s, '{')
	arrStart := strings.IndexByte(s, '[')
	switch {
	case arrStart >= 0 && (objStart < 0 || arrStart < objStart):
		if end := strings.LastIndexByte(s, ']'); end > arrStart {
			return s[arrStart : end+1]
		}
	case objStart >= 0:
		if end := strings.LastIndexByte(s, '}'); end > objStart {
			return s[objStart : end+1]
		}
	}
	return ""
}

// recoverCompleteAIItems 从被截断或含尾逗号的 JSON 数组文本中抢救所有已闭合的条目对象。
func recoverCompleteAIItems(s string) []AIRecognizeItem {
	// 定位数组起点 '['（优先在 "items"/"results"/"data" 之后）
	start := strings.IndexByte(s, '[')
	if start < 0 {
		return nil
	}
	body := s[start+1:]
	var rawList []map[string]any
	depth := 0
	inStr := false
	escaped := false
	objStart := -1

	for i := 0; i < len(body); i++ {
		ch := body[i]
		if inStr {
			if escaped {
				escaped = false
				continue
			}
			if ch == '\\' {
				escaped = true
				continue
			}
			if ch == '"' {
				inStr = false
			}
			continue
		}
		switch ch {
		case '"':
			inStr = true
		case '{':
			if depth == 0 {
				objStart = i
			}
			depth++
		case '}':
			if depth > 0 {
				depth--
				if depth == 0 && objStart >= 0 {
					chunk := body[objStart : i+1]
					var m map[string]any
					if json.Unmarshal([]byte(chunk), &m) == nil {
						rawList = append(rawList, m)
					}
					objStart = -1
				}
			}
		}
	}
	if len(rawList) == 0 {
		return nil
	}
	return convertRawAIItems(rawList)
}

func convertRawAIItems(rawList []map[string]any) []AIRecognizeItem {
	out := make([]AIRecognizeItem, 0, len(rawList))
	for _, m := range rawList {
		if m == nil {
			continue
		}
		it := AIRecognizeItem{
			Idx:           coerceInt(m["idx"], -1),
			MediaType:     coerceStr(m["media_type"]),
			Title:         coerceStr(m["title"]),
			OriginalTitle: coerceStr(m["original_title"]),
			Year:          coerceInt(m["year"], 0),
			Season:        coerceInt(m["season"], 0),
			Episode:       coerceInt(m["episode"], 0),
			TMDBQuery:     coerceStr(m["tmdb_query"]),
			Confidence:    coerceFloat(m["confidence"], 0.8),
		}
		if it.Title == "" {
			it.Title = coerceStr(m["clean_title"])
		}
		if it.TMDBQuery == "" {
			it.TMDBQuery = coerceStr(m["clean_title"])
		}
		if it.Confidence > 1.0 && it.Confidence <= 100.0 {
			it.Confidence = it.Confidence / 100.0
		}
		if it.Confidence < 0 {
			it.Confidence = 0
		}
		if it.Confidence > 1 {
			it.Confidence = 1
		}
		out = append(out, it)
	}
	return out
}

func coerceStr(v any) string {
	switch x := v.(type) {
	case string:
		return strings.TrimSpace(x)
	case float64:
		if x == float64(int64(x)) {
			return strconv.FormatInt(int64(x), 10)
		}
		return strconv.FormatFloat(x, 'f', -1, 64)
	default:
		return ""
	}
}

func coerceInt(v any, def int) int {
	switch x := v.(type) {
	case float64:
		return int(x)
	case int:
		return x
	case int64:
		return int(x)
	case string:
		s := strings.TrimSpace(x)
		if s == "" {
			return def
		}
		if n, err := strconv.Atoi(s); err == nil {
			return n
		}
		if m := aiDigitsRe.FindString(s); m != "" {
			if n, err := strconv.Atoi(m); err == nil {
				return n
			}
		}
		return def
	default:
		return def
	}
}

func coerceFloat(v any, def float64) float64 {
	switch x := v.(type) {
	case float64:
		return x
	case int:
		return float64(x)
	case string:
		s := strings.TrimSpace(strings.TrimSuffix(strings.TrimSpace(x), "%"))
		if s == "" {
			return def
		}
		if f, err := strconv.ParseFloat(s, 64); err == nil {
			return f
		}
		return def
	default:
		return def
	}
}

func normalizeMediaType(t string) string {
	switch strings.ToLower(strings.TrimSpace(t)) {
	case "movie", "film":
		return "movie"
	case "tv", "series", "show", "anime":
		return "tv"
	default:
		return "unknown"
	}
}
