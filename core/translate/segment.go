package translate

import (
	"strings"
	"unicode"
)

const (
	// splitMinPartSec 拆分后每条子字幕最短展示时长（参考 Netflix 20 帧 ≈ 0.83s，取 0.90s 防闪屏）。
	splitMinPartSec = 0.90
	// splitShortCueMaxSec “短轴”判定上限（<= 2.20s 直接合并成单行，不拆轴）。
	splitShortCueMaxSec = 2.20
	// splitShortTextEquiv “字数少”判定上限（<= 46 等效字符，单行可直接放下，无需拆轴）。
	splitShortTextEquiv = 46.0
	// splitLongSingleEquiv 单句超长触发断句阈值（~58 英文字符或 ~29 汉字）。
	splitLongSingleEquiv = 58.0
)

// SplitLongCues 对非复杂 ASS 的普通字幕做断句预处理：
//   - 只要满足「短轴（<= 2.20s）或 字数少（<= 46 等效字符）」之一，就直接保留单条交由渲染阶段合并成单行；
//   - 仅当「长轴（> 2.20s）且 字数多（> 46 等效字符）」且拆分后每段均 >= 1.00s 时，按字符权重比例拆分时间轴。
func SplitLongCues(doc *Document) {
	if doc == nil || len(doc.Cues) == 0 || doc.HasComplexASS {
		return
	}
	out := make([]Cue, 0, len(doc.Cues))
	changed := false
	for _, c := range doc.Cues {
		parts := splitCueIfNeeded(c)
		if len(parts) > 1 {
			changed = true
		}
		out = append(out, parts...)
	}
	if !changed {
		return
	}
	for i := range out {
		out[i].Index = i + 1
	}
	doc.Cues = out
}

func splitCueIfNeeded(c Cue) []Cue {
	if c.SkipTranslate || c.PrefixTags != "" {
		return []Cue{c}
	}
	dur := c.EndSec - c.StartSec
	// “短轴”不拆：<= 2.20s 直接合并成单行，避免连珠炮/抢话拆出闪屏
	if dur <= splitShortCueMaxSec {
		return []Cue{c}
	}

	rawLines := splitCleanLines(c.Text)
	if len(rawLines) == 0 {
		return []Cue{c}
	}

	if len(rawLines) >= 2 {
		turns := mergeBrokenLines(rawLines)
		merged := flattenSingleLine(strings.Join(turns, "\n"))
		mergedEquiv := textEquivLen(merged)

		if len(turns) >= 2 {
			// “字数少”不拆：单行本来就放得下，直接合并成单行（零音画延迟风险）
			if mergedEquiv <= splitShortTextEquiv {
				return []Cue{c}
			}
			// 超过 3 段时优先合并较短的相邻段，避免碎片化
			for len(turns) > 3 {
				turns = mergeShortestPair(turns)
			}
			if cues, ok := distributeCueByParts(c, turns); ok {
				return cues
			}
			// 若 3 段中某段过短，尝试只拆成 2 段
			if len(turns) == 3 {
				two := mergeShortestPair(turns)
				if cues, ok := distributeCueByParts(c, two); ok {
					return cues
				}
			}
			return []Cue{c}
		}

		// 所有行实际属于同一句话（无句末断句也无换人），仅在真的过长时按长句切分
		if mergedEquiv > splitLongSingleEquiv {
			if parts := splitLongSentence(merged); len(parts) >= 2 {
				if cues, ok := distributeCueByParts(c, parts); ok {
					return cues
				}
			}
		}
		return []Cue{c}
	}

	// 单行超长句
	single := flattenSingleLine(rawLines[0])
	if textEquivLen(single) > splitLongSingleEquiv {
		if parts := splitLongSentence(single); len(parts) >= 2 {
			if cues, ok := distributeCueByParts(c, parts); ok {
				return cues
			}
		}
	}
	return []Cue{c}
}

func splitCleanLines(s string) []string {
	s = strings.ReplaceAll(s, "\r\n", "\n")
	s = strings.ReplaceAll(s, "\r", "\n")
	s = strings.ReplaceAll(s, `\N`, "\n")
	s = strings.ReplaceAll(s, `\n`, "\n")
	raw := strings.Split(s, "\n")
	out := make([]string, 0, len(raw))
	for _, ln := range raw {
		ln = strings.TrimSpace(ln)
		if ln != "" {
			out = append(out, ln)
		}
	}
	return out
}

// mergeBrokenLines 把同一句话被排版硬折成的两行合并，保留真正的说话人切换与句末断行。
func mergeBrokenLines(lines []string) []string {
	if len(lines) <= 1 {
		return lines
	}
	out := []string{lines[0]}
	for i := 1; i < len(lines); i++ {
		prev := out[len(out)-1]
		cur := lines[i]
		if shouldMergeWithPrevLine(prev, cur) {
			cleanCur := strings.TrimSpace(strings.TrimPrefix(strings.TrimPrefix(cur, "-"), "—"))
			out[len(out)-1] = joinTwoTextParts(prev, cleanCur)
		} else {
			out = append(out, cur)
		}
	}
	return out
}

func shouldMergeWithPrevLine(prev, cur string) bool {
	if endsWithTerminalPunct(prev) {
		return false
	}
	// 行首带 "-" 时，只有后面紧跟小写字母（如 "dropping\n- the nipper back?"）才判定为误加连字符的同一句
	if strings.HasPrefix(cur, "-") || strings.HasPrefix(cur, "—") {
		rest := strings.TrimSpace(strings.TrimPrefix(strings.TrimPrefix(cur, "-"), "—"))
		r := firstRune(rest)
		return unicode.IsLower(r)
	}
	return true
}

func endsWithTerminalPunct(s string) bool {
	r := lastRune(strings.TrimSpace(s))
	switch r {
	case '.', '!', '?', ';', '。', '！', '？', '；', '…':
		return true
	}
	return false
}

func joinTwoTextParts(a, b string) string {
	if a == "" {
		return b
	}
	if b == "" {
		return a
	}
	if isCJKOrPunct(lastRune(a)) && isCJKOrPunct(firstRune(b)) {
		return a + b
	}
	return a + " " + b
}

func mergeShortestPair(parts []string) []string {
	if len(parts) <= 1 {
		return parts
	}
	bestIdx := 0
	bestScore := textEquivLen(parts[0]) + textEquivLen(parts[1])
	for i := 1; i < len(parts)-1; i++ {
		sc := textEquivLen(parts[i]) + textEquivLen(parts[i+1])
		if sc < bestScore {
			bestScore = sc
			bestIdx = i
		}
	}
	merged := joinTwoTextParts(parts[bestIdx], parts[bestIdx+1])
	out := make([]string, 0, len(parts)-1)
	out = append(out, parts[:bestIdx]...)
	out = append(out, merged)
	out = append(out, parts[bestIdx+2:]...)
	return out
}

func distributeCueByParts(orig Cue, parts []string) ([]Cue, bool) {
	if len(parts) < 2 {
		return nil, false
	}
	dur := orig.EndSec - orig.StartSec
	weights := make([]float64, len(parts))
	totalW := 0.0
	for i, p := range parts {
		w := textEquivLen(p)
		if w < 1 {
			w = 1
		}
		weights[i] = w
		totalW += w
	}
	if totalW <= 0 {
		return nil, false
	}
	for _, w := range weights {
		if dur*(w/totalW) < splitMinPartSec {
			return nil, false
		}
	}
	out := make([]Cue, 0, len(parts))
	cur := orig.StartSec
	for i, p := range parts {
		end := orig.EndSec
		if i < len(parts)-1 {
			end = cur + dur*(weights[i]/totalW)
		}
		c := orig
		c.StartSec = cur
		c.EndSec = end
		c.Text = strings.TrimSpace(p)
		c.RawText = c.Text
		out = append(out, c)
		cur = end
	}
	return out, true
}

// splitLongSentence 在中点附近寻找最自然的断句点（句末标点 > 逗号/分号 > 从句连词）。
func splitLongSentence(s string) []string {
	s = strings.TrimSpace(s)
	total := textEquivLen(s)
	if total <= splitLongSingleEquiv {
		return nil
	}
	cut := findBestSplitIndex(s)
	if cut <= 0 || cut >= len(s) {
		return nil
	}
	left := strings.TrimSpace(s[:cut])
	right := strings.TrimSpace(s[cut:])
	if textEquivLen(left) < 14 || textEquivLen(right) < 14 {
		return nil
	}
	res := []string{left, right}
	// 若依然超长（例如 > 116 等效字符），允许对仍超长的一半再拆一次（最多 3 段）
	if textEquivLen(right) > splitLongSingleEquiv*1.3 {
		if c2 := findBestSplitIndex(right); c2 > 0 && c2 < len(right) {
			r1 := strings.TrimSpace(right[:c2])
			r2 := strings.TrimSpace(right[c2:])
			if textEquivLen(r1) >= 14 && textEquivLen(r2) >= 14 {
				res = []string{left, r1, r2}
			}
		}
	}
	return res
}

func findBestSplitIndex(s string) int {
	total := textEquivLen(s)
	target := total * 0.5

	type candidate struct {
		idx   int
		tier  int // 1=句末标点, 2=逗号/分号/破折号, 3=英语连词
		score float64
	}
	best := candidate{tier: 99, score: 1e9}

	curEquiv := 0.0
	for i, r := range s {
		w := runeEquivWidth(r)
		curEquiv += w
		// 仅在中段 [28%, 72%] 范围内找切点，避免切出极短碎片
		if curEquiv < total*0.28 || curEquiv > total*0.72 {
			continue
		}
		dist := curEquiv - target
		if dist < 0 {
			dist = -dist
		}
		tier := 0
		switch r {
		case '.', '!', '?', ';', '。', '！', '？', '；', '…':
			tier = 1
		case ',', '，', '、', ':', '：', '—':
			tier = 2
		}
		if tier > 0 {
			cutIdx := i + len(string(r))
			if tier < best.tier || (tier == best.tier && dist < best.score) {
				best = candidate{idx: cutIdx, tier: tier, score: dist}
			}
		}
	}
	if best.tier <= 2 {
		return best.idx
	}

	// Tier 3：常见英语从句/并列连词前切分
	lower := strings.ToLower(s)
	conjunctions := []string{" and ", " but ", " because ", " so ", " when ", " while ", " which ", " that ", " though "}
	for _, kw := range conjunctions {
		offset := 0
		for {
			pos := strings.Index(lower[offset:], kw)
			if pos < 0 {
				break
			}
			absIdx := offset + pos
			leftEquiv := textEquivLen(s[:absIdx])
			if leftEquiv >= total*0.30 && leftEquiv <= total*0.70 {
				dist := leftEquiv - target
				if dist < 0 {
					dist = -dist
				}
				if 3 < best.tier || (best.tier == 3 && dist < best.score) {
					best = candidate{idx: absIdx, tier: 3, score: dist}
				}
			}
			offset = absIdx + len(kw)
		}
	}
	if best.tier <= 3 {
		return best.idx
	}
	return -1
}

func textEquivLen(s string) float64 {
	var total float64
	for _, r := range s {
		total += runeEquivWidth(r)
	}
	return total
}

func runeEquivWidth(r rune) float64 {
	if unicode.In(r, unicode.Han, unicode.Hiragana, unicode.Katakana, unicode.Hangul) || isCJKOrPunct(r) {
		return 2.0
	}
	return 1.0
}
