package localmedia

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path"
	"path/filepath"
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
	return strings.ToLower(d)
}

// RecognizeBatch 将一组相对路径（自动按 40 条分批）提交给 LLM 识别结构化影视信息。
// 返回下标 -> AIRecognizeItem 映射。
func (r *AIRecognizer) RecognizeBatch(ctx context.Context, relPaths []string) (map[int]AIRecognizeItem, error) {
	if len(relPaths) == 0 {
		return map[int]AIRecognizeItem{}, nil
	}
	cfg := r.ResolveTranslateConfig()
	if err := cfg.Validate(); err != nil {
		return nil, fmt.Errorf("localmedia: AI config invalid: %w", err)
	}

	out := make(map[int]AIRecognizeItem, len(relPaths))
	for start := 0; start < len(relPaths); start += aiBatchSize {
		end := start + aiBatchSize
		if end > len(relPaths) {
			end = len(relPaths)
		}
		chunk := relPaths[start:end]
		items, err := r.callBatch(ctx, cfg, chunk)
		if err != nil {
			return out, err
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

			// 为剧集目录写入路径模板缓存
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

	sysPrompt := `You are a media filename parser for a personal video library.
Given a JSON array of {"idx": number, "path": string} relative video file paths, infer the movie or TV show metadata strictly from the path names.
Rules:
1. ONLY parse title, original_title, year, media_type ("movie" or "tv"), season, episode, tmdb_query, and confidence (0.0-1.0).
2. NEVER invent plot synopsis, cast, or poster URLs.
3. Return strictly valid JSON object: {"items":[{"idx":0,"media_type":"tv","title":"...","original_title":"...","year":2023,"season":1,"episode":1,"tmdb_query":"...","confidence":0.9}]}.
4. If unrecognizable, set media_type="unknown" and confidence=0.1.`

	reqBody := map[string]any{
		"model":       cfg.Model,
		"temperature": 0.1,
		"response_format": map[string]string{
			"type": "json_object",
		},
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

// ParseAIRecognizeJSON 从模型文本中严格提取 {"items":[...]} 结构（容忍 markdown 代码块包裹）。
func ParseAIRecognizeJSON(raw string) ([]AIRecognizeItem, error) {
	s := strings.TrimSpace(raw)
	// 去除 ```json ... ``` 包裹
	if strings.HasPrefix(s, "```") {
		if nl := strings.IndexByte(s, '\n'); nl >= 0 {
			s = s[nl+1:]
		}
		if end := strings.LastIndex(s, "```"); end >= 0 {
			s = s[:end]
		}
		s = strings.TrimSpace(s)
	}
	// 截取最外层 JSON 对象
	if start := strings.IndexByte(s, '{'); start >= 0 {
		if end := strings.LastIndexByte(s, '}'); end > start {
			s = s[start : end+1]
		}
	}
	var env struct {
		Items []AIRecognizeItem `json:"items"`
	}
	if err := json.Unmarshal([]byte(s), &env); err != nil {
		return nil, fmt.Errorf("localmedia: parse AI JSON items: %w", err)
	}
	return env.Items, nil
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
