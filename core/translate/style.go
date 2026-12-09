package translate

import (
	"fmt"
	"path/filepath"
	"regexp"
	"strings"
	"unicode"
)

// StylePreset 5 套固定配色样式元信息（SPEC §3.2）。
// 所有 5 套样式共享完全一致的排版位置、字号（下层 76px / 上层 50px）、边距（18 / 108）和描边粗细。
type StylePreset struct {
	ID              int    `json:"id"`
	Name            string `json:"name"`
	Desc            string `json:"desc"`
	OrigPrimary     string `json:"orig_primary"`      // ASS &HAABBGGRR
	OrigOutline     string `json:"orig_outline"`      // ASS &HAABBGGRR
	TransPrimary    string `json:"trans_primary"`     // ASS &HAABBGGRR
	TransOutline    string `json:"trans_outline"`     // ASS &HAABBGGRR
	OrigPreviewHex  string `json:"orig_preview_hex"`  // UI 色块预览 #RRGGBB
	TransPreviewHex string `json:"trans_preview_hex"` // UI 色块预览 #RRGGBB
	OutlineHex      string `json:"outline_hex"`       // UI 描边预览 #RRGGBB
}

// CustomStyle 用户自定义双语字幕样式（当 StylePreset == 4 时生效）。
type CustomStyle struct {
	OrigFont     string `json:"orig_font"`     // 留空默认系统字体
	TransFont    string `json:"trans_font"`    // 留空默认系统字体
	OrigSize     int    `json:"orig_size"`     // 28..120，默认 72
	TransSize    int    `json:"trans_size"`    // 28..120，默认 56
	LineGap      int    `json:"line_gap"`      // -20..60，默认 4
	OrigColor    string `json:"orig_color"`    // #RRGGBB
	OrigOutline  string `json:"orig_outline"`  // #RRGGBB
	TransColor   string `json:"trans_color"`   // #RRGGBB
	TransOutline string `json:"trans_outline"` // #RRGGBB
}

// HexToASSColor 将 #RRGGBB 转为 ASS 的 &H00BBGGRR；非法时回退 fallback。
func HexToASSColor(hex string, fallback string) string {
	s := strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(hex), "#"))
	if len(s) != 6 {
		return fallback
	}
	for _, r := range s {
		if !((r >= '0' && r <= '9') || (r >= 'a' && r <= 'f') || (r >= 'A' && r <= 'F')) {
			return fallback
		}
	}
	s = strings.ToUpper(s)
	return "&H00" + s[4:6] + s[2:4] + s[0:2]
}

// StylePresets 内置 3 套预设样式 + 第 4 套自定义样式（均经 libass 1920x1080 实测确认）。
var StylePresets = []StylePreset{
	{
		ID:              1,
		Name:            "欧美剧经典双语",
		Desc:            "原文黄字黑边 · 译文白字黑边",
		OrigPrimary:     "&H004FD5FF", // #FFD54F
		OrigOutline:     "&H00000000", // #000000
		TransPrimary:    "&H00FFFFFF", // #FFFFFF
		TransOutline:    "&H00000000", // #000000
		OrigPreviewHex:  "#FFD54F",
		TransPreviewHex: "#FFFFFF",
		OutlineHex:      "#000000",
	},
	{
		ID:              2,
		Name:            "日韩剧清新白字",
		Desc:            "双语纯白填充 · 黑色描边",
		OrigPrimary:     "&H00FFFFFF",
		OrigOutline:     "&H00000000",
		TransPrimary:    "&H00FFFFFF",
		TransOutline:    "&H00000000",
		OrigPreviewHex:  "#FFFFFF",
		TransPreviewHex: "#FFFFFF",
		OutlineHex:      "#000000",
	},
	{
		ID:              3,
		Name:            "樱花粉描边白字",
		Desc:            "白色填充 · 全粉色描边",
		OrigPrimary:     "&H00FFFFFF",
		OrigOutline:     "&H009D6BFF", // #FF6B9D
		TransPrimary:    "&H00FFFFFF",
		TransOutline:    "&H009D6BFF", // #FF6B9D
		OrigPreviewHex:  "#FFFFFF",
		TransPreviewHex: "#FFFFFF",
		OutlineHex:      "#FF6B9D",
	},
	{
		ID:              4,
		Name:            "自定义样式",
		Desc:            "自定义字体、字号、间距与填充/描边色",
		OrigPrimary:     "&H004FD5FF",
		OrigOutline:     "&H00000000",
		TransPrimary:    "&H00FFFFFF",
		TransOutline:    "&H00000000",
		OrigPreviewHex:  "#FFD54F",
		TransPreviewHex: "#FFFFFF",
		OutlineHex:      "#000000",
	},
}

// LookupStyle 获取指定编号样式（越界回退样式 1）。
func LookupStyle(id int) StylePreset {
	for _, s := range StylePresets {
		if s.ID == id {
			return s
		}
	}
	return StylePresets[0]
}

// RenderOptions ASS/SRT 渲染参数。
type RenderOptions struct {
	StylePreset   int
	LayoutOrder   string // trans_bottom | trans_top
	BilingualMode string // bilingual | target_only
	ApplyPreset   bool   // true = 套用统一托底预设样式；false = 保留原 ASS 样式
	Title         string
	CustomStyle   *CustomStyle
}

// RenderASS 把文档 + 译文映射（key 为 1-based Cue.Index）渲染为标准 ASS 文本。
//
// 关键排版保障（经 libass 1920x1080 实测）：
//   - 强制单行原文 + 单行译文（合并原字幕与译文中的硬换行），避免 4 行堆叠推高屏幕；
//   - 下层（托底主位）：Fontsize=72, MarginV=10, Outline=2.4, Shadow=0.9（贴底）
//   - 上层（辅助对照）：Fontsize=48, MarginV=78, Outline=2.0, Shadow=0.7（紧凑间距，不碰撞）
//   - 始终先发射下层 Dialogue、再发射上层 Dialogue，防止 libass 碰撞推挤导致上下颠倒。
func RenderASS(doc *Document, translations map[int]string, opt RenderOptions) string {
	if doc == nil {
		return ""
	}
	if !opt.ApplyPreset && doc.Format == "ass" && doc.RawHeader != "" {
		return renderPreserveASS(doc, translations, opt)
	}
	preset := LookupStyle(opt.StylePreset)
	layout := opt.LayoutOrder
	if layout != LayoutTransBottom && layout != LayoutTransTop {
		layout = LayoutTransTop
	}
	bilingual := opt.BilingualMode != ModeTargetOnly

	title := strings.TrimSpace(opt.Title)
	if title == "" {
		title = "LinPlayer AI Translated Subtitle"
	}

	// 判断原文是否含 CJK 字符（日文/韩文等使用 Microsoft YaHei 防止方框，纯拉丁用 Segoe UI）
	origIsCJK := doc.DetectedSrcLang == "jpn" || doc.DetectedSrcLang == "kor" || doc.DetectedSrcLang == "chs"
	origFont := "Segoe UI"
	if origIsCJK {
		origFont = "Microsoft YaHei"
	}
	transFont := "Microsoft YaHei"

	// 根据排布方案分配下层(72px, MarginV=4 贴底) 与 上层(56px, MarginV=64 紧凑无碰撞)
	var transSize, origSize int
	var transMarginV, origMarginV int
	var transOutline, origOutline float64
	var transShadow, origShadow float64
	origPrimary := preset.OrigPrimary
	origOutlineCol := preset.OrigOutline
	transPrimary := preset.TransPrimary
	transOutlineCol := preset.TransOutline

	if layout == LayoutTransTop && bilingual {
		// 排布 B（默认）：译文在上 56px · 原文在下 72px（贴底托底）
		origSize, origMarginV, origOutline, origShadow = 72, 4, 2.4, 0.9
		transSize, transMarginV, transOutline, transShadow = 56, 64, 2.2, 0.8
	} else {
		// 排布 A 或单语模式：译文在下 72px（贴底托底）· 原文在上 56px
		transSize, transMarginV, transOutline, transShadow = 72, 4, 2.4, 0.9
		origSize, origMarginV, origOutline, origShadow = 56, 64, 2.2, 0.8
	}

	if opt.StylePreset == 4 && opt.CustomStyle != nil {
		cs := opt.CustomStyle
		if fn := sanitizeASSHeaderValue(cs.OrigFont); fn != "" {
			origFont = fn
		}
		if fn := sanitizeASSHeaderValue(cs.TransFont); fn != "" {
			transFont = fn
		}
		if cs.OrigSize >= 28 && cs.OrigSize <= 120 {
			origSize = cs.OrigSize
		}
		if cs.TransSize >= 28 && cs.TransSize <= 120 {
			transSize = cs.TransSize
		}
		gap := cs.LineGap
		if gap < -20 {
			gap = -20
		}
		if gap > 60 {
			gap = 60
		}
		if layout == LayoutTransTop && bilingual {
			origMarginV = 4
			transMarginV = origMarginV + int(float64(origSize)*0.78) + gap
			if transMarginV < 4 {
				transMarginV = 4
			}
		} else {
			transMarginV = 4
			origMarginV = transMarginV + int(float64(transSize)*0.78) + gap
			if origMarginV < 4 {
				origMarginV = 4
			}
		}
		origPrimary = HexToASSColor(cs.OrigColor, origPrimary)
		origOutlineCol = HexToASSColor(cs.OrigOutline, origOutlineCol)
		transPrimary = HexToASSColor(cs.TransColor, transPrimary)
		transOutlineCol = HexToASSColor(cs.TransOutline, transOutlineCol)
	}

	var b strings.Builder
	b.WriteString("[Script Info]\n")
	b.WriteString("Title: " + sanitizeASSHeaderValue(title) + "\n")
	b.WriteString("ScriptType: v4.00+\n")
	b.WriteString("WrapStyle: 2\n")
	b.WriteString("ScaledBorderAndShadow: yes\n")
	b.WriteString("PlayResX: 1920\n")
	b.WriteString("PlayResY: 1080\n")
	b.WriteString("YCbCr Matrix: TV.709\n\n")

	b.WriteString("[V4+ Styles]\n")
	b.WriteString("Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n")
	backColour := "&H64000000"
	fmt.Fprintf(&b, "Style: Trans,%s,%d,%s,&H000000FF,%s,%s,-1,0,0,0,100,100,0,0,1,%.1f,%.1f,2,48,48,%d,1\n",
		transFont, transSize, transPrimary, transOutlineCol, backColour, transOutline, transShadow, transMarginV)
	fmt.Fprintf(&b, "Style: Orig,%s,%d,%s,&H000000FF,%s,%s,-1,0,0,0,100,100,0,0,1,%.1f,%.1f,2,48,48,%d,1\n\n",
		origFont, origSize, origPrimary, origOutlineCol, backColour, origOutline, origShadow, origMarginV)

	b.WriteString("[Events]\n")
	b.WriteString("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")

	for _, c := range doc.Cues {
		start := FormatASSTime(c.StartSec)
		end := FormatASSTime(c.EndSec)
		origEsc := flattenSingleLine(c.Text)
		if origEsc == "" {
			continue
		}
		transText := strings.TrimSpace(translations[c.Index])
		transEsc := flattenSingleLine(transText)

		origFit := fitSingleLineTags(origEsc, origSize) + origEsc
		transFit := fitSingleLineTags(transEsc, transSize) + transEsc

		// 还没翻到的句段：先显示原文兜底（下层），避免屏幕空白
		if transEsc == "" {
			if c.SkipTranslate {
				fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Orig,,0,0,0,,%s%s\n", c.Layer, start, end, c.PrefixTags, origFit)
			} else {
				fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Orig,,0,0,0,,%s%s\n", c.Layer, start, end, c.PrefixTags, origFit)
			}
			continue
		}

		if !bilingual {
			fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Trans,,0,0,0,,%s%s\n", c.Layer, start, end, c.PrefixTags, transFit)
			continue
		}

		// 若该行带特殊定位标签（如顶部注释 {\an8} 或固定坐标 {\pos(...)}），合并为单条防止两行重叠
		if c.PrefixTags != "" {
			if layout == LayoutTransTop {
				fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Trans,,0,0,0,,%s%s\\N%s\n", c.Layer, start, end, c.PrefixTags, transFit, origEsc)
			} else {
				fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Trans,,0,0,0,,%s%s\\N%s\n", c.Layer, start, end, c.PrefixTags, origEsc, transFit)
			}
			continue
		}

		// 正常底部双语：始终先输出下层(MarginV=10, 72px)，再输出上层(MarginV=78, 48px)
		if layout == LayoutTransTop {
			// 原文在下(72px)，译文在上(48px)
			fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Orig,,0,0,0,,%s\n", c.Layer, start, end, origFit)
			fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Trans,,0,0,0,,%s\n", c.Layer, start, end, transFit)
		} else {
			// 译文在下(72px)，原文在上(48px)
			fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Trans,,0,0,0,,%s\n", c.Layer, start, end, transFit)
			fmt.Fprintf(&b, "Dialogue: %d,%s,%s,Orig,,0,0,0,,%s\n", c.Layer, start, end, origFit)
		}
	}
	return b.String()
}

// renderPreserveASS 保留原复杂 ASS 的全部 [Script Info]/[V4+ Styles] 与特效标签，仅替换正文。
func renderPreserveASS(doc *Document, translations map[int]string, opt RenderOptions) string {
	var b strings.Builder
	b.WriteString(doc.RawHeader)
	b.WriteString("\n\n[Events]\n")
	b.WriteString("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")

	bilingual := opt.BilingualMode != ModeTargetOnly
	layout := opt.LayoutOrder
	for _, c := range doc.Cues {
		start := FormatASSTime(c.StartSec)
		end := FormatASSTime(c.EndSec)
		style := c.Style
		if style == "" {
			style = "Default"
		}
		if c.SkipTranslate {
			fmt.Fprintf(&b, "Dialogue: %d,%s,%s,%s,%s,%d,%d,%d,%s,%s\n",
				c.Layer, start, end, style, c.Name, c.MarginL, c.MarginR, c.MarginV, c.Effect, c.RawText)
			continue
		}
		trans := strings.TrimSpace(translations[c.Index])
		if trans == "" {
			fmt.Fprintf(&b, "Dialogue: %d,%s,%s,%s,%s,%d,%d,%d,%s,%s\n",
				c.Layer, start, end, style, c.Name, c.MarginL, c.MarginR, c.MarginV, c.Effect, c.RawText)
			continue
		}
		// 保留原行头部的全部花括号特效标签，单行化原文和译文
		leadTags := leadingOverrideTags(c.RawText)
		transEsc := flattenSingleLine(trans)
		origEsc := flattenSingleLine(c.Text)
		var textOut string
		if !bilingual {
			textOut = leadTags + transEsc
		} else if layout == LayoutTransTop {
			textOut = leadTags + transEsc + `\N` + origEsc
		} else {
			textOut = leadTags + origEsc + `\N` + transEsc
		}
		fmt.Fprintf(&b, "Dialogue: %d,%s,%s,%s,%s,%d,%d,%d,%s,%s\n",
			c.Layer, start, end, style, c.Name, c.MarginL, c.MarginR, c.MarginV, c.Effect, textOut)
	}
	return b.String()
}

// RenderSRT 导出标准 SRT 文本（支持双语排布顺序）。
func RenderSRT(doc *Document, translations map[int]string, bilingual bool, layoutOrder string) string {
	if doc == nil {
		return ""
	}
	var b strings.Builder
	seq := 0
	for _, c := range doc.Cues {
		if c.Text == "" {
			continue
		}
		seq++
		orig := flattenSingleLine(c.Text)
		trans := flattenSingleLine(translations[c.Index])
		fmt.Fprintf(&b, "%d\n%s --> %s\n", seq, FormatSRTTime(c.StartSec), FormatSRTTime(c.EndSec))
		switch {
		case trans == "":
			b.WriteString(orig)
		case !bilingual:
			b.WriteString(trans)
		case layoutOrder != LayoutTransBottom:
			b.WriteString(trans + "\n" + orig)
		default:
			b.WriteString(orig + "\n" + trans)
		}
		b.WriteString("\n\n")
	}
	return b.String()
}

// FormatASSTime 秒 -> H:MM:SS.cs。
func FormatASSTime(sec float64) string {
	if sec < 0 {
		sec = 0
	}
	totalCS := int(sec*100 + 0.5)
	cs := totalCS % 100
	totalS := totalCS / 100
	s := totalS % 60
	totalM := totalS / 60
	m := totalM % 60
	h := totalM / 60
	return fmt.Sprintf("%d:%02d:%02d.%02d", h, m, s, cs)
}

// FormatSRTTime 秒 -> HH:MM:SS,mmm。
func FormatSRTTime(sec float64) string {
	if sec < 0 {
		sec = 0
	}
	totalMS := int(sec*1000 + 0.5)
	ms := totalMS % 1000
	totalS := totalMS / 1000
	s := totalS % 60
	totalM := totalS / 60
	m := totalM % 60
	h := totalM / 60
	return fmt.Sprintf("%02d:%02d:%02d,%03d", h, m, s, ms)
}

func escapeASSText(s string) string {
	s = strings.TrimSpace(s)
	if s == "" {
		return ""
	}
	s = strings.ReplaceAll(s, "\r\n", "\n")
	s = strings.ReplaceAll(s, "\r", "\n")
	s = strings.ReplaceAll(s, "\n", `\N`)
	return s
}

// flattenSingleLine 将多行字幕合并为单行文本（去掉原字幕和译文中的 \n / \N 硬换行）。
// 中文/日文/韩文断行无缝拼接（句末标点后或双人对话 "-" 保留适当间隔），英文/拉丁文以单空格拼接。
func flattenSingleLine(s string) string {
	s = strings.TrimSpace(s)
	if s == "" {
		return ""
	}
	s = strings.ReplaceAll(s, "\r\n", "\n")
	s = strings.ReplaceAll(s, "\r", "\n")
	s = strings.ReplaceAll(s, `\N`, "\n")
	s = strings.ReplaceAll(s, `\n`, "\n")
	rawLines := strings.Split(s, "\n")
	lines := make([]string, 0, len(rawLines))
	for _, ln := range rawLines {
		ln = strings.TrimSpace(ln)
		if ln != "" {
			lines = append(lines, ln)
		}
	}
	if len(lines) == 0 {
		return ""
	}
	var b strings.Builder
	b.WriteString(lines[0])
	for i := 1; i < len(lines); i++ {
		prev := lines[i-1]
		cur := lines[i]
		if strings.HasPrefix(cur, "-") || strings.HasPrefix(cur, "—") {
			b.WriteString("  ")
			b.WriteString(cur)
			continue
		}
		prevRune := lastRune(prev)
		curRune := firstRune(cur)
		if isCJKOrPunct(prevRune) && isCJKOrPunct(curRune) {
			b.WriteString(cur)
		} else {
			b.WriteByte(' ')
			b.WriteString(cur)
		}
	}
	return strings.TrimSpace(b.String())
}

const (
	assSafeLineWidthPx = 1720.0 // PlayResX(1920) - MarginL(48) - MarginR(48) = 1824，留出余量防边缘裁切
)

// fitSingleLineTags 在 WrapStyle: 2（禁止自动折行）下为超宽单行字幕动态缩窄字号/横向比例，
// 确保无论原文或译文多长都严格只占 1 行且不超出画面左右边界。
func fitSingleLineTags(text string, baseFontSize int) string {
	if text == "" || baseFontSize <= 0 {
		return ""
	}
	estWidth := estimateASSLineWidthPx(text, baseFontSize)
	if estWidth <= assSafeLineWidthPx {
		return ""
	}
	ratio := assSafeLineWidthPx / estWidth
	minFS := 28
	if baseFontSize >= 64 {
		minFS = 34
	}
	targetFS := int(float64(baseFontSize)*ratio + 0.5)
	if targetFS < minFS {
		targetFS = minFS
	}
	if targetFS >= baseFontSize {
		targetFS = baseFontSize - 1
	}
	// 若字号降到 minFS 仍超出安全宽度，再辅以适度横向压缩
	actualRatio := float64(targetFS) / float64(baseFontSize)
	remWidth := estWidth * actualRatio
	if remWidth > assSafeLineWidthPx {
		fscx := int(assSafeLineWidthPx/remWidth*100.0 + 0.5)
		if fscx < 60 {
			fscx = 60
		}
		if fscx < 98 {
			return fmt.Sprintf(`{\fs%d\fscx%d}`, targetFS, fscx)
		}
	}
	return fmt.Sprintf(`{\fs%d}`, targetFS)
}

// estimateASSLineWidthPx 估算在 1920x1080 Bold 字体下单行文本的大致像素宽度。
func estimateASSLineWidthPx(text string, fontSize int) float64 {
	if text == "" || fontSize <= 0 {
		return 0
	}
	var units float64
	for _, r := range text {
		switch {
		case unicode.In(r, unicode.Han, unicode.Hiragana, unicode.Katakana, unicode.Hangul):
			units += 1.02
		case isCJKOrPunct(r):
			units += 1.00
		case r == 'W' || r == 'M' || r == 'w' || r == 'm' || r == '@' || r == '%':
			units += 0.78
		case r == ' ' || r == 'i' || r == 'l' || r == 'I' || r == 'j' || r == 't' || r == 'f' || r == 'r' ||
			r == '.' || r == ',' || r == ':' || r == ';' || r == '!' || r == '\'' || r == '"':
			units += 0.34
		case r >= 'A' && r <= 'Z':
			units += 0.64
		default:
			units += 0.54
		}
	}
	return units * float64(fontSize)
}

func firstRune(s string) rune {
	for _, r := range s {
		return r
	}
	return 0
}

func lastRune(s string) rune {
	var last rune
	for _, r := range s {
		last = r
	}
	return last
}

func isCJKOrPunct(r rune) bool {
	if r == 0 {
		return false
	}
	if unicode.In(r, unicode.Han, unicode.Hiragana, unicode.Katakana, unicode.Hangul) {
		return true
	}
	switch r {
	case '，', '。', '！', '？', '、', '；', '：', '…', '—', '“', '”', '‘', '’', '（', '）', '《', '》', '【', '】', '「', '」', '『', '』':
		return true
	}
	return false
}

func leadingOverrideTags(raw string) string {
	s := strings.TrimLeftFunc(raw, unicode.IsSpace)
	var b strings.Builder
	for strings.HasPrefix(s, "{") {
		end := strings.IndexByte(s, '}')
		if end < 0 {
			break
		}
		b.WriteString(s[:end+1])
		s = s[end+1:]
	}
	return b.String()
}

func sanitizeASSHeaderValue(s string) string {
	s = strings.ReplaceAll(s, "\r", " ")
	s = strings.ReplaceAll(s, "\n", " ")
	return strings.TrimSpace(s)
}

var reInvalidWinFileChars = regexp.MustCompile(`[<>:"/\\|?*\x00-\x1f]+`)

// EmbySubtitleFilename 按 Emby & LinSubSkills 规范生成导出字幕文件名：
//
//	{视频基名/发布名}.{语言后缀}.{format}
//
// 严格约束：语言后缀永远在最末尾，不拼接 .ai / v2 / 日期，确保放入 Emby 目录可直接匹配挂载。
func EmbySubtitleFilename(mediaName, targetLang, srcLang string, bilingual bool, format string) string {
	ext := strings.ToLower(strings.TrimSpace(format))
	if ext != "srt" {
		ext = "ass"
	}
	base := strings.TrimSpace(mediaName)
	if base != "" {
		base = filepath.Base(base)
		// 剥除常见视频或字幕扩展名
		lowerExt := strings.ToLower(filepath.Ext(base))
		switch lowerExt {
		case ".mkv", ".mp4", ".avi", ".mov", ".m4v", ".ts", ".m2ts", ".webm", ".wmv", ".flv", ".strm", ".iso", ".ass", ".srt", ".vtt":
			base = strings.TrimSuffix(base, filepath.Ext(base))
		}
	}
	base = strings.TrimSpace(reInvalidWinFileChars.ReplaceAllString(base, "_"))
	base = strings.Trim(base, ". ")
	if base == "" {
		base = "subtitle"
	}

	langSuffix := embyLangSuffix(targetLang, srcLang, bilingual)
	return fmt.Sprintf("%s.%s.%s", base, langSuffix, ext)
}

func embyLangSuffix(targetLang, srcLang string, bilingual bool) string {
	tgt := mapLangCode(targetLang)
	if !bilingual {
		return tgt
	}
	src := mapLangCode(srcLang)
	if src == "" || src == tgt {
		return tgt
	}
	return tgt + "_" + src
}

func mapLangCode(lang string) string {
	switch strings.ToLower(strings.TrimSpace(lang)) {
	case "zh-cn", "zh_cn", "zh-hans", "chs", "sc", "zh", "chi", "zho":
		return "chs"
	case "zh-tw", "zh_tw", "zh-hk", "zh-hant", "cht", "tc":
		return "cht"
	case "en", "en-us", "en-gb", "eng", "english":
		return "eng"
	case "ja", "jp", "jpn", "japanese":
		return "jpn"
	case "ko", "kr", "kor", "korean":
		return "kor"
	case "fr", "fra", "fre", "french":
		return "fre"
	case "de", "deu", "ger", "german":
		return "ger"
	case "es", "spa", "spanish":
		return "spa"
	case "ru", "rus", "russian":
		return "rus"
	default:
		return ""
	}
}
