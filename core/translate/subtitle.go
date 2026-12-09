package translate

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

// Cue 单条字幕对白事件。
type Cue struct {
	Index         int     // 1-based 顺序编号
	StartSec      float64 // 开始时间（秒）
	EndSec        float64 // 结束时间（秒）
	Text          string  // 清理标签后的纯文本（多行用 \n 分隔）
	RawText       string  // 原始文本（ASS 保留原始特效标签）
	PrefixTags    string  // 需要保留的头部定位标签（如 {\an8} / {\pos(x,y)}）
	Layer         int     // ASS Layer
	Style         string  // ASS Style 名
	Name          string  // ASS Name/Actor
	MarginL       int
	MarginR       int
	MarginV       int
	Effect        string
	SkipTranslate bool // 矢量绘图行或纯空/纯符号行不送翻译
}

// Document 解析后的统一字幕文档。
type Document struct {
	Format          string   // "srt" | "vtt" | "ass"
	RawHeader       string   // ASS 的 [Script Info] + [V4+ Styles] 原样保留，供不覆写样式时复用
	StyleCount      int      // ASS [V4+ Styles] 中定义的样式条数
	HasComplexASS   bool     // 是否包含多样式或定位/动效特效
	EventsFormat    []string // ASS [Events] Format 字段列表
	Cues            []Cue
	ChineseRatio    float64 // 正文汉字占比 0..1
	DetectedSrcLang string  // 启发式语言猜测（eng / jpn / kor / chs / ""）
}

var (
	reSRTTime      = regexp.MustCompile(`(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})`)
	reVTTShortTime = regexp.MustCompile(`(\d{1,2}):(\d{2})[.,](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2})[.,](\d{1,3})`)
	reHTMLTag      = regexp.MustCompile(`<[^>]+>`)
	reASSOverride  = regexp.MustCompile(`\{[^}]*\}`)
	reASSDrawing   = regexp.MustCompile(`\\p[1-9]`)
	reASSComplex   = regexp.MustCompile(`\\(pos|move|org|clip|iclip|fad|fade|t\(|frz|frx|fry|fscx|fscy|k\d|kf\d|ko\d|be\d|blur)`)
	reASSKeepPos   = regexp.MustCompile(`\\(an[1-9]|a\d+|pos\([^)]*\)|move\([^)]*\))`)
)

// ParseSubtitle 解析 SRT / WebVTT / ASS 字幕原文。
func ParseSubtitle(raw, formatHint string) (*Document, error) {
	// 去掉 UTF-8 BOM 并统一换行符
	clean := strings.TrimPrefix(raw, "\uFEFF")
	clean = strings.ReplaceAll(clean, "\r\n", "\n")
	clean = strings.ReplaceAll(clean, "\r", "\n")

	fmtKind := detectFormat(clean, formatHint)
	var doc *Document
	switch fmtKind {
	case "ass":
		doc = parseASS(clean)
	case "vtt":
		doc = parseVTT(clean)
	default:
		doc = parseSRT(clean)
	}
	if len(doc.Cues) == 0 {
		return nil, fmt.Errorf("未解析到任何有效字幕条目")
	}
	analyzeDocument(doc)
	return doc, nil
}

func detectFormat(text, hint string) string {
	h := strings.ToLower(strings.TrimSpace(hint))
	if h == "ssa" {
		h = "ass"
	}
	head := text
	if len(head) > 512 {
		head = head[:512]
	}
	if strings.Contains(head, "[Script Info]") || strings.Contains(text, "\n[Events]") {
		return "ass"
	}
	if strings.HasPrefix(strings.TrimSpace(head), "WEBVTT") {
		return "vtt"
	}
	if h == "ass" || h == "vtt" || h == "srt" {
		return h
	}
	return "srt"
}

func parseSRT(text string) *Document {
	doc := &Document{Format: "srt"}
	blocks := strings.Split(text, "\n\n")
	idx := 0
	for _, blk := range blocks {
		lines := strings.Split(strings.TrimSpace(blk), "\n")
		if len(lines) < 2 {
			continue
		}
		timeLineIdx := -1
		var startSec, endSec float64
		for i, ln := range lines {
			if s, e, ok := parseArrowTime(ln); ok {
				timeLineIdx = i
				startSec, endSec = s, e
				break
			}
		}
		if timeLineIdx < 0 || timeLineIdx+1 >= len(lines) {
			continue
		}
		rawBody := strings.Join(lines[timeLineIdx+1:], "\n")
		prefix := extractKeepPosTags(rawBody)
		plain := cleanPlainText(rawBody)
		if plain == "" {
			continue
		}
		idx++
		doc.Cues = append(doc.Cues, Cue{
			Index:         idx,
			StartSec:      startSec,
			EndSec:        endSec,
			Text:          plain,
			RawText:       rawBody,
			PrefixTags:    prefix,
			SkipTranslate: shouldSkipText(plain),
		})
	}
	return doc
}

func parseVTT(text string) *Document {
	doc := &Document{Format: "vtt"}
	// 跳过 WEBVTT 头及 NOTE/STYLE 块
	blocks := strings.Split(text, "\n\n")
	idx := 0
	for _, blk := range blocks {
		trimmed := strings.TrimSpace(blk)
		if trimmed == "" || strings.HasPrefix(trimmed, "WEBVTT") ||
			strings.HasPrefix(trimmed, "NOTE") || strings.HasPrefix(trimmed, "STYLE") {
			continue
		}
		lines := strings.Split(trimmed, "\n")
		timeLineIdx := -1
		var startSec, endSec float64
		for i, ln := range lines {
			if s, e, ok := parseArrowTime(ln); ok {
				timeLineIdx = i
				startSec, endSec = s, e
				break
			}
		}
		if timeLineIdx < 0 || timeLineIdx+1 >= len(lines) {
			continue
		}
		rawBody := strings.Join(lines[timeLineIdx+1:], "\n")
		plain := cleanPlainText(rawBody)
		if plain == "" {
			continue
		}
		idx++
		doc.Cues = append(doc.Cues, Cue{
			Index:         idx,
			StartSec:      startSec,
			EndSec:        endSec,
			Text:          plain,
			RawText:       rawBody,
			SkipTranslate: shouldSkipText(plain),
		})
	}
	return doc
}

func parseASS(text string) *Document {
	doc := &Document{Format: "ass"}
	lines := strings.Split(text, "\n")

	var headerBuf strings.Builder
	section := ""
	inEvents := false
	fieldIndex := map[string]int{
		"layer": 0, "start": 1, "end": 2, "style": 3, "name": 4,
		"marginl": 5, "marginr": 6, "marginv": 7, "effect": 8, "text": 9,
	}
	textCol := 9
	complexCount := 0
	idx := 0

	for _, ln := range lines {
		trim := strings.TrimSpace(ln)
		if strings.HasPrefix(trim, "[") && strings.HasSuffix(trim, "]") {
			section = strings.ToLower(trim)
			if section == "[events]" {
				inEvents = true
			} else {
				inEvents = false
				headerBuf.WriteString(ln)
				headerBuf.WriteByte('\n')
			}
			continue
		}
		if !inEvents {
			headerBuf.WriteString(ln)
			headerBuf.WriteByte('\n')
			if section == "[v4+ styles]" || section == "[v4 styles]" {
				if strings.HasPrefix(trim, "Style:") {
					doc.StyleCount++
				}
			}
			continue
		}
		// [Events] 段
		if strings.HasPrefix(trim, "Format:") {
			rawFields := strings.Split(strings.TrimSpace(strings.TrimPrefix(trim, "Format:")), ",")
			doc.EventsFormat = make([]string, 0, len(rawFields))
			fieldIndex = map[string]int{}
			for i, f := range rawFields {
				k := strings.ToLower(strings.TrimSpace(f))
				doc.EventsFormat = append(doc.EventsFormat, strings.TrimSpace(f))
				fieldIndex[k] = i
				if k == "text" {
					textCol = i
				}
			}
			continue
		}
		if !strings.HasPrefix(trim, "Dialogue:") {
			continue
		}
		payload := strings.TrimSpace(strings.TrimPrefix(trim, "Dialogue:"))
		parts := strings.SplitN(payload, ",", textCol+1)
		if len(parts) <= textCol {
			continue
		}
		getField := func(name string) string {
			if i, ok := fieldIndex[name]; ok && i < len(parts) {
				return strings.TrimSpace(parts[i])
			}
			return ""
		}
		startSec, ok1 := parseASSTime(getField("start"))
		endSec, ok2 := parseASSTime(getField("end"))
		if !ok1 || !ok2 {
			continue
		}
		rawText := parts[textCol]
		isDrawing := reASSDrawing.MatchString(rawText)
		if reASSComplex.MatchString(rawText) || isDrawing {
			complexCount++
		}
		prefix := extractKeepPosTags(rawText)
		plain := cleanASSText(rawText)

		layer, _ := strconv.Atoi(getField("layer"))
		ml, _ := strconv.Atoi(getField("marginl"))
		mr, _ := strconv.Atoi(getField("marginr"))
		mv, _ := strconv.Atoi(getField("marginv"))

		idx++
		doc.Cues = append(doc.Cues, Cue{
			Index:         idx,
			StartSec:      startSec,
			EndSec:        endSec,
			Text:          plain,
			RawText:       rawText,
			PrefixTags:    prefix,
			Layer:         layer,
			Style:         getField("style"),
			Name:          getField("name"),
			MarginL:       ml,
			MarginR:       mr,
			MarginV:       mv,
			Effect:        getField("effect"),
			SkipTranslate: isDrawing || plain == "" || shouldSkipText(plain),
		})
	}

	doc.RawHeader = strings.TrimRight(headerBuf.String(), "\n")
	// 多于 1 个样式，或包含较多定位/动效特效时判定为复杂 ASS
	if doc.StyleCount > 1 || complexCount >= 3 {
		doc.HasComplexASS = true
	}
	return doc
}

func parseArrowTime(line string) (float64, float64, bool) {
	if m := reSRTTime.FindStringSubmatch(line); m != nil {
		s := hmsMsToSec(m[1], m[2], m[3], m[4])
		e := hmsMsToSec(m[5], m[6], m[7], m[8])
		return s, e, true
	}
	if m := reVTTShortTime.FindStringSubmatch(line); m != nil {
		s := hmsMsToSec("0", m[1], m[2], m[3])
		e := hmsMsToSec("0", m[4], m[5], m[6])
		return s, e, true
	}
	return 0, 0, false
}

func hmsMsToSec(h, m, s, ms string) float64 {
	hh, _ := strconv.Atoi(h)
	mm, _ := strconv.Atoi(m)
	ss, _ := strconv.Atoi(s)
	// 毫秒可能是 1~3 位，按右补 0 处理
	for len(ms) < 3 {
		ms += "0"
	}
	if len(ms) > 3 {
		ms = ms[:3]
	}
	mss, _ := strconv.Atoi(ms)
	return float64(hh*3600+mm*60+ss) + float64(mss)/1000.0
}

func parseASSTime(s string) (float64, bool) {
	// H:MM:SS.cs
	s = strings.TrimSpace(s)
	parts := strings.Split(s, ":")
	if len(parts) != 3 {
		return 0, false
	}
	h, err1 := strconv.Atoi(parts[0])
	m, err2 := strconv.Atoi(parts[1])
	secParts := strings.SplitN(parts[2], ".", 2)
	sec, err3 := strconv.Atoi(secParts[0])
	cs := 0
	if len(secParts) == 2 {
		cstr := secParts[1]
		if len(cstr) == 1 {
			cstr += "0"
		} else if len(cstr) > 2 {
			cstr = cstr[:2]
		}
		cs, _ = strconv.Atoi(cstr)
	}
	if err1 != nil || err2 != nil || err3 != nil {
		return 0, false
	}
	return float64(h*3600+m*60+sec) + float64(cs)/100.0, true
}

func extractKeepPosTags(raw string) string {
	// 只保留位于开头的定位标签（如 {\an8} / {\pos(960,120)}）
	var kept []string
	for _, m := range reASSOverride.FindAllString(raw, 2) {
		tags := reASSKeepPos.FindAllString(m, -1)
		kept = append(kept, tags...)
	}
	if len(kept) == 0 {
		return ""
	}
	return "{" + strings.Join(kept, "") + "}"
}

func cleanPlainText(raw string) string {
	s := reHTMLTag.ReplaceAllString(raw, "")
	s = reASSOverride.ReplaceAllString(s, "")
	s = strings.ReplaceAll(s, `\N`, "\n")
	s = strings.ReplaceAll(s, `\n`, "\n")
	s = strings.ReplaceAll(s, `\h`, " ")
	lines := strings.Split(s, "\n")
	out := make([]string, 0, len(lines))
	for _, ln := range lines {
		t := strings.TrimSpace(ln)
		if t != "" {
			out = append(out, t)
		}
	}
	return strings.Join(out, "\n")
}

func cleanASSText(raw string) string {
	s := reASSOverride.ReplaceAllString(raw, "")
	s = strings.ReplaceAll(s, `\N`, "\n")
	s = strings.ReplaceAll(s, `\n`, "\n")
	s = strings.ReplaceAll(s, `\h`, " ")
	lines := strings.Split(s, "\n")
	out := make([]string, 0, len(lines))
	for _, ln := range lines {
		t := strings.TrimSpace(ln)
		if t != "" {
			out = append(out, t)
		}
	}
	return strings.Join(out, "\n")
}

// shouldSkipText 仅含空白/标点/数字/音符的行无需送 LLM 翻译。
func shouldSkipText(s string) bool {
	hasLetter := false
	for _, r := range s {
		if unicode.IsLetter(r) {
			hasLetter = true
			break
		}
	}
	return !hasLetter
}

func analyzeDocument(doc *Document) {
	var totalLetters, hanCount, kanaCount, hangulCount, latinCount int
	for _, c := range doc.Cues {
		if c.SkipTranslate {
			continue
		}
		for _, r := range c.Text {
			if !unicode.IsLetter(r) {
				continue
			}
			totalLetters++
			switch {
			case unicode.In(r, unicode.Hiragana, unicode.Katakana):
				kanaCount++
			case unicode.In(r, unicode.Hangul):
				hangulCount++
			case unicode.In(r, unicode.Han):
				hanCount++
			case unicode.In(r, unicode.Latin):
				latinCount++
			}
		}
	}
	if totalLetters == 0 {
		return
	}
	// 日文中夹杂大量汉字，所以只要假名明显出现就不算纯中文
	if kanaCount > totalLetters/20 {
		doc.DetectedSrcLang = "jpn"
		doc.ChineseRatio = 0
		return
	}
	if hangulCount > totalLetters/10 {
		doc.DetectedSrcLang = "kor"
		doc.ChineseRatio = 0
		return
	}
	doc.ChineseRatio = float64(hanCount) / float64(totalLetters)
	if doc.ChineseRatio >= 0.15 {
		doc.DetectedSrcLang = "chs"
	} else if latinCount > totalLetters/3 {
		doc.DetectedSrcLang = "eng"
	}
}

// IsChineseTrackLang 判断轨道语言标记是否代表中文。
func IsChineseTrackLang(lang string) bool {
	switch strings.ToLower(strings.TrimSpace(lang)) {
	case "chi", "zho", "zh", "chs", "cht", "zh-cn", "zh-tw", "zh-hk", "zh-hans", "zh-hant", "sc", "tc", "cn":
		return true
	default:
		return false
	}
}

// ShouldApplyPresetStyle 智能样式覆盖判定（SPEC §3.3）：
//   1. 用户强制开启 ForceStyle -> true；
//   2. 源字幕为非中文（轨道非中文且正文汉字占比 < 15%）且无复杂 ASS 特效 -> true；
//   3. 否则保留原样式不覆盖 -> false。
func ShouldApplyPresetStyle(doc *Document, trackLang string, forceStyle bool) bool {
	if forceStyle {
		return true
	}
	if doc == nil {
		return true
	}
	// 纯 SRT / VTT 本身没有任何样式，翻译完一定需要应用预设样式
	if doc.Format != "ass" {
		if IsChineseTrackLang(trackLang) && doc.ChineseRatio >= 0.15 {
			// 已是中文纯文本，非强制时也允许用预设渲染（因为 SRT 本无 ASS 样式）
			return true
		}
		return true
	}
	// ASS 格式：如果已有复杂样式且用户未强制覆盖，则尊重原特效
	if doc.HasComplexASS {
		return false
	}
	// 非中文 + 单一基础白板 ASS -> 自动套用预设样式
	if !IsChineseTrackLang(trackLang) && doc.ChineseRatio < 0.15 {
		return true
	}
	return false
}

// ContentHash 计算文档规范化内容的 SHA256 哈希，用作翻译缓存主键。
func (d *Document) ContentHash() string {
	h := sha256.New()
	for _, c := range d.Cues {
		fmt.Fprintf(h, "%.2f|%.2f|%s\n", c.StartSec, c.EndSec, c.Text)
	}
	return hex.EncodeToString(h.Sum(nil))
}
