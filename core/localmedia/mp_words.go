package localmedia

import (
	"context"
	_ "embed"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/dlclark/regexp2/v2"

	"linplayer/core/fsx"
	"linplayer/core/httpx"
	"linplayer/core/paths"
)

//go:embed mp_words_tv.txt
var embeddedMPWordsTV string

//go:embed mp_words_anime.txt
var embeddedMPWordsAnime string

// DefaultMPWordsURLs MoviePilot 社区识别词默认云端热更新地址。
var DefaultMPWordsURLs = []string{
	"https://raw.githubusercontent.com/Putarku/MoviePilot-Help/main/Words/TV.txt",
	"https://raw.githubusercontent.com/Putarku/MoviePilot-Help/main/Words/anime.txt",
}

const (
	maxMPWordsBytes = 2 << 20 // 单个识别词文件上限 2MB
	mpRuleTimeout   = 50 * time.Millisecond
)

// MPApplyResult 单次 MoviePilot 识别词引擎改写结果。
type MPApplyResult struct {
	Text       string
	TMDBID     int64
	MediaType  string // "" | "tv" | "movie"
	Season     int
	HasSeason  bool
	Episode    int
	HasEpisode bool
	Matched    bool
}

// MPCompileStats 编译统计，便于测试与监控覆盖率。
type MPCompileStats struct {
	TotalLines    int
	CompiledRules int
	FailedRules   int
	FailedSamples []string
}

type mpOffsetSpec struct {
	frontRe *regexp2.Regexp
	backRe  *regexp2.Regexp
	backAll bool // back 为空或 ".*" 时匹配到串尾
	delta   int
}

type mpRule struct {
	raw         string
	patternRe   *regexp2.Regexp // nil 表示纯集偏移规则
	replacement string          // 已转换 \1..\9 -> ${1}..${9}
	isBlock     bool
	offset      *mpOffsetSpec
}

// MPWordEngine 编译后的 MoviePilot 自定义识别词引擎（并发只读安全）。
type MPWordEngine struct {
	rules []mpRule
	Stats MPCompileStats
}

type mpWordsCacheEnvelope struct {
	UpdatedAt int64  `json:"updated_at"`
	Text      string `json:"text"`
}

var (
	mpBackrefRe    = regexp.MustCompile(`\\([1-9])`)
	mpOffsetExprRe = regexp.MustCompile(`(?i)^\s*(?:EP|E)?\s*([+-])\s*(\d+)\s*$`)
	mpOverrideRe   = regexp.MustCompile(`\{\[([^\]]+)\]\}`)
	mpEpDigitsRe   = regexp.MustCompile(`(\d{1,4})`)
)

// DefaultMPWordEngine 编译内置离线快照（TV.txt + anime.txt）。
func DefaultMPWordEngine() *MPWordEngine {
	return CompileMPWords(embeddedMPWordsTV + "\n" + embeddedMPWordsAnime)
}

func mpWordsCachePath() string {
	return filepath.Join(paths.Root(), "local_media", "mp_words_cache.json")
}

func loadMPWordsCache(p string) (*MPWordEngine, error) {
	b, err := readFileLimited(p, maxMPWordsBytes*2)
	if err != nil {
		return nil, err
	}
	var env mpWordsCacheEnvelope
	if err := json.Unmarshal(b, &env); err == nil && strings.TrimSpace(env.Text) != "" {
		eng := CompileMPWords(env.Text)
		if eng.Stats.CompiledRules > 0 {
			return eng, nil
		}
		return nil, fmt.Errorf("localmedia: cached mp words compiled 0 rules")
	}
	// 兼容纯文本缓存
	text := string(b)
	if strings.TrimSpace(text) == "" {
		return nil, fmt.Errorf("localmedia: empty mp words cache")
	}
	eng := CompileMPWords(text)
	if eng.Stats.CompiledRules == 0 {
		return nil, fmt.Errorf("localmedia: cached mp words compiled 0 rules")
	}
	return eng, nil
}

func saveMPWordsCache(p, text string) error {
	env := mpWordsCacheEnvelope{
		UpdatedAt: time.Now().Unix(),
		Text:      text,
	}
	b, err := json.Marshal(env)
	if err != nil {
		return err
	}
	return fsx.WriteFileAtomic(p, b, 0o644)
}

// CompileMPWords 解析并编译 MoviePilot 识别词文本（支持多文件拼接）。
// 语法完全兼容：
//   - `#` 注释行与空行忽略
//   - 屏蔽词：`pattern`
//   - 替换词：`pattern => replacement`（支持 `\1`..`\9`、lookbehind/lookahead）
//   - 集偏移：`front <> back >> EP+N` / `EP-N`
//   - 组合词：`pattern => replacement && front <> back >> EP+N`
func CompileMPWords(text string) *MPWordEngine {
	eng := &MPWordEngine{}
	lines := strings.Split(strings.ReplaceAll(text, "\r\n", "\n"), "\n")
	for _, rawLine := range lines {
		line := strings.TrimSpace(rawLine)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		eng.Stats.TotalLines++
		rule, err := compileSingleMPRule(line)
		if err != nil {
			eng.Stats.FailedRules++
			if len(eng.Stats.FailedSamples) < 10 {
				eng.Stats.FailedSamples = append(eng.Stats.FailedSamples, fmt.Sprintf("%s (%v)", line, err))
			}
			continue
		}
		eng.rules = append(eng.rules, rule)
		eng.Stats.CompiledRules++
	}
	return eng
}

func compileSingleMPRule(line string) (mpRule, error) {
	// 1. 拆分组合语法：replacePart && offsetPart
	var replacePart, offsetPart string
	if idx := strings.Index(line, "&&"); idx >= 0 {
		replacePart = strings.TrimSpace(line[:idx])
		offsetPart = strings.TrimSpace(line[idx+2:])
	} else if strings.Contains(line, "<>") && strings.Contains(line, ">>") && !strings.Contains(line, "=>") {
		offsetPart = line
	} else {
		replacePart = line
	}

	var r mpRule
	r.raw = line

	if replacePart != "" {
		if idx := strings.Index(replacePart, "=>"); idx >= 0 {
			pat := strings.TrimSpace(replacePart[:idx])
			rep := strings.TrimSpace(replacePart[idx+2:])
			if pat == "" {
				return r, fmt.Errorf("empty replace pattern")
			}
			re, err := compileMPRegex(pat)
			if err != nil {
				return r, err
			}
			r.patternRe = re
			r.replacement = convertMPReplacement(rep)
		} else {
			// 屏蔽词
			re, err := compileMPRegex(replacePart)
			if err != nil {
				return r, err
			}
			r.patternRe = re
			r.isBlock = true
		}
	}

	if offsetPart != "" {
		spec, err := compileMPOffsetSpec(offsetPart)
		if err != nil {
			return r, err
		}
		r.offset = spec
	}

	if r.patternRe == nil && r.offset == nil {
		return r, fmt.Errorf("empty rule")
	}
	return r, nil
}

func compileMPOffsetSpec(part string) (*mpOffsetSpec, error) {
	gtIdx := strings.Index(part, ">>")
	if gtIdx < 0 {
		return nil, fmt.Errorf("missing >> in offset rule")
	}
	locPart := strings.TrimSpace(part[:gtIdx])
	exprPart := strings.TrimSpace(part[gtIdx+2:])

	m := mpOffsetExprRe.FindStringSubmatch(exprPart)
	if m == nil {
		return nil, fmt.Errorf("invalid offset expr %q", exprPart)
	}
	n, err := strconv.Atoi(m[2])
	if err != nil {
		return nil, err
	}
	if m[1] == "-" {
		n = -n
	}

	sepIdx := strings.Index(locPart, "<>")
	if sepIdx < 0 {
		return nil, fmt.Errorf("missing <> in offset rule")
	}
	frontPat := strings.TrimSpace(locPart[:sepIdx])
	backPat := strings.TrimSpace(locPart[sepIdx+2:])
	if frontPat == "" {
		return nil, fmt.Errorf("empty front locator")
	}

	frontRe, err := compileMPRegex(frontPat)
	if err != nil {
		return nil, fmt.Errorf("front locator: %w", err)
	}
	spec := &mpOffsetSpec{
		frontRe: frontRe,
		delta:   n,
	}
	if backPat == "" || backPat == ".*" || backPat == ".+" {
		spec.backAll = true
	} else {
		backRe, err := compileMPRegex(backPat)
		if err != nil {
			return nil, fmt.Errorf("back locator: %w", err)
		}
		spec.backRe = backRe
	}
	return spec, nil
}

func compileMPRegex(pat string) (*regexp2.Regexp, error) {
	// Python re 允许对非元字符使用反斜杠转义（如 \_、\/、\-），.NET regexp2 对 \_ 会报错，预处理为字面 _
	norm := strings.ReplaceAll(pat, `\_`, `_`)
	re, err := regexp2.Compile(norm, regexp2.None)
	if err != nil {
		return nil, err
	}
	re.MatchTimeout = mpRuleTimeout
	return re, nil
}

// convertMPReplacement 将 MoviePilot 的 \1..\9 反向引用转为 regexp2 的 ${1}..${9}，
// 同时转义替换串中的字面 `$` 防止误解释。
func convertMPReplacement(rep string) string {
	s := strings.ReplaceAll(rep, "$", "$$")
	return mpBackrefRe.ReplaceAllString(s, "${$1}")
}

// Apply 对单个文件名（通常为去扩展名的 stem）顺序执行全部 MoviePilot 识别词规则，
// 并提取/剥离 `{[tmdbid=...;type=...;s=...;e=...]}` 直连覆写标签。
func (e *MPWordEngine) Apply(input string) MPApplyResult {
	res := MPApplyResult{Text: input}
	if e == nil || len(e.rules) == 0 || strings.TrimSpace(input) == "" {
		return extractMPOverrideTags(res)
	}

	cur := input
	for _, r := range e.rules {
		if r.patternRe != nil {
			matched, err := r.patternRe.MatchString(cur)
			if err != nil || !matched {
				continue
			}
			var next string
			if r.isBlock {
				next, err = r.patternRe.Replace(cur, "", -1, -1)
			} else {
				next, err = r.patternRe.Replace(cur, r.replacement, -1, -1)
			}
			if err != nil {
				continue
			}
			cur = next
			res.Matched = true
			if r.offset != nil {
				if updated, ok := applyMPOffset(cur, r.offset); ok {
					cur = updated
				}
			}
		} else if r.offset != nil {
			if updated, ok := applyMPOffset(cur, r.offset); ok {
				cur = updated
				res.Matched = true
			}
		}
	}

	res.Text = cur
	return extractMPOverrideTags(res)
}

func applyMPOffset(text string, spec *mpOffsetSpec) (string, bool) {
	if spec == nil || spec.frontRe == nil {
		return text, false
	}
	fm, err := spec.frontRe.FindStringMatch(text)
	if err != nil || fm == nil {
		return text, false
	}
	fmStr := fm.String()
	fmIdx := strings.Index(text, fmStr)
	if fmIdx < 0 {
		return text, false
	}
	spanStart := fmIdx + len(fmStr)
	afterFront := text[spanStart:]

	spanText := afterFront
	tail := ""
	if !spec.backAll && spec.backRe != nil {
		bm, err := spec.backRe.FindStringMatch(afterFront)
		if err != nil || bm == nil {
			return text, false
		}
		bmIdx := strings.Index(afterFront, bm.String())
		if bmIdx < 0 {
			return text, false
		}
		spanText = afterFront[:bmIdx]
		tail = afterFront[bmIdx:]
	}

	loc := mpEpDigitsRe.FindStringSubmatchIndex(spanText)
	if loc == nil {
		return text, false
	}
	numStr := spanText[loc[2]:loc[3]]
	ep, err := strconv.Atoi(numStr)
	if err != nil {
		return text, false
	}
	newEp := ep + spec.delta
	if newEp < 0 {
		newEp = 0
	}
	var formatted string
	if len(numStr) >= 2 && numStr[0] == '0' {
		formatted = fmt.Sprintf("%0*d", len(numStr), newEp)
	} else {
		formatted = strconv.Itoa(newEp)
	}
	rebuilt := text[:spanStart] + spanText[:loc[2]] + formatted + spanText[loc[3]:] + tail
	return rebuilt, true
}

// extractMPOverrideTags 从文本中提取 `{[tmdbid=...;type=...;s=...;e=...]}` 标签并剥离。
func extractMPOverrideTags(res MPApplyResult) MPApplyResult {
	matches := mpOverrideRe.FindAllStringSubmatch(res.Text, -1)
	if len(matches) == 0 {
		return res
	}
	for _, m := range matches {
		parts := strings.Split(m[1], ";")
		for _, p := range parts {
			p = strings.TrimSpace(p)
			if p == "" {
				continue
			}
			kv := strings.SplitN(p, "=", 2)
			if len(kv) != 2 {
				continue
			}
			k := strings.ToLower(strings.TrimSpace(kv[0]))
			v := strings.TrimSpace(kv[1])
			switch k {
			case "tmdbid", "tmdb":
				if id, err := strconv.ParseInt(v, 10, 64); err == nil && id > 0 {
					res.TMDBID = id
					res.Matched = true
				}
			case "type":
				mt := normalizeMediaType(v)
				if mt == "tv" || mt == "movie" {
					res.MediaType = mt
				}
			case "s", "season":
				if sn, err := strconv.Atoi(v); err == nil && sn >= 0 {
					res.Season = sn
					res.HasSeason = true
				}
			case "e", "ep", "episode":
				if en, err := strconv.Atoi(v); err == nil && en >= 0 {
					res.Episode = en
					res.HasEpisode = true
				}
			}
		}
	}
	res.Text = mpOverrideRe.ReplaceAllString(res.Text, " ")
	return res
}

func fetchMPWordsFromURLs(ctx context.Context, urls []string, client *http.Client) (string, error) {
	if client == nil {
		client = httpx.Client()
	}
	var parts []string
	var lastErr error
	for _, u := range urls {
		u = strings.TrimSpace(u)
		if u == "" {
			continue
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
		if err != nil {
			lastErr = err
			continue
		}
		resp, err := client.Do(req)
		if err != nil {
			lastErr = err
			continue
		}
		body, readErr := io.ReadAll(io.LimitReader(resp.Body, maxMPWordsBytes+1))
		_ = resp.Body.Close()
		if readErr != nil {
			lastErr = readErr
			continue
		}
		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			lastErr = fmt.Errorf("localmedia: mp words fetch HTTP %d (%s)", resp.StatusCode, u)
			continue
		}
		if len(body) > maxMPWordsBytes {
			lastErr = fmt.Errorf("localmedia: mp words exceeds 2MB limit (%s)", u)
			continue
		}
		parts = append(parts, string(body))
	}
	if len(parts) == 0 {
		if lastErr != nil {
			return "", lastErr
		}
		return "", fmt.Errorf("localmedia: no mp words fetched")
	}
	return strings.Join(parts, "\n"), nil
}

func splitRulesURLs(raw string) []string {
	fields := strings.FieldsFunc(raw, func(r rune) bool {
		return r == ',' || r == '\n' || r == '\r'
	})
	var out []string
	for _, f := range fields {
		if s := strings.TrimSpace(f); s != "" {
			out = append(out, s)
		}
	}
	return out
}

func isTXTURL(u string) bool {
	base := u
	if idx := strings.IndexAny(base, "?#"); idx >= 0 {
		base = base[:idx]
	}
	return strings.HasSuffix(strings.ToLower(strings.TrimSpace(base)), ".txt")
}

// CurrentMPWords 返回当前生效的 MoviePilot 识别词引擎（优先本地缓存，失败回退内置离线快照）。
func CurrentMPWords() *MPWordEngine {
	if cached, err := loadMPWordsCache(mpWordsCachePath()); err == nil && cached != nil {
		return cached
	}
	return DefaultMPWordEngine()
}

// RefreshMPWords 从给定 URL 列表（为空时使用 DefaultMPWordsURLs）热更新 MoviePilot 识别词并落盘。
func RefreshMPWords(ctx context.Context, urls []string, client *http.Client) (*MPWordEngine, error) {
	if len(urls) == 0 {
		urls = DefaultMPWordsURLs
	}
	text, err := fetchMPWordsFromURLs(ctx, urls, client)
	if err != nil {
		return nil, err
	}
	eng := CompileMPWords(text)
	if eng.Stats.CompiledRules == 0 {
		return nil, fmt.Errorf("localmedia: fetched mp words compiled 0 valid rules")
	}
	_ = saveMPWordsCache(mpWordsCachePath(), text)
	return eng, nil
}
