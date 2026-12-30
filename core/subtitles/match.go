package subtitles

import (
	"fmt"
	"math"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"unicode"
)

// 移植并增强社区 PR #71（@lyongwy）的片名/季集/时长/语种匹配规则。
var (
	reSeason      = regexp.MustCompile(`(?i)(?:^|[^a-z])s(?:eason)?[ ._-]*(\d{1,2})(?:[^0-9]|$)|第\s*([零一二三四五六七八九十两\d]+)\s*[季期]`)
	reRomanSeason = regexp.MustCompile(`(?i)(?:^|[^a-z])([iv]{2,4})(?:[^a-z]|$)|(Ⅱ|Ⅲ|Ⅳ)`)
	reExplicitEp  = regexp.MustCompile(`(?i)(?:s\d{1,2}[ ._-]*|^|[^a-z])e(?:p(?:isode)?)?[ ._-]*(\d{1,4})(?:v\d+)?(?:[^0-9]|$)|第\s*(\d{1,4})\s*[集话話]|(?:^|[^0-9])\d{1,2}x(\d{1,4})(?:[^0-9]|$)`)
	rePairSeason  = regexp.MustCompile(`(?i)(?:^|[ ._\[-]|)(\d{1,2})x\d{1,4}(?:[^0-9]|$)`)
	reBracketEp   = regexp.MustCompile(`(?i)[\[【](\d{1,4})(?:v\d+)?(?:[\]】( ]|$)`)
	reLooseEp     = regexp.MustCompile(`(?i)(?:^|[ _\-.]|成品)(\d{1,4})(?:v\d+)?(?:$|[ _\-.()\[])`)
	reExtra       = regexp.MustCompile(`(?i)(?:^|[^a-z])(?:nc[ ._-]*(?:op|ed|ver)|oad|ova|sp|pv|cm|op|ed)(?:$|[^a-z])|特典|映像特典`)
	reGroupPrefix = regexp.MustCompile(`^\s*(?:\[[^\]]+\]\s*)+`)
	reEpMark      = regexp.MustCompile(`(?i)(?:\[\d{1,4}(?:v\d+)?\]|[ ._-]+s\d{1,2}e\d+|[ ._-]+(?:ep)?\d{2,4}(?:v\d+)?[ ._(-])`)

	reSimplified = regexp.MustCompile(`(?i)简|簡|(?:^|[._\[\- &])(?:jpsc|sc|chs|zh[-_.]?(?:cn|sg|hans))(?:[^a-z]|$)`)
	reTrad       = regexp.MustCompile(`(?i)繁|(?:^|[._\[\- &])(?:jptc|tc|cht|zh[-_.]?(?:tw|hk|mo|hant))(?:[^a-z]|$)`)
	reJA         = regexp.MustCompile(`(?i)日语|日文|日語|中日|(?:^|[^a-z])(?:ja|jp|jpn|japanese|jpsc|jptc)(?:$|[^a-z])`)
	reEN         = regexp.MustCompile(`(?i)英语|英文|英語|中英|(?:^|[^a-z])(?:en|eng|english)(?:$|[^a-z])`)
	reKO         = regexp.MustCompile(`(?i)韩语|韩文|韓語|韓文|(?:^|[^a-z])(?:ko|kor|korean)(?:$|[^a-z])`)

	rePreview     = regexp.MustCompile(`(?i)(?:^|[^a-z])(?:pv|teaser|trailer|preview)(?:[ ._-]*\d+)?(?:$|[^a-z])|预告片?|預告片?|予告編`)
	reTVNumber    = regexp.MustCompile(`(?i)(?:\s+-\s+|\[|【)(\d{2,4})(?:v\d+)?(?:$|[\]】 ._(])|(?:^|[ ._-])s(?:eason)?[ ._-]*\d{1,2}(?:$|[ ._-])|第[零一二三四五六七八九十两\d]+季`)
	reFilm        = regexp.MustCompile(`剧场版|劇場版|(?i:\bthe movie\b)`)
	reReleaseTag  = regexp.MustCompile(`(?i)[ ._\-\[(]+(?:(?:19|20)\d{2}|(?:720|1080|1440|2160)p|4k|web[ ._-]?(?:dl|rip)|blu[ ._-]?ray|bdrip|remux|x26[45]|hevc)(?:$|[^a-z0-9])`)
	reLocalMarker = regexp.MustCompile(`(?i)[ ._\-\[]+(?:s(\d{1,2})[ ._-]*e|(\d{1,2})x|ep?[ ._-]*|第)(\d{1,4})(?:v\d+)?(?:$|[ ._\-\]()集话話])`)
	reQueryParse  = regexp.MustCompile(`(?i)^(.+?)\s+(?:S(\d{1,2})E|EP?)?(\d{1,4})$`)
	reAliasMarker = regexp.MustCompile(`(?i)[ ._-]+(?:s\d{1,2}e\d+|\d{4}[._ ]|ep\d{1,4})`)
)

func parseNumber(s string) (int, bool) {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "零":
		return 0, true
	case "一":
		return 1, true
	case "二", "两", "ii", "Ⅱ":
		return 2, true
	case "三", "iii", "Ⅲ":
		return 3, true
	case "四", "iv", "Ⅳ":
		return 4, true
	case "五":
		return 5, true
	case "六":
		return 6, true
	case "七":
		return 7, true
	case "八":
		return 8, true
	case "九":
		return 9, true
	case "十":
		return 10, true
	default:
		v, err := strconv.Atoi(strings.TrimSpace(s))
		if err != nil || v < 0 {
			return 0, false
		}
		return v, true
	}
}

func firstGroupNumber(re *regexp.Regexp, s string) (int, bool) {
	m := re.FindStringSubmatch(s)
	if len(m) < 2 {
		return 0, false
	}
	for _, g := range m[1:] {
		if g != "" {
			if n, ok := parseNumber(g); ok {
				return n, true
			}
		}
	}
	return 0, false
}

func isTitleSep(r rune) bool {
	switch r {
	case ' ', '.', '_', '-', ':', '：':
		return true
	default:
		return false
	}
}

func splitTitleWords(s string) []string {
	var out []string
	for _, w := range strings.FieldsFunc(s, isTitleSep) {
		if w != "" {
			out = append(out, w)
		}
	}
	return out
}

func skipGroup(s string) string {
	loc := reGroupPrefix.FindStringIndex(s)
	if loc == nil {
		return s
	}
	return s[loc[1]:]
}

// AfterTitle 在兼容空格/点/下划线/连字符分隔符的前提下剥离已知片名与别名，
// 保留原始后缀以便季集/预告片正则仍能看到边界分隔符。
// 防止数字片名（86、Station 19）、罗马数字片名（Lupin III）与片名含 Trailer/Episode 误判。
func AfterTitle(name, titles string) string {
	clean := skipGroup(name)
	best := ""
	found := false
	for _, title := range strings.Split(titles, "|") {
		words := splitTitleWords(skipGroup(title))
		if len(words) == 0 {
			continue
		}
		rest := clean
		matched := true
		for _, word := range words {
			rest = strings.TrimLeftFunc(rest, isTitleSep)
			if len(rest) < len(word) {
				matched = false
				break
			}
			prefix := rest[:len(word)]
			tail := rest[len(word):]
			if !strings.EqualFold(prefix, word) {
				matched = false
				break
			}
			if tail != "" {
				r := []rune(tail)[0]
				if unicode.IsLetter(r) || unicode.IsDigit(r) {
					matched = false
					break
				}
			}
			rest = tail
		}
		if matched && len(rest) < len(clean) {
			if !found || len(rest) < len(best) {
				best = rest
				found = true
			}
		}
	}
	if found {
		return best
	}
	return name
}

// SeasonEpisode 从字幕名中提取季号与集号。
func SeasonEpisode(name, titles string, loose bool) (season, episode int, hasSeason, hasEpisode bool) {
	suffix := AfterTitle(name, titles)
	if s, ok := firstGroupNumber(reSeason, name); ok {
		season, hasSeason = s, true
	} else if s, ok := firstGroupNumber(rePairSeason, name); ok {
		season, hasSeason = s, true
	} else if s, ok := firstGroupNumber(reRomanSeason, suffix); ok {
		season, hasSeason = s, true
	}

	if ep, ok := firstGroupNumber(reExplicitEp, name); ok {
		return season, ep, hasSeason, true
	}

	// 优先选择非年份的方括号数字（如 "Show [2024] [02]" -> 2），保留单独四位数集号（如 [1000]）。
	bracketMatches := reBracketEp.FindAllStringSubmatch(name, -1)
	var bracketEp int
	hasBracket := false
	bracketIsYear := false
	for _, m := range bracketMatches {
		if len(m) < 2 {
			continue
		}
		n, ok := parseNumber(m[1])
		if !ok {
			continue
		}
		isYear := n >= 1900 && n <= 2099
		if !hasBracket || (bracketIsYear && !isYear) {
			bracketEp = n
			hasBracket = true
			bracketIsYear = isYear
		}
	}
	if !loose || (hasBracket && !bracketIsYear) {
		if hasBracket {
			return season, bracketEp, hasSeason, true
		}
		return season, 0, hasSeason, false
	}

	// 发行年份可能出现在真正集号前（如 Show.2024.1000）
	loc := reLooseEp.FindStringSubmatchIndex(suffix)
	if loc == nil || loc[2] < 0 {
		if hasBracket {
			return season, bracketEp, hasSeason, true
		}
		return season, 0, hasSeason, false
	}
	n, ok := parseNumber(suffix[loc[2]:loc[3]])
	if !ok {
		if hasBracket {
			return season, bracketEp, hasSeason, true
		}
		return season, 0, hasSeason, false
	}
	if n >= 1900 && n <= 2099 {
		if nextN, nextOK := firstGroupNumber(reLooseEp, suffix[loc[3]:]); nextOK {
			return season, nextN, hasSeason, true
		}
	}
	return season, n, hasSeason, true
}

func normKey(s string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(s) {
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			b.WriteRune(r)
		}
	}
	return b.String()
}

// ParseQuery 从搜索词中解析 (片名, 季, 集)；电影模式不拆尾随数字。
func ParseQuery(q string, isMovie bool) (string, int, int) {
	q = strings.TrimSpace(q)
	if isMovie {
		return q, 1, 1
	}
	m := reQueryParse.FindStringSubmatch(q)
	if m == nil {
		return q, 1, 1
	}
	season := 1
	if m[2] != "" {
		if s, ok := parseNumber(m[2]); ok && s > 0 {
			season = s
		}
	}
	ep := 1
	if e, ok := parseNumber(m[3]); ok && e > 0 {
		ep = e
	}
	return strings.TrimSpace(m[1]), season, ep
}

// LocalQuery 仅将带有明确季集标记的本地文件名提升为剧集搜索词。
func LocalQuery(stem string) string {
	clean := reGroupPrefix.ReplaceAllString(stem, "")
	loc := reLocalMarker.FindStringSubmatchIndex(clean)
	if loc == nil {
		return stem
	}
	title := strings.TrimSpace(strings.NewReplacer(".", " ", "_", " ").Replace(clean[:loc[0]]))
	if title == "" {
		return stem
	}
	season := 1
	if loc[2] >= 0 && loc[3] > loc[2] {
		if s, ok := parseNumber(clean[loc[2]:loc[3]]); ok {
			season = s
		}
	} else if loc[4] >= 0 && loc[5] > loc[4] {
		if s, ok := parseNumber(clean[loc[4]:loc[5]]); ok {
			season = s
		}
	}
	ep, ok := parseNumber(clean[loc[6]:loc[7]])
	if !ok {
		return stem
	}
	return fmt.Sprintf("%s S%02dE%02d", title, season, ep)
}

// FileTitle 从剧集/番剧文件名中提取纯片名。
func FileTitle(file string) string {
	base := baseNameAnySlash(file)
	clean := reGroupPrefix.ReplaceAllString(base, "")
	loc := reEpMark.FindStringIndex(clean)
	if loc == nil {
		return ""
	}
	prefix := clean[:loc[0]]
	for _, sep := range []string{"~", "～", "(", "["} {
		if idx := strings.Index(prefix, sep); idx >= 0 {
			prefix = prefix[:idx]
		}
	}
	name := strings.TrimSpace(strings.NewReplacer(".", " ", "_", " ").Replace(prefix))
	if len(name) > 150 || strings.ContainsAny(name, "?|:&=") {
		return ""
	}
	return strings.TrimSpace(name)
}

// MovieFileTitle 从电影文件名中剥离发布组与清晰度/编码标签提取片名。
func MovieFileTitle(file string) string {
	if strings.ContainsAny(file, "?|=#") || strings.Contains(file, "://") {
		return ""
	}
	base := baseNameAnySlash(file)
	stem := base
	if dot := strings.LastIndexByte(base, '.'); dot > 0 {
		ext := strings.ToLower(base[dot+1:])
		switch ext {
		case "mkv", "mp4", "avi", "strm", "m4v", "mov", "ts", "m2ts", "webm":
			stem = base[:dot]
		}
	}
	clean := reGroupPrefix.ReplaceAllString(stem, "")
	end := len(clean)
	if loc := reReleaseTag.FindStringIndex(clean); loc != nil {
		end = loc[0]
	}
	if end == len(clean) && clean == base {
		return ""
	}
	prefix := clean[:end]
	if idx := strings.IndexByte(prefix, '['); idx >= 0 {
		prefix = prefix[:idx]
	}
	title := strings.TrimSpace(strings.NewReplacer(".", " ", "_", " ").Replace(prefix))
	if len(title) > 150 || strings.ContainsAny(title, ":&") || len([]rune(normKey(title))) < 2 {
		return ""
	}
	return strings.Join(strings.Fields(title), " ")
}

// BuildSearchAliases 从中文标题、原名、文件名去重提取最多 3 个搜索别名。
func BuildSearchAliases(title, originalTitle, fileName string, isMovie bool) []string {
	var out []string
	add := func(s string) {
		s = strings.TrimSpace(s)
		if s == "" || len(s) >= 200 || strings.ContainsAny(s, "/\\?|=#") {
			return
		}
		k := normKey(s)
		if k == "" {
			return
		}
		for _, exist := range out {
			if normKey(exist) == k {
				return
			}
		}
		if len(out) < 3 {
			out = append(out, s)
		}
	}
	for _, part := range strings.Split(title, "|") {
		add(part)
	}
	add(originalTitle)
	if isMovie {
		add(MovieFileTitle(fileName))
	} else {
		stem := baseNameAnySlash(fileName)
		if loc := reAliasMarker.FindStringIndex(stem); loc != nil {
			cand := strings.TrimSpace(strings.NewReplacer(".", " ", "_", " ").Replace(stem[:loc[0]]))
			if len(cand) < 160 {
				add(cand)
			}
		}
		add(FileTitle(fileName))
	}
	return out
}

// LangLabel 归一化字幕语种标签（例如 "简中+英语" / "繁中+日语" / "简中" / "未标注"）。
func LangLabel(rawLang, name string) string {
	raw := strings.ToLower(strings.TrimSpace(rawLang))
	target := " " + raw + " "
	if raw == "" || raw == "其他" {
		target = strings.ToLower(name)
	}
	var parts []string
	if reSimplified.MatchString(target) {
		parts = append(parts, "简中")
	}
	if reTrad.MatchString(target) {
		parts = append(parts, "繁中")
	}
	if len(parts) == 0 {
		for _, code := range strings.Split(raw, "&") {
			switch strings.TrimSpace(code) {
			case "zh", "chi", "zho", "中文", "chinese", "中字":
				parts = append(parts, "中文")
			}
			if len(parts) > 0 {
				break
			}
		}
		if len(parts) == 0 && (strings.Contains(target, "中英") || strings.Contains(target, "中日") || strings.Contains(target, "中字")) {
			parts = append(parts, "中文")
		}
	}
	if reJA.MatchString(target) {
		parts = append(parts, "日语")
	}
	if reEN.MatchString(target) {
		parts = append(parts, "英语")
	}
	if reKO.MatchString(target) {
		parts = append(parts, "韩语")
	}
	if len(parts) == 0 {
		if raw == "" {
			return "未标注"
		}
		return raw
	}
	return strings.Join(parts, "+")
}

// LangFilters 返回 8 档语种筛选布尔数组（顺序与 PR #71 一致）：
// [0]=全部, [1]=简中, [2]=繁中, [3]=双语, [4]=日语, [5]=英语, [6]=韩语, [7]=其他。
func LangFilters(label string) [8]bool {
	bilingual := strings.Contains(label, "+")
	isKnownSingle := label == "简中" || label == "繁中" || label == "日语" || label == "英语" || label == "韩语"
	return [8]bool{
		true,
		strings.Contains(label, "简中"),
		strings.Contains(label, "繁中"),
		bilingual,
		label == "日语",
		label == "英语",
		label == "韩语",
		!bilingual && !isKnownSingle,
	}
}

// LangTags 返回语义化语种筛选标签，便于三端按标签名而非下标过滤。
func LangTags(label string) []string {
	f := LangFilters(label)
	tags := []string{"all"}
	if f[3] {
		tags = append(tags, "bilingual")
	}
	if f[1] {
		tags = append(tags, "zh-hans")
	}
	if f[2] {
		tags = append(tags, "zh-hant")
	}
	if f[5] {
		tags = append(tags, "en")
	}
	if f[4] {
		tags = append(tags, "ja")
	}
	if f[6] {
		tags = append(tags, "ko")
	}
	if f[7] {
		tags = append(tags, "other")
	}
	return tags
}

// IsChineseLabel 判断语种标签是否包含中文。
func IsChineseLabel(label string) bool {
	return strings.Contains(label, "简中") || strings.Contains(label, "繁中") || strings.Contains(label, "中文")
}

// SameRelease 判断字幕名是否与视频文件名同版（同 stem 前缀）。
func SameRelease(name, file string) bool {
	if file == "" {
		return false
	}
	base := baseNameAnySlash(file)
	stem := base
	if dot := strings.LastIndexByte(base, '.'); dot > 0 {
		stem = base[:dot]
	}
	if stem == "" {
		return false
	}
	return strings.HasPrefix(strings.ToLower(name), strings.ToLower(stem)+".")
}

// FilterKind 按电影/剧集类型过滤预告片、错配剧集标记与剧场版（保留片名自带 Trailer/Episode 的正片）。
func FilterKind(hits []SubtitleHit, isMovie, isEpisode bool, title, titles string) []SubtitleHit {
	film := reFilm.MatchString(title)
	out := make([]SubtitleHit, 0, len(hits))
	for _, h := range hits {
		if h.Action == ActionWeb {
			out = append(out, h)
			continue
		}
		suffix := AfterTitle(h.Title, titles)
		if rePreview.MatchString(suffix) {
			continue
		}
		if isMovie {
			if reExplicitEp.MatchString(suffix) {
				continue
			}
			hasTVNum := false
			for _, m := range reTVNumber.FindAllStringSubmatch(suffix, -1) {
				if len(m) > 1 && m[1] != "" {
					if n, ok := parseNumber(m[1]); ok && n >= 1900 && n <= 2099 {
						continue
					}
				}
				hasTVNum = true
				break
			}
			if hasTVNum {
				continue
			}
		} else if isEpisode && !film && reFilm.MatchString(h.Title) {
			continue
		}
		out = append(out, h)
	}
	return out
}

// PreferComplete 按视频时长过滤明显不匹配的残缺/预告片字幕，优先匹配时长并去重。
func PreferComplete(hits []SubtitleHit, durationSec float64) []SubtitleHit {
	target := int64(math.Round(durationSec * 1000))
	filtered := make([]SubtitleHit, 0, len(hits))
	for _, h := range hits {
		if target >= 600_000 && h.DurationMs > 0 {
			diff := absInt64(h.DurationMs - target)
			if diff > target/100*35 {
				continue
			}
		}
		filtered = append(filtered, h)
	}

	sort.SliceStable(filtered, func(i, j int) bool {
		return completeRank(filtered[i], target) < completeRank(filtered[j], target)
	})

	seen := make(map[string]bool, len(filtered))
	out := make([]SubtitleHit, 0, len(filtered))
	for _, h := range filtered {
		label := LangLabel(h.Lang, h.Title)
		k := strings.ToLower(h.Title) + "\x00" + label
		if seen[k] {
			continue
		}
		seen[k] = true
		out = append(out, h)
	}
	return out
}

func completeRank(h SubtitleHit, target int64) int64 {
	if target <= 0 {
		return math.MaxInt64 - h.DurationMs
	}
	if h.DurationMs == 0 {
		// 时长未知排在 ±5% 精确匹配之后、远偏差之前；双语优先。
		bonus := int64(1)
		if strings.Contains(h.Lang, "&") || strings.Contains(LangLabel(h.Lang, h.Title), "+") {
			bonus = 0
		}
		return (1 << 50) + bonus
	}
	diff := absInt64(h.DurationMs - target)
	if diff <= target/20 {
		return diff
	}
	return (2 << 50) + diff
}

// FilterEpisodes 剧集季集严格筛选、去重与排序（完整移植 PR #71 逻辑）。
func FilterEpisodes(hits []SubtitleHit, season, ep int, titles, file string) []SubtitleHit {
	var keys []string
	for _, t := range strings.Split(titles, "|") {
		short := t
		for _, sep := range []string{"~", "～", "：", ":", "("} {
			if idx := strings.Index(short, sep); idx >= 0 {
				short = short[:idx]
			}
		}
		k := normKey(short)
		if len([]rune(k)) >= 2 {
			keys = append(keys, k)
		}
	}

	type rankedItem struct {
		unverified bool
		notExact   bool
		langRank   int
		tier       int
		hit        SubtitleHit
	}

	seen := make(map[string]bool, len(hits))
	ranked := make([]rankedItem, 0, len(hits))
	for _, h := range hits {
		exact := SameRelease(h.Title, file)
		listedS, listedEp, hasS, hasEp := SeasonEpisode(h.Title, titles, true)
		if (hasS && listedS != season) || (hasEp && listedEp != ep) {
			continue
		}
		if !exact && reExtra.MatchString(h.Title) {
			continue
		}
		norm := normKey(h.Title)
		named := false
		for _, k := range keys {
			if strings.Contains(norm, k) {
				named = true
				break
			}
		}
		if !exact && !named && len(keys) > 0 {
			continue
		}
		label := LangLabel(h.Lang, h.Title)
		dedupKey := norm + "\x00" + label
		if seen[dedupKey] {
			continue
		}
		seen[dedupKey] = true

		tier := 3
		switch {
		case exact:
			tier = 0
		case hasEp && listedEp == ep && hasS && listedS == season:
			tier = 1
		case hasEp && listedEp == ep && season == 1:
			tier = 2
		}
		langRank := 2
		switch {
		case strings.Contains(label, "简中"):
			langRank = 0
		case strings.Contains(label, "繁中"):
			langRank = 1
		}
		h.ExactMatch = exact
		ranked = append(ranked, rankedItem{
			unverified: tier == 3,
			notExact:   !exact,
			langRank:   langRank,
			tier:       tier,
			hit:        h,
		})
	}

	sort.SliceStable(ranked, func(i, j int) bool {
		a, b := ranked[i], ranked[j]
		if a.unverified != b.unverified {
			return !a.unverified
		}
		if a.notExact != b.notExact {
			return !a.notExact
		}
		if a.langRank != b.langRank {
			return a.langRank < b.langRank
		}
		return a.tier < b.tier
	})

	hasKnown := false
	for _, r := range ranked {
		if !r.unverified {
			hasKnown = true
			break
		}
	}

	out := make([]SubtitleHit, 0, len(ranked))
	for _, r := range ranked {
		if r.unverified && hasKnown {
			continue
		}
		h := r.hit
		if r.unverified {
			h.Title = "季集待核对 · " + h.Title
		}
		out = append(out, h)
	}
	return out
}

// EnrichHit 填充字幕条目的展示字段（LangLabel / LangFilters / LangTags / Heading / Summary / ExactMatch）。
func EnrichHit(h *SubtitleHit, query, titles, fileName string, isMovie bool) {
	label := LangLabel(h.Lang, h.Title)
	h.LangLabel = label
	h.LangFilters = LangFilters(label)
	h.LangTags = LangTags(label)
	h.ExactMatch = SameRelease(h.Title, fileName)
	h.Heading = FormatHeading(h, query, titles)
	h.Summary, _ = FormatSummary(h, fileName, isMovie)
	h.DurationUnknown = isMovie && h.Action == ActionDownload && h.DurationMs <= 0
}

// FormatHeading 生成卡片主标题（如 "S01E02  示例剧集" 或 "第 02 集  示例剧集"）。
func FormatHeading(h *SubtitleHit, query, titles string) string {
	title, _, _ := ParseQuery(query, false)
	if title == "" {
		title = h.Title
	}
	if h.Action == ActionWeb {
		return "网页搜索 · " + title
	}
	if strings.HasPrefix(h.Title, "季集待核对") {
		return "待核对 · " + title
	}
	s, ep, hasS, hasEp := SeasonEpisode(h.Title, titles, title != strings.TrimSpace(query))
	switch {
	case hasS && hasEp:
		return fmt.Sprintf("S%02dE%02d  %s", s, ep, title)
	case !hasS && hasEp:
		return fmt.Sprintf("第 %02d 集  %s", ep, title)
	case hasS && !hasEp:
		return fmt.Sprintf("第 %02d 季  %s", s, title)
	default:
		return title
	}
}

// FormatSummary 生成卡片副标题摘要（如 "简中+英语 · ASS · 同版 · 23:42"）。
func FormatSummary(h *SubtitleHit, fileName string, isMovie bool) (string, [8]bool) {
	label := LangLabel(h.Lang, h.Title)
	filters := LangFilters(label)
	parts := []string{label}
	if h.Action == ActionDownload && h.Ext != "" {
		parts = append(parts, strings.ToUpper(h.Ext))
	}
	if SameRelease(h.Title, fileName) {
		parts = append(parts, "同版")
	}
	if h.DurationMs > 0 {
		parts = append(parts, fmt.Sprintf("%02d:%02d", h.DurationMs/60000, (h.DurationMs/1000)%60))
	} else if isMovie && h.Action == ActionDownload {
		parts = append(parts, "时长未知")
	}
	if h.Group != "" {
		parts = append(parts, h.Group)
	}
	return strings.Join(parts, " · "), filters
}

func baseNameAnySlash(p string) string {
	if i := strings.LastIndexAny(p, `/\`); i >= 0 {
		return p[i+1:]
	}
	return p
}

func absInt64(v int64) int64 {
	if v < 0 {
		return -v
	}
	return v
}
