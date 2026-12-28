package localmedia

import (
	"context"
	_ "embed"
	"encoding/json"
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

	"github.com/dlclark/regexp2/v2"

	"linplayer/core/fsx"
	"linplayer/core/httpx"
	"linplayer/core/paths"
)

//go:embed default_rules.json
var embeddedRulesJSON []byte

const maxRulePackBytes = 1 << 20 // 1MB 安全上限

// RulePack 云端/内置声明式规则包（SPEC §4.2 Schema v1）。
type RulePack struct {
	SchemaVersion        int           `json:"schema_version"`
	Version              string        `json:"version"`
	MinCoreVersion       string        `json:"min_core_version"`
	Ignore               IgnoreRules   `json:"ignore"`
	NoiseTokens          []string      `json:"noise_tokens"`
	GroupBracketPatterns []string      `json:"group_bracket_patterns"`
	EpisodePatterns      []string      `json:"episode_patterns"`
	SeasonDirPatterns    []string      `json:"season_dir_patterns"`
	ExplicitIDPatterns   []string      `json:"explicit_id_patterns"`
	TagExtractors        TagExtractors `json:"tag_extractors"`
}

// IgnoreRules 扫描期忽略规则。
type IgnoreRules struct {
	DirNames      []string `json:"dir_names"`
	FileKeywords  []string `json:"file_keywords"`
	MinVideoBytes int64    `json:"min_video_bytes"`
}

// TagExtractors 文件名标签提取正则表。
type TagExtractors struct {
	Resolution map[string]int64  `json:"resolution"`
	VideoRange map[string]string `json:"video_range"`
}

type rulesCacheEnvelope struct {
	ETag      string   `json:"etag,omitempty"`
	UpdatedAt int64    `json:"updated_at"`
	Pack      RulePack `json:"pack"`
}

type resExtractor struct {
	re     *regexp2.Regexp
	height int64
}

type rangeExtractor struct {
	re    *regexp2.Regexp
	label string
}

// CompiledRules 编译后的规则包，支持并发只读调用。
type CompiledRules struct {
	Pack       RulePack
	ETag       string
	UpdatedAt  int64
	MPWords    *MPWordEngine
	ignoreDirs map[string]bool
	ignoreKeys []string

	noiseRes        []*regexp2.Regexp
	groupBracketRes []*regexp2.Regexp
	episodeRes      []*regexp2.Regexp
	seasonDirRes    []*regexp2.Regexp
	explicitIDRes   []*regexp2.Regexp
	resExtractors   []resExtractor
	rangeExtractors []rangeExtractor
}

// ParsedFile 单文件基于规则包解析出的结构化信息。
type ParsedFile struct {
	RelPath           string
	FileName          string
	CleanTitle        string
	Year              int
	Season            int
	Episode           int
	HasSeason         bool
	HasEpisode        bool
	ExplicitTMDBID    int64
	ExplicitIMDBID    string
	ExplicitMediaType string // "tv" | "movie"（来自 MoviePilot {[tmdbid=...;type=...]} 标签）
	ParsedHeight      *int64
	ParsedRange       *string
	ParsedCodec       *string
	IsIgnored         bool
	Confidence        float64
	BareEpNumber      int    // 裸序号（如 01.mp4 / 01v2.mkv / E01.mkv / 三体 05）用于目录上下文聚类
	BareTitle         string // 去除尾部裸序号后的片名候选（用于同目录兄弟文件聚类）
	HasBareNumber     bool
}

var (
	yearRe           = regexp.MustCompile(`(?:^|[\s._\-\[\(（【])((?:19|20)\d{2})(?:$|[\s._\-\]\)）】])`)
	bareNumRe        = regexp.MustCompile(`^(?:[Ee][Pp]?\.?\s*)?(\d{1,4})(?:\s*[vV]\d)?$`)
	trailingNumRe    = regexp.MustCompile(`[\s._\-]+(\d{1,3})(?:[vV]\d)?$`)
	multiSpaceRe     = regexp.MustCompile(`\s+`)
	inlineSeasonCNRe = regexp.MustCompile(`第\s*([0-9一二三四五六七八九十两]+)\s*季`)
	inlineSeasonENRe = regexp.MustCompile(`(?i)(?:^|[\s._\-\[\(（【])(?:season[ ._-]*(\d{1,2})|s(\d{1,2})(?:$|[\s._\-\]\)）】]))`)
	cnEpisodeRe      = regexp.MustCompile(`第\s*([一二三四五六七八九十百零两]+)\s*[集话話期]`)
	specialEpRe      = regexp.MustCompile(`(?i)(?:^|[\s._\-\[\(（【])(?:SP|OVA|OAD|Special|特别篇|番外)[ ._-]*(\d{1,3})(?:[vV]\d)?(?:$|[\s._\-\]\)）】])`)
	specialDirRe     = regexp.MustCompile(`(?i)^(?:specials?|sp|sps|ova|oad|特别篇|番外)(?:$|\s|\(|\[|（|【)`)
	codecExtractors  = []struct {
		re    *regexp.Regexp
		label string
	}{
		{regexp.MustCompile(`(?i)(?:^|[^a-z0-9])(hevc|h\.?265|x265|ma10p)(?:$|[^a-z0-9])`), "HEVC"},
		{regexp.MustCompile(`(?i)(?:^|[^a-z0-9])(av1)(?:$|[^a-z0-9])`), "AV1"},
		{regexp.MustCompile(`(?i)(?:^|[^a-z0-9])(avc|h\.?264|x264|hi10p)(?:$|[^a-z0-9])`), "AVC"},
		{regexp.MustCompile(`(?i)(?:^|[^a-z0-9])(vp9)(?:$|[^a-z0-9])`), "VP9"},
	}

	rulesMu     sync.RWMutex
	activeRules *CompiledRules
)

// CompileRulePack 校验并编译规则包；任何正则语法错误均返回 error。
func CompileRulePack(pack RulePack) (*CompiledRules, error) {
	if pack.SchemaVersion <= 0 {
		return nil, fmt.Errorf("localmedia: invalid rules schema_version %d", pack.SchemaVersion)
	}
	compileList := func(patterns []string, name string) ([]*regexp2.Regexp, error) {
		out := make([]*regexp2.Regexp, 0, len(patterns))
		for _, p := range patterns {
			if strings.TrimSpace(p) == "" {
				continue
			}
			re, err := regexp2.Compile(p, regexp2.RE2)
			if err != nil {
				// 允许 PCRE 扩展语法，仅在 RE2 编译失败时回退默认模式
				re, err = regexp2.Compile(p, regexp2.None)
			}
			if err != nil {
				return nil, fmt.Errorf("localmedia: compile %s pattern %q: %w", name, p, err)
			}
			re.MatchTimeout = 200 * time.Millisecond
			out = append(out, re)
		}
		return out, nil
	}

	noiseRes, err := compileList(pack.NoiseTokens, "noise_tokens")
	if err != nil {
		return nil, err
	}
	groupRes, err := compileList(pack.GroupBracketPatterns, "group_bracket_patterns")
	if err != nil {
		return nil, err
	}
	epRes, err := compileList(pack.EpisodePatterns, "episode_patterns")
	if err != nil {
		return nil, err
	}
	seasonRes, err := compileList(pack.SeasonDirPatterns, "season_dir_patterns")
	if err != nil {
		return nil, err
	}
	idRes, err := compileList(pack.ExplicitIDPatterns, "explicit_id_patterns")
	if err != nil {
		return nil, err
	}

	resExt := make([]resExtractor, 0, len(pack.TagExtractors.Resolution))
	for pat, h := range pack.TagExtractors.Resolution {
		re, err := regexp2.Compile("(?i)(?:^|[^a-z0-9])("+pat+")(?:$|[^a-z0-9])", regexp2.None)
		if err != nil {
			return nil, fmt.Errorf("localmedia: compile resolution extractor %q: %w", pat, err)
		}
		re.MatchTimeout = 100 * time.Millisecond
		resExt = append(resExt, resExtractor{re: re, height: h})
	}
	// 按分辨率降序，保证 2160 优先于 1080
	for i := 0; i < len(resExt); i++ {
		for j := i + 1; j < len(resExt); j++ {
			if resExt[j].height > resExt[i].height {
				resExt[i], resExt[j] = resExt[j], resExt[i]
			}
		}
	}

	rangeOrder := map[string]int{"DV": 4, "HDR10+": 3, "HDR10": 2, "HLG": 1}
	rangeExt := make([]rangeExtractor, 0, len(pack.TagExtractors.VideoRange))
	for pat, label := range pack.TagExtractors.VideoRange {
		re, err := regexp2.Compile("(?i)(?:^|[^a-z0-9])("+pat+")(?:$|[^a-z0-9])", regexp2.None)
		if err != nil {
			return nil, fmt.Errorf("localmedia: compile video_range extractor %q: %w", pat, err)
		}
		re.MatchTimeout = 100 * time.Millisecond
		rangeExt = append(rangeExt, rangeExtractor{re: re, label: label})
	}
	for i := 0; i < len(rangeExt); i++ {
		for j := i + 1; j < len(rangeExt); j++ {
			if rangeOrder[rangeExt[j].label] > rangeOrder[rangeExt[i].label] {
				rangeExt[i], rangeExt[j] = rangeExt[j], rangeExt[i]
			}
		}
	}

	ignoreDirs := make(map[string]bool, len(pack.Ignore.DirNames))
	for _, d := range pack.Ignore.DirNames {
		if s := strings.ToLower(strings.TrimSpace(d)); s != "" {
			ignoreDirs[s] = true
		}
	}
	ignoreKeys := make([]string, 0, len(pack.Ignore.FileKeywords))
	for _, k := range pack.Ignore.FileKeywords {
		if s := strings.ToLower(strings.TrimSpace(k)); s != "" {
			ignoreKeys = append(ignoreKeys, s)
		}
	}

	return &CompiledRules{
		Pack:            pack,
		ignoreDirs:      ignoreDirs,
		ignoreKeys:      ignoreKeys,
		noiseRes:        noiseRes,
		groupBracketRes: groupRes,
		episodeRes:      epRes,
		seasonDirRes:    seasonRes,
		explicitIDRes:   idRes,
		resExtractors:   resExt,
		rangeExtractors: rangeExt,
	}, nil
}

// DefaultCompiledRules 编译内置基线规则包（含内置 MoviePilot 离线识别词）。
func DefaultCompiledRules() *CompiledRules {
	var pack RulePack
	if err := json.Unmarshal(embeddedRulesJSON, &pack); err != nil {
		panic("localmedia: embedded default_rules.json corrupt: " + err.Error())
	}
	c, err := CompileRulePack(pack)
	if err != nil {
		panic("localmedia: embedded default_rules.json compile failed: " + err.Error())
	}
	c.MPWords = DefaultMPWordEngine()
	return c
}

func rulesCachePath() string {
	return filepath.Join(paths.Root(), "local_media", "rules_cache.json")
}

// CurrentRules 返回当前生效的编译后规则包（优先缓存，失败回落内置基线，并挂载 MoviePilot 识别词引擎）。
func CurrentRules() *CompiledRules {
	rulesMu.RLock()
	if activeRules != nil {
		r := activeRules
		rulesMu.RUnlock()
		return r
	}
	rulesMu.RUnlock()

	rulesMu.Lock()
	defer rulesMu.Unlock()
	if activeRules != nil {
		return activeRules
	}
	var loaded *CompiledRules
	if cached, err := loadRulesCache(rulesCachePath()); err == nil && cached != nil {
		loaded = cached
	} else {
		loaded = DefaultCompiledRules()
	}
	loaded.MPWords = CurrentMPWords()
	activeRules = loaded
	return activeRules
}

func loadRulesCache(p string) (*CompiledRules, error) {
	b, err := readFileLimited(p, maxRulePackBytes*2)
	if err != nil {
		return nil, err
	}
	var env rulesCacheEnvelope
	if err := json.Unmarshal(b, &env); err == nil && env.Pack.SchemaVersion > 0 {
		c, err := CompileRulePack(env.Pack)
		if err != nil {
			return nil, err
		}
		c.ETag = env.ETag
		c.UpdatedAt = env.UpdatedAt
		return c, nil
	}
	var raw RulePack
	if err := json.Unmarshal(b, &raw); err != nil {
		return nil, err
	}
	return CompileRulePack(raw)
}

// RefreshRules 从云端拉取规则包与/或 MoviePilot 识别词并做安全校验，通过后原子落盘。
// 支持：
//   - rulesURL 为空：刷新默认 MoviePilot 社区识别词（TV.txt + anime.txt）
//   - rulesURL 含多个逗号/换行分隔 URL：.txt 走 MoviePilot 识别词引擎，其余走 JSON RulePack
//
// 若校验或网络失败，保持上一份可用规则不变并返回错误。
func RefreshRules(ctx context.Context, rulesURL string, client *http.Client) (version string, updated bool, err error) {
	cur := CurrentRules()
	urls := splitRulesURLs(rulesURL)
	if len(urls) == 0 {
		eng, mpErr := RefreshMPWords(ctx, DefaultMPWordsURLs, client)
		if mpErr != nil {
			return cur.Pack.Version, false, mpErr
		}
		rulesMu.Lock()
		next := *cur
		next.MPWords = eng
		next.UpdatedAt = time.Now().Unix()
		activeRules = &next
		rulesMu.Unlock()
		return next.Pack.Version, true, nil
	}

	var jsonURLs, txtURLs []string
	for _, u := range urls {
		if isTXTURL(u) {
			txtURLs = append(txtURLs, u)
		} else {
			jsonURLs = append(jsonURLs, u)
		}
	}

	next := *cur
	anyChanged := false

	if len(jsonURLs) > 0 {
		u := jsonURLs[0]
		if client == nil {
			client = httpx.Client()
		}
		req, reqErr := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
		if reqErr != nil {
			return cur.Pack.Version, false, reqErr
		}
		if cur.ETag != "" {
			req.Header.Set("If-None-Match", cur.ETag)
		}
		resp, doErr := client.Do(req)
		if doErr != nil {
			return cur.Pack.Version, false, doErr
		}
		body, readErr := io.ReadAll(io.LimitReader(resp.Body, maxRulePackBytes+1))
		_ = resp.Body.Close()
		if readErr != nil {
			return cur.Pack.Version, false, readErr
		}
		if resp.StatusCode != http.StatusNotModified {
			if resp.StatusCode < 200 || resp.StatusCode >= 300 {
				return cur.Pack.Version, false, fmt.Errorf("localmedia: rules fetch HTTP %d", resp.StatusCode)
			}
			if len(body) > maxRulePackBytes {
				return cur.Pack.Version, false, fmt.Errorf("localmedia: rules pack exceeds 1MB limit")
			}
			var pack RulePack
			if jsonErr := json.Unmarshal(body, &pack); jsonErr != nil {
				return cur.Pack.Version, false, fmt.Errorf("localmedia: invalid rules JSON: %w", jsonErr)
			}
			compiled, compErr := CompileRulePack(pack)
			if compErr != nil {
				return cur.Pack.Version, false, compErr
			}
			compiled.ETag = strings.TrimSpace(resp.Header.Get("ETag"))
			compiled.UpdatedAt = time.Now().Unix()
			compiled.MPWords = cur.MPWords

			if pack.Version != cur.Pack.Version || compiled.ETag != cur.ETag {
				anyChanged = true
			}
			env := rulesCacheEnvelope{
				ETag:      compiled.ETag,
				UpdatedAt: compiled.UpdatedAt,
				Pack:      pack,
			}
			if out, mErr := json.MarshalIndent(env, "", "  "); mErr == nil {
				_ = fsx.WriteFileAtomic(rulesCachePath(), out, 0o644)
			}
			next = *compiled
		}
	}

	if len(txtURLs) > 0 {
		eng, mpErr := RefreshMPWords(ctx, txtURLs, client)
		if mpErr != nil {
			return cur.Pack.Version, false, mpErr
		}
		next.MPWords = eng
		next.UpdatedAt = time.Now().Unix()
		anyChanged = true
	}

	if anyChanged {
		rulesMu.Lock()
		activeRules = &next
		rulesMu.Unlock()
	}
	return next.Pack.Version, anyChanged, nil
}

// ResetRulesCacheForTest 仅用于测试重置内存中的规则缓存。
func ResetRulesCacheForTest() {
	rulesMu.Lock()
	activeRules = nil
	rulesMu.Unlock()
}

// ShouldIgnoreDir 判断目录名是否应被扫描器跳过。
func (r *CompiledRules) ShouldIgnoreDir(name string) bool {
	if r == nil {
		return false
	}
	if strings.HasPrefix(name, ".") {
		return true
	}
	return r.ignoreDirs[strings.ToLower(strings.TrimSpace(name))]
}

// ShouldIgnoreFile 判断视频文件是否因大小或 sample/trailer 关键词被跳过。
func (r *CompiledRules) ShouldIgnoreFile(name string, size int64) bool {
	if r == nil {
		return false
	}
	if strings.HasPrefix(name, ".") {
		return true
	}
	if r.Pack.Ignore.MinVideoBytes > 0 && size > 0 && size < r.Pack.Ignore.MinVideoBytes {
		return true
	}
	lower := strings.ToLower(name)
	stem := strings.TrimSuffix(lower, strings.ToLower(path.Ext(lower)))
	for _, kw := range r.ignoreKeys {
		// 仅在作为独立词或分隔段出现时忽略，避免误伤正常片名（如 "Sampler"）
		if containsWordToken(stem, kw) {
			return true
		}
	}
	return false
}

func containsWordToken(s, kw string) bool {
	if s == kw {
		return true
	}
	tokens := strings.FieldsFunc(s, func(r rune) bool {
		return r == '.' || r == '_' || r == '-' || r == ' ' || r == '[' || r == ']' || r == '(' || r == ')' || r == '【' || r == '】'
	})
	for _, t := range tokens {
		if t == kw {
			return true
		}
	}
	return false
}

// ParseSeasonDir 尝试从目录名中提取季号（如 "Season 1"、"S02"、"第二季"、"Specials" -> 0）。
func (r *CompiledRules) ParseSeasonDir(dirName string) (int, bool) {
	if r == nil {
		return 0, false
	}
	name := strings.TrimSpace(dirName)
	if specialDirRe.MatchString(name) {
		return 0, true
	}
	for _, re := range r.seasonDirRes {
		m, err := re.FindStringMatch(name)
		if err != nil || m == nil {
			continue
		}
		if g := m.GroupByName("season"); g != nil && g.String() != "" {
			if n, ok := parseSeasonNumber(g.String()); ok {
				return n, true
			}
		} else if specialDirRe.MatchString(m.String()) {
			return 0, true
		}
	}
	return 0, false
}

// ExtractInlineSeason 从包含片名的目录名或文件名中提取内联季号（如 "三体 第一季"、"Show Season 2"）。
func ExtractInlineSeason(text string) (season int, hasSeason bool, stripped string) {
	s := strings.TrimSpace(text)
	if m := inlineSeasonCNRe.FindStringSubmatchIndex(s); m != nil {
		if n, ok := parseSeasonNumber(s[m[2]:m[3]]); ok {
			stripped = strings.TrimSpace(s[:m[0]] + " " + s[m[1]:])
			return n, true, stripped
		}
	}
	if m := inlineSeasonENRe.FindStringSubmatchIndex(s); m != nil {
		numStr := ""
		if m[2] >= 0 && m[3] > m[2] {
			numStr = s[m[2]:m[3]]
		} else if m[4] >= 0 && m[5] > m[4] {
			numStr = s[m[4]:m[5]]
		}
		if n, err := strconv.Atoi(numStr); err == nil && n >= 0 {
			stripped = strings.TrimSpace(s[:m[0]] + " " + s[m[1]:])
			return n, true, stripped
		}
	}
	return 0, false, s
}

// ExtractCodec 从文件名中提取视频编码标签（HEVC / AVC / AV1 / VP9）。
func ExtractCodec(text string) *string {
	for _, ext := range codecExtractors {
		if ext.re.MatchString(text) {
			lbl := ext.label
			return &lbl
		}
	}
	return nil
}

func parseSeasonNumber(s string) (int, bool) {
	s = strings.TrimSpace(s)
	if n, err := strconv.Atoi(s); err == nil && n >= 0 {
		return n, true
	}
	cnDigits := map[rune]int{
		'零': 0, '一': 1, '二': 2, '两': 2, '三': 3, '四': 4,
		'五': 5, '六': 6, '七': 7, '八': 8, '九': 9, '十': 10,
	}
	runes := []rune(s)
	if len(runes) == 1 {
		if v, ok := cnDigits[runes[0]]; ok {
			return v, true
		}
	}
	if len(runes) == 2 && runes[0] == '十' {
		if v, ok := cnDigits[runes[1]]; ok {
			return 10 + v, true
		}
	}
	if len(runes) == 2 && runes[1] == '十' {
		if v, ok := cnDigits[runes[0]]; ok {
			return v * 10, true
		}
	}
	if len(runes) == 3 && runes[1] == '十' {
		a, ok1 := cnDigits[runes[0]]
		b, ok2 := cnDigits[runes[2]]
		if ok1 && ok2 {
			return a*10 + b, true
		}
	}
	return 0, false
}

// ExtractExplicitIDs 从任意路径或文件名中提取显式 TMDB / IMDB ID。
func (r *CompiledRules) ExtractExplicitIDs(text string) (tmdbID int64, imdbID string) {
	if r == nil {
		return 0, ""
	}
	for _, re := range r.explicitIDRes {
		m, err := re.FindStringMatch(text)
		if err != nil || m == nil {
			continue
		}
		if g := m.GroupByName("tmdb"); g != nil && g.String() != "" && tmdbID == 0 {
			if v, err := strconv.ParseInt(g.String(), 10, 64); err == nil && v > 0 {
				tmdbID = v
			}
		}
		if g := m.GroupByName("imdb"); g != nil && g.String() != "" && imdbID == "" {
			imdbID = strings.ToLower(g.String())
		}
	}
	return tmdbID, imdbID
}

// ExtractTags 从文件名或路径中提取分辨率高度与动态范围标签（零文件流读取）。
func (r *CompiledRules) ExtractTags(text string) (height *int64, videoRange *string) {
	if r == nil {
		return nil, nil
	}
	for _, ext := range r.resExtractors {
		if ok, _ := ext.re.MatchString(text); ok {
			h := ext.height
			height = &h
			break
		}
	}
	for _, ext := range r.rangeExtractors {
		if ok, _ := ext.re.MatchString(text); ok {
			lbl := ext.label
			videoRange = &lbl
			break
		}
	}
	return height, videoRange
}

// CleanTitleString 对标题字符串进行清洗（去字幕组方括号、噪声词、显式 ID、年份、多余符号）。
func (r *CompiledRules) CleanTitleString(raw string) (title string, year int) {
	s := strings.TrimSpace(raw)
	if r != nil {
		for _, re := range r.explicitIDRes {
			s, _ = re.Replace(s, " ", -1, -1)
		}
		for {
			trimmed := strings.TrimSpace(s)
			changed := false
			for _, re := range r.groupBracketRes {
				next, _ := re.Replace(trimmed, "", 0, 1)
				if next != trimmed {
					trimmed = strings.TrimSpace(next)
					changed = true
				}
			}
			s = trimmed
			if !changed {
				break
			}
		}
		// 将下划线先替换为空格，确保 \b 边界噪声正则能命中 Ma10p_1080p 等字幕组标签
		s = strings.ReplaceAll(s, "_", " ")
		for _, re := range r.noiseRes {
			s, _ = re.Replace(s, " ", -1, -1)
		}
	}

	// 清理内联季标注（如 "三体 第一季" -> "三体"），仅在剥离后仍有实质片名时生效
	if _, ok, stripped := ExtractInlineSeason(s); ok {
		if len([]rune(normalizeSeparators(stripped))) >= 1 {
			s = stripped
		}
	}

	// 提取年份（取最后一个合理年份 1900..2099，并截断年份后的常见发布组尾巴）
	if locs := yearRe.FindAllStringSubmatchIndex(s, -1); len(locs) > 0 {
		last := locs[len(locs)-1]
		if y, err := strconv.Atoi(s[last[2]:last[3]]); err == nil && y >= 1900 && y <= 2099 {
			year = y
			// 仅当年份前面已有实质片名时才截断，防止《2012》《1917》被清空
			before := strings.TrimSpace(normalizeSeparators(s[:last[2]]))
			if len([]rune(before)) >= 1 {
				s = before
			}
		}
	}

	s = normalizeSeparators(s)
	return s, year
}

func normalizeSeparators(s string) string {
	// 替换常见分隔符为空格
	repl := strings.NewReplacer(
		".", " ",
		"_", " ",
		"(", " ", ")", " ",
		"[", " ", "]", " ",
		"【", " ", "】", " ",
		"{", " ", "}", " ",
	)
	s = repl.Replace(s)
	s = strings.Trim(s, " -~·—")
	s = multiSpaceRe.ReplaceAllString(s, " ")
	return strings.TrimSpace(s)
}

// ParseFile 基于规则包解析单个文件的相对路径与文件名。
func (r *CompiledRules) ParseFile(relPath string) ParsedFile {
	norm := strings.TrimPrefix(path.Clean("/"+strings.ReplaceAll(relPath, "\\", "/")), "/")
	fileName := path.Base(norm)
	ext := path.Ext(fileName)
	stem := strings.TrimSuffix(fileName, ext)

	pf := ParsedFile{
		RelPath:  norm,
		FileName: fileName,
	}

	// 1. 显式 ID（整个相对路径都扫描）
	pf.ExplicitTMDBID, pf.ExplicitIMDBID = r.ExtractExplicitIDs(norm)

	// 1.5 应用 MoviePilot 识别词预处理（屏蔽词 / 替换词 / 集偏移 / {[tmdbid=...;type=...;s=...;e=...]}）
	work := strings.TrimSpace(stem)
	var mpRes MPApplyResult
	if r != nil && r.MPWords != nil {
		mpRes = r.MPWords.Apply(work)
		work = strings.TrimSpace(mpRes.Text)
	} else {
		mpRes = extractMPOverrideTags(MPApplyResult{Text: work})
		work = strings.TrimSpace(mpRes.Text)
	}
	if mpRes.TMDBID > 0 {
		pf.ExplicitTMDBID = mpRes.TMDBID
	}
	if mpRes.MediaType != "" {
		pf.ExplicitMediaType = mpRes.MediaType
	}

	// 2. 分辨率、动态范围与编码标签（优先原文件名，再用 MP 改写后结果补全）
	pf.ParsedHeight, pf.ParsedRange = r.ExtractTags(fileName)
	pf.ParsedCodec = ExtractCodec(fileName)
	if work != stem {
		h2, r2 := r.ExtractTags(work)
		if pf.ParsedHeight == nil {
			pf.ParsedHeight = h2
		}
		if pf.ParsedRange == nil {
			pf.ParsedRange = r2
		}
		if pf.ParsedCodec == nil {
			pf.ParsedCodec = ExtractCodec(work)
		}
	}

	// 3. 剥离片头字幕组标签
	if r != nil {
		for _, re := range r.explicitIDRes {
			work, _ = re.Replace(work, " ", -1, -1)
		}
		for {
			trimmed := strings.TrimSpace(work)
			changed := false
			for _, re := range r.groupBracketRes {
				next, _ := re.Replace(trimmed, "", 0, 1)
				if next != trimmed {
					trimmed = strings.TrimSpace(next)
					changed = true
				}
			}
			work = trimmed
			if !changed {
				break
			}
		}
	}

	// 4. 检测裸编号（如 "01"、"01v2"、"E02"、"EP03"）
	titlePart := work
	if m := bareNumRe.FindStringSubmatch(strings.TrimSpace(work)); m != nil {
		if n, err := strconv.Atoi(m[1]); err == nil && n > 0 && n < 2000 {
			pf.BareEpNumber = n
			pf.HasBareNumber = true
			titlePart = ""
		}
	}

	// 5. 匹配季/集正则（含 OVA/SP/Specials -> Season 0 与中文数字集数）
	if !pf.HasBareNumber {
		if m := specialEpRe.FindStringSubmatchIndex(work); m != nil {
			if en, err := strconv.Atoi(work[m[2]:m[3]]); err == nil && en > 0 {
				pf.Season = 0
				pf.HasSeason = true
				pf.Episode = en
				pf.HasEpisode = true
				if m[0] > 0 {
					titlePart = work[:m[0]]
				} else {
					titlePart = ""
				}
			}
		}
	}
	if !pf.HasBareNumber && !pf.HasEpisode && r != nil {
		for _, re := range r.episodeRes {
			m, err := re.FindStringMatch(work)
			if err != nil || m == nil {
				continue
			}
			if g := m.GroupByName("season"); g != nil && g.String() != "" {
				if sn, err := strconv.Atoi(g.String()); err == nil {
					pf.Season = sn
					pf.HasSeason = true
				}
			}
			if g := m.GroupByName("ep"); g != nil && g.String() != "" {
				if en, err := strconv.Atoi(g.String()); err == nil {
					pf.Episode = en
					pf.HasEpisode = true
				}
			}
			if pf.HasEpisode {
				// 截取集号之前的部分作为片名候选（按字节位置安全切片，避免多字节 UTF-8 截断）
				if idx := strings.Index(work, m.String()); idx > 0 {
					titlePart = work[:idx]
				} else if idx == 0 {
					titlePart = ""
				}
				break
			}
		}
	}
	// 中文数字集数兜底（如 "第一集"、"第十二话"）
	if !pf.HasBareNumber && !pf.HasEpisode {
		if m := cnEpisodeRe.FindStringSubmatchIndex(work); m != nil {
			if en, ok := parseSeasonNumber(work[m[2]:m[3]]); ok && en > 0 {
				pf.Episode = en
				pf.HasEpisode = true
				if m[0] > 0 {
					titlePart = work[:m[0]]
				} else {
					titlePart = ""
				}
			}
		}
	}
	// 内联季号（如 "三体.第二季.第05集.mkv"）
	if !pf.HasSeason && titlePart != "" {
		if sn, ok, stripped := ExtractInlineSeason(titlePart); ok {
			pf.Season = sn
			pf.HasSeason = true
			titlePart = stripped
		}
	}

	// 若未命中显式集号但尾部带序号（如 "三体 05"），记录 BareEpNumber 与去尾号片名供同目录兄弟文件聚类判断
	if !pf.HasEpisode && !pf.HasBareNumber {
		cleanedForTrail, _ := r.CleanTitleString(work)
		if m := trailingNumRe.FindStringSubmatchIndex(cleanedForTrail); m != nil {
			if n, err := strconv.Atoi(cleanedForTrail[m[2]:m[3]]); err == nil && n > 0 && n <= 999 {
				pf.BareEpNumber = n
				pf.HasBareNumber = true
				pf.BareTitle = strings.TrimSpace(cleanedForTrail[:m[0]])
			}
		}
	}

	// 6. 清洗片名与年份
	if titlePart != "" {
		pf.CleanTitle, pf.Year = r.CleanTitleString(titlePart)
	}

	// 6.5 应用 MoviePilot 直连标签的季/集强制覆写（如 {[tmdbid=113808;type=tv;s=2]}）
	if mpRes.HasSeason {
		pf.Season = mpRes.Season
		pf.HasSeason = true
	}
	if mpRes.HasEpisode {
		pf.Episode = mpRes.Episode
		pf.HasEpisode = true
	}

	// 7. 计算初始置信度
	pf.Confidence = scoreParsedConfidence(pf)
	return pf
}

func scoreParsedConfidence(pf ParsedFile) float64 {
	if pf.ExplicitTMDBID > 0 || pf.ExplicitIMDBID != "" {
		return 1.0
	}
	titleRunes := len([]rune(pf.CleanTitle))
	if titleRunes == 0 {
		return 0.15
	}
	if pf.HasSeason && pf.HasEpisode && titleRunes >= 2 {
		if pf.Year > 0 {
			return 0.95
		}
		return 0.88
	}
	if pf.Year > 0 && titleRunes >= 2 {
		return 0.85
	}
	if pf.HasEpisode && titleRunes >= 2 {
		return 0.72
	}
	if titleRunes >= 4 {
		return 0.58
	}
	return 0.40
}

func readFileLimited(p string, limit int64) ([]byte, error) {
	f, err := os.Open(p)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	return io.ReadAll(io.LimitReader(f, limit))
}
