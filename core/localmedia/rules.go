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
	RelPath        string
	FileName       string
	CleanTitle     string
	Year           int
	Season         int
	Episode        int
	HasSeason      bool
	HasEpisode     bool
	ExplicitTMDBID int64
	ExplicitIMDBID string
	ParsedHeight   *int64
	ParsedRange    *string
	IsIgnored      bool
	Confidence     float64
	BareEpNumber   int // 裸序号（如 01.mp4 / E01.mkv / 第01集）用于目录上下文聚类
	HasBareNumber  bool
}

var (
	yearRe        = regexp.MustCompile(`(?:^|[\s._\-\[\(（【])((?:19|20)\d{2})(?:$|[\s._\-\]\)）】])`)
	bareNumRe     = regexp.MustCompile(`^(?:[Ee][Pp]?\.?\s*)?(\d{1,4})(?:\s*[vV]\d)?$`)
	trailingNumRe = regexp.MustCompile(`[\s._\-]+(\d{1,3})$`)
	multiSpaceRe  = regexp.MustCompile(`\s+`)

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

// DefaultCompiledRules 编译内置基线规则包。
func DefaultCompiledRules() *CompiledRules {
	var pack RulePack
	if err := json.Unmarshal(embeddedRulesJSON, &pack); err != nil {
		panic("localmedia: embedded default_rules.json corrupt: " + err.Error())
	}
	c, err := CompileRulePack(pack)
	if err != nil {
		panic("localmedia: embedded default_rules.json compile failed: " + err.Error())
	}
	return c
}

func rulesCachePath() string {
	return filepath.Join(paths.Root(), "local_media", "rules_cache.json")
}

// CurrentRules 返回当前生效的编译后规则包（优先缓存，失败回落内置基线）。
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
	if cached, err := loadRulesCache(rulesCachePath()); err == nil && cached != nil {
		activeRules = cached
		return activeRules
	}
	activeRules = DefaultCompiledRules()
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

// RefreshRules 从云端拉取规则包并做大小上限 + 正则编译校验，校验通过后原子落盘。
// 若校验或网络失败，保持上一份可用规则不变并返回错误。
func RefreshRules(ctx context.Context, rulesURL string, client *http.Client) (version string, updated bool, err error) {
	cur := CurrentRules()
	u := strings.TrimSpace(rulesURL)
	if u == "" {
		return cur.Pack.Version, false, nil
	}
	if client == nil {
		client = httpx.Client()
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return cur.Pack.Version, false, err
	}
	if cur.ETag != "" {
		req.Header.Set("If-None-Match", cur.ETag)
	}
	resp, err := client.Do(req)
	if err != nil {
		return cur.Pack.Version, false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotModified {
		return cur.Pack.Version, false, nil
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return cur.Pack.Version, false, fmt.Errorf("localmedia: rules fetch HTTP %d", resp.StatusCode)
	}
	limited := io.LimitReader(resp.Body, maxRulePackBytes+1)
	body, err := io.ReadAll(limited)
	if err != nil {
		return cur.Pack.Version, false, err
	}
	if len(body) > maxRulePackBytes {
		return cur.Pack.Version, false, fmt.Errorf("localmedia: rules pack exceeds 1MB limit")
	}
	var pack RulePack
	if err := json.Unmarshal(body, &pack); err != nil {
		return cur.Pack.Version, false, fmt.Errorf("localmedia: invalid rules JSON: %w", err)
	}
	compiled, err := CompileRulePack(pack)
	if err != nil {
		return cur.Pack.Version, false, err
	}
	compiled.ETag = strings.TrimSpace(resp.Header.Get("ETag"))
	compiled.UpdatedAt = time.Now().Unix()

	changed := pack.Version != cur.Pack.Version || compiled.ETag != cur.ETag
	env := rulesCacheEnvelope{
		ETag:      compiled.ETag,
		UpdatedAt: compiled.UpdatedAt,
		Pack:      pack,
	}
	if out, err := json.MarshalIndent(env, "", "  "); err == nil {
		_ = fsx.WriteFileAtomic(rulesCachePath(), out, 0o644)
	}
	rulesMu.Lock()
	activeRules = compiled
	rulesMu.Unlock()
	return compiled.Pack.Version, changed, nil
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

// ParseSeasonDir 尝试从目录名中提取季号（如 "Season 1"、"S02"、"第二季"）。
func (r *CompiledRules) ParseSeasonDir(dirName string) (int, bool) {
	if r == nil {
		return 0, false
	}
	name := strings.TrimSpace(dirName)
	for _, re := range r.seasonDirRes {
		m, err := re.FindStringMatch(name)
		if err != nil || m == nil {
			continue
		}
		if g := m.GroupByName("season"); g != nil && g.String() != "" {
			if n, ok := parseSeasonNumber(g.String()); ok {
				return n, true
			}
		}
	}
	return 0, false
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
		for _, re := range r.noiseRes {
			s, _ = re.Replace(s, " ", -1, -1)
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

	// 2. 分辨率与动态范围标签
	pf.ParsedHeight, pf.ParsedRange = r.ExtractTags(fileName)

	// 3. 剥离片头字幕组标签
	work := strings.TrimSpace(stem)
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

	// 4. 检测裸编号（如 "01"、"E02"、"EP03"）
	if m := bareNumRe.FindStringSubmatch(strings.TrimSpace(work)); m != nil {
		if n, err := strconv.Atoi(m[1]); err == nil && n > 0 && n < 2000 {
			pf.BareEpNumber = n
			pf.HasBareNumber = true
		}
	}

	// 5. 匹配季/集正则
	titlePart := work
	if r != nil {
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

	// 若未命中显式集号但尾部带序号（如 "三体 05"），记录 BareEpNumber 供同目录兄弟文件聚类判断
	if !pf.HasEpisode && !pf.HasBareNumber {
		cleanedForTrail, _ := r.CleanTitleString(work)
		if m := trailingNumRe.FindStringSubmatch(cleanedForTrail); m != nil {
			if n, err := strconv.Atoi(m[1]); err == nil && n > 0 && n <= 999 {
				pf.BareEpNumber = n
				pf.HasBareNumber = true
			}
		}
	}

	// 6. 清洗片名与年份
	pf.CleanTitle, pf.Year = r.CleanTitleString(titlePart)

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
