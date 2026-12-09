package transcribe

// 禁用 VAD 的固定时间窗口切片、绝对时间锚定与重叠区去重合并算法（见 docs/AI-ASR-SPEC.md §4）。

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"unicode"

	"linplayer/core/paths"
)

const (
	// DefaultWindowStrideSec 固定滑动窗口步长（秒），不经任何 VAD 重组时间轴。
	DefaultWindowStrideSec = 30.0
	// DefaultWindowOverlapSec 相邻窗口重叠缓冲区（秒），防止跨边界断句被截断。
	DefaultWindowOverlapSec = 1.5
	// MaxCueDurationSec 单条字幕最大时长上限，防止静音段产生幻觉长句。
	MaxCueDurationSec = 12.0
	// SenseVoiceMaxCueSec SenseVoice token 级标点切分时单行最长持续秒数。
	SenseVoiceMaxCueSec = 6.0
)

// Cue 单条听写产出的绝对时间轴字幕。
type Cue struct {
	Start float64 `json:"start"` // 媒体绝对起始秒数
	End   float64 `json:"end"`   // 媒体绝对结束秒数
	Text  string  `json:"text"`  // 单行清洗后的原文文本
}

// SliceOptions 单窗口听写参数。
type SliceOptions struct {
	URL             string
	Headers         map[string]string
	StartSec        float64
	DurationSec     float64
	Lang            string
	Model           Model
	Backend         Backend
	GPURenderActive bool
	EngineBin       string
	FFmpeg          string
	PreExtractedWav string // 可选：外部已提取好的 16kHz 单声道 WAV 路径（如 MKV 缓存拼接流），跳过 ExtractAudioSlice
}

// BuildWindow 计算第 idx 个固定滑动窗口覆盖的媒体绝对时间区间 [winStart, winEnd]。
//
// 公式（SPEC §4.1）：
//   - idx == 0: T_start = max(0, anchorPos), T_end = T_start + stride
//   - idx >  0: T_start = max(0, anchorPos + idx*stride - overlap), T_end = T_start + stride + overlap
func BuildWindow(anchorPos float64, idx int, stride, overlap float64) (float64, float64) {
	if stride <= 0 {
		stride = DefaultWindowStrideSec
	}
	if overlap < 0 {
		overlap = 0
	}
	if anchorPos < 0 {
		anchorPos = 0
	}
	if idx <= 0 {
		return anchorPos, anchorPos + stride
	}
	tStart := anchorPos + float64(idx)*stride - overlap
	if tStart < 0 {
		tStart = 0
	}
	tEnd := tStart + stride + overlap
	return tStart, tEnd
}

// ExtractAudioSlice 从媒体地址抽取 [startSec, startSec+durSec] 的 16kHz 单声道 WAV。
func ExtractAudioSlice(ctx context.Context, ffmpeg, url string, headers map[string]string, startSec, durSec float64, outWav string) error {
	args := []string{"-y", "-loglevel", "error"}
	if len(headers) > 0 && strings.HasPrefix(strings.ToLower(url), "http") {
		blk, err := headerBlock(headers)
		if err != nil {
			return err
		}
		args = append(args, "-headers", blk)
	}
	if startSec > 0 {
		args = append(args, "-ss", strconv.FormatFloat(startSec, 'f', 3, 64))
	}
	if durSec > 0 {
		args = append(args, "-t", strconv.FormatFloat(durSec, 'f', 3, 64))
	}
	args = append(args, "-i", url, "-vn", "-ar", "16000", "-ac", "1", "-f", "wav", outWav)

	cmd := exec.CommandContext(ctx, ffmpeg, args...)
	hideWindow(cmd)
	stderr, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("ffmpeg 抽取音频切片失败: %v: %s", err, tail(string(stderr)))
	}
	if st, err := os.Stat(outWav); err != nil || st.Size() < 1024 {
		return fmt.Errorf("音频切片为空（当前区间无可用音频）")
	}
	return nil
}

// TranscribeSlice 对单个固定时间窗口执行本地 ASR（禁用 VAD），返回已锚定到媒体绝对时间的 Cue 列表。
func TranscribeSlice(ctx context.Context, opt SliceOptions) ([]Cue, Backend, error) {
	if strings.TrimSpace(opt.URL) == "" {
		return nil, BackendCPU, fmt.Errorf("缺少媒体地址")
	}
	m, err := ModelOf(string(opt.Model))
	if err != nil {
		return nil, BackendCPU, err
	}
	if !Downloaded(m) {
		return nil, BackendCPU, fmt.Errorf("模型 %s 尚未下载（%s）", m.DisplayName(), m.SizeLabel())
	}
	deps := ResolveDepsFor(m.Engine(), opt.Backend, opt.GPURenderActive, opt.EngineBin, opt.FFmpeg)
	if err := depsErrorFor(m.Engine(), opt.Backend, deps); err != nil {
		return nil, deps.ResolvedBackend, err
	}

	root := filepath.Join(paths.TempDir(), "transcribe")
	if err := os.MkdirAll(root, 0o755); err != nil {
		return nil, deps.ResolvedBackend, fmt.Errorf("建临时目录失败: %w", err)
	}
	dir, err := os.MkdirTemp(root, "slice-")
	if err != nil {
		return nil, deps.ResolvedBackend, fmt.Errorf("建临时目录失败: %w", err)
	}
	defer os.RemoveAll(dir)

	stem := filepath.Join(dir, "seg")
	wav := strings.TrimSpace(opt.PreExtractedWav)
	if wav == "" {
		wav = stem + ".wav"
		if err := ExtractAudioSlice(ctx, deps.FFmpeg, opt.URL, opt.Headers, opt.StartSec, opt.DurationSec, wav); err != nil {
			return nil, deps.ResolvedBackend, err
		}
	}

	var relCues []Cue
	if m.Engine() == EngineSherpaOnnx {
		relCues, err = runSenseVoice(ctx, deps.Sherpa, ModelFile(m), ModelTokensFile(m), opt.Lang, wav)
	} else {
		if err = runWhisper(ctx, deps.Whisper, ModelFile(m), opt.Lang, wav, stem, nil); err == nil {
			var raw []byte
			raw, err = os.ReadFile(stem + ".srt")
			if err != nil {
				err = fmt.Errorf("whisper 未产出字幕文件: %w", err)
			} else {
				relCues = ParseSRTCues(string(raw))
			}
		}
	}
	if err != nil {
		return nil, deps.ResolvedBackend, err
	}

	anchored := AnchorCues(relCues, opt.StartSec, opt.DurationSec)
	return anchored, deps.ResolvedBackend, nil
}

// AnchorCues 将窗口内相对时间换算回原片绝对时间，并限制单条 cue 最大时长防止幻觉长句。
func AnchorCues(rel []Cue, windowStart, windowDur float64) []Cue {
	out := make([]Cue, 0, len(rel))
	for _, c := range rel {
		txt := normalizeCueText(c.Text)
		if txt == "" {
			continue
		}
		s := c.Start
		e := c.End
		if s < 0 {
			s = 0
		}
		if windowDur > 0 && s >= windowDur {
			continue
		}
		if e <= s {
			e = s + 1.2
		}
		if e-s > MaxCueDurationSec {
			e = s + MaxCueDurationSec
		}
		if windowDur > 0 && e > windowDur+0.5 {
			e = windowDur
		}
		out = append(out, Cue{
			Start: windowStart + s,
			End:   windowStart + e,
			Text:  txt,
		})
	}
	return out
}

// MergeWindowCues 将新窗口的绝对时间 Cue 与已有队列按重叠区 [overlapStart, overlapEnd] 去重合并。
//
// 规则（SPEC §4.3）：
//   - 若已有末尾 cue 与新窗口头部 cue 落在重叠区附近，且时间中心距 <= 1.2s、
//     文本归一化相似度 >= 0.6（或存在明显前缀/后缀重叠），保留信息更完整的一条；
//   - 合并后按 Start 升序排列并消除时间倒挂。
func MergeWindowCues(existing, incoming []Cue, overlapStart, overlapEnd float64) []Cue {
	if len(incoming) == 0 {
		return append([]Cue(nil), existing...)
	}
	res := append([]Cue(nil), existing...)
	for _, inc := range incoming {
		txt := normalizeCueText(inc.Text)
		if txt == "" {
			continue
		}
		inc.Text = txt
		matchedIdx := -1
		// 仅检查可能落在重叠区附近的已有条目
		for i := len(res) - 1; i >= 0; i-- {
			ex := res[i]
			if ex.End < overlapStart-2.0 && inc.Start > overlapEnd+2.0 {
				break
			}
			if isOverlapDuplicate(ex, inc) {
				matchedIdx = i
				break
			}
		}
		if matchedIdx >= 0 {
			// 保留覆盖更完整（文本更长）的一条，时间取并集并钳制上限
			ex := res[matchedIdx]
			bestText := ex.Text
			if len([]rune(inc.Text)) > len([]rune(ex.Text)) {
				bestText = inc.Text
			}
			s := math.Min(ex.Start, inc.Start)
			e := math.Max(ex.End, inc.End)
			if e-s > MaxCueDurationSec {
				e = s + MaxCueDurationSec
			}
			res[matchedIdx] = Cue{Start: s, End: e, Text: bestText}
		} else {
			res = append(res, inc)
		}
	}

	sort.SliceStable(res, func(i, j int) bool {
		if res[i].Start == res[j].Start {
			return res[i].End < res[j].End
		}
		return res[i].Start < res[j].Start
	})
	// 防止相邻两句出现轻微时间重叠
	for i := 1; i < len(res); i++ {
		if res[i-1].End > res[i].Start {
			res[i-1].End = res[i].Start
		}
	}
	return res
}

func isOverlapDuplicate(a, b Cue) bool {
	centerA := (a.Start + a.End) / 2
	centerB := (b.Start + b.End) / 2
	if math.Abs(centerA-centerB) > 1.2 {
		// 若时间有实质交集且文本存在包含关系也视为跨边界截断
		inter := math.Min(a.End, b.End) - math.Max(a.Start, b.Start)
		if inter <= 0.15 {
			return false
		}
	}
	na := normForSim(a.Text)
	nb := normForSim(b.Text)
	if na == "" || nb == "" {
		return false
	}
	if na == nb {
		return true
	}
	// 前缀/后缀重叠（跨边界截断常见）
	ra, rb := []rune(na), []rune(nb)
	minLen := len(ra)
	if len(rb) < minLen {
		minLen = len(rb)
	}
	if minLen >= 3 && (strings.Contains(na, nb) || strings.Contains(nb, na)) {
		return true
	}
	return normalizedSimilarity(ra, rb) >= 0.6
}

func normForSim(s string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(strings.TrimSpace(s)) {
		if unicode.IsSpace(r) || unicode.IsPunct(r) || unicode.IsSymbol(r) {
			continue
		}
		b.WriteRune(r)
	}
	return b.String()
}

func normalizedSimilarity(a, b []rune) float64 {
	if len(a) == 0 && len(b) == 0 {
		return 1
	}
	maxLen := len(a)
	if len(b) > maxLen {
		maxLen = len(b)
	}
	if maxLen == 0 {
		return 1
	}
	d := levenshtein(a, b)
	return 1.0 - float64(d)/float64(maxLen)
}

func levenshtein(a, b []rune) int {
	if len(a) == 0 {
		return len(b)
	}
	if len(b) == 0 {
		return len(a)
	}
	prev := make([]int, len(b)+1)
	curr := make([]int, len(b)+1)
	for j := range prev {
		prev[j] = j
	}
	for i := 1; i <= len(a); i++ {
		curr[0] = i
		for j := 1; j <= len(b); j++ {
			cost := 1
			if a[i-1] == b[j-1] {
				cost = 0
			}
			del := prev[j] + 1
			ins := curr[j-1] + 1
			sub := prev[j-1] + cost
			m := del
			if ins < m {
				m = ins
			}
			if sub < m {
				m = sub
			}
			curr[j] = m
		}
		prev, curr = curr, prev
	}
	return prev[len(b)]
}

func normalizeCueText(s string) string {
	s = strings.ReplaceAll(s, "\r\n", " ")
	s = strings.ReplaceAll(s, "\n", " ")
	s = strings.ReplaceAll(s, "\r", " ")
	fields := strings.Fields(strings.TrimSpace(s))
	return strings.Join(fields, " ")
}

// ParseSRTCues 解析 whisper-cli 产出的 SRT 文本为 Cue 列表。
func ParseSRTCues(raw string) []Cue {
	raw = strings.TrimPrefix(raw, "\uFEFF")
	raw = strings.ReplaceAll(raw, "\r\n", "\n")
	raw = strings.ReplaceAll(raw, "\r", "\n")
	blocks := strings.Split(raw, "\n\n")
	var out []Cue
	for _, blk := range blocks {
		lines := strings.Split(strings.TrimSpace(blk), "\n")
		if len(lines) < 2 {
			continue
		}
		tsIdx := -1
		for i, ln := range lines {
			if strings.Contains(ln, "-->") {
				tsIdx = i
				break
			}
		}
		if tsIdx < 0 || tsIdx+1 >= len(lines) {
			continue
		}
		parts := strings.SplitN(lines[tsIdx], "-->", 2)
		s, ok1 := parseSRTTime(parts[0])
		e, ok2 := parseSRTTime(parts[1])
		if !ok1 || !ok2 {
			continue
		}
		txt := normalizeCueText(strings.Join(lines[tsIdx+1:], " "))
		if txt == "" {
			continue
		}
		out = append(out, Cue{Start: s, End: e, Text: txt})
	}
	return out
}

func parseSRTTime(s string) (float64, bool) {
	s = strings.TrimSpace(s)
	if idx := strings.IndexByte(s, ' '); idx > 0 {
		s = s[:idx]
	}
	s = strings.ReplaceAll(s, ",", ".")
	parts := strings.Split(s, ":")
	if len(parts) != 3 {
		return 0, false
	}
	h, err1 := strconv.ParseFloat(parts[0], 64)
	m, err2 := strconv.ParseFloat(parts[1], 64)
	sec, err3 := strconv.ParseFloat(parts[2], 64)
	if err1 != nil || err2 != nil || err3 != nil {
		return 0, false
	}
	return h*3600 + m*60 + sec, true
}

// runSenseVoice 调用 sherpa-onnx-offline 对单个 WAV 切片执行 SenseVoice-Small 识别（不使用 VAD）。
func runSenseVoice(ctx context.Context, bin, modelPath, tokensPath, lang, wav string) ([]Cue, error) {
	l := strings.ToLower(strings.TrimSpace(lang))
	switch l {
	case "ja", "ko", "en", "zh", "yue":
	default:
		l = "auto"
	}
	args := []string{
		"--sense-voice-model=" + modelPath,
		"--tokens=" + tokensPath,
		"--sense-voice-language=" + l,
		"--sense-voice-use-itn=true",
		"--num-threads=4",
		wav,
	}
	cmd := exec.CommandContext(ctx, bin, args...)
	cmd.Dir = filepath.Dir(bin)
	hideWindow(cmd)
	out, err := cmd.CombinedOutput()
	if err != nil {
		return nil, fmt.Errorf("sherpa-onnx 听写失败: %v: %s", err, tail(string(out)))
	}
	return ParseSenseVoiceOutput(out), nil
}

type sherpaJSONResult struct {
	Text       string    `json:"text"`
	Tokens     []string  `json:"tokens"`
	Timestamps []float64 `json:"timestamps"`
}

// ParseSenseVoiceOutput 解析 sherpa-onnx-offline 的 JSON 输出，并按标点与最大时长（<=6s）切分为标准字幕行。
func ParseSenseVoiceOutput(raw []byte) []Cue {
	// sherpa-onnx-offline 会在日志行之后输出一段 JSON 对象（含 text / tokens / timestamps）
	lines := bytes.Split(raw, []byte("\n"))
	var parsed *sherpaJSONResult
	for i := len(lines) - 1; i >= 0; i-- {
		ln := bytes.TrimSpace(lines[i])
		if len(ln) == 0 || ln[0] != '{' {
			continue
		}
		var r sherpaJSONResult
		if err := json.Unmarshal(ln, &r); err == nil && (strings.TrimSpace(r.Text) != "" || len(r.Tokens) > 0) {
			parsed = &r
			break
		}
	}
	if parsed == nil {
		return nil
	}

	// 若具备 token 级时间戳，按句末标点或 SenseVoiceMaxCueSec（6s）切分
	if len(parsed.Tokens) > 0 && len(parsed.Tokens) == len(parsed.Timestamps) {
		var cues []Cue
		var curText strings.Builder
		curStart := -1.0
		lastTs := 0.0
		flush := func(endTs float64) {
			t := normalizeCueText(curText.String())
			if t != "" && curStart >= 0 {
				if endTs <= curStart {
					endTs = curStart + 0.8
				}
				cues = append(cues, Cue{Start: curStart, End: endTs, Text: t})
			}
			curText.Reset()
			curStart = -1
		}
		for i, tok := range parsed.Tokens {
			ts := parsed.Timestamps[i]
			if curStart < 0 {
				curStart = ts
			} else if ts-lastTs >= 0.45 && (lastTs-curStart) >= 0.8 && curText.Len() > 0 {
				// 词间停顿 >= 0.45s（常对应换人开口或自然换气）直接切句
				flush(lastTs + 0.25)
				curStart = ts
			}
			curText.WriteString(tok)
			lastTs = ts
			trimmed := strings.TrimSpace(tok)
			isSentenceEnd := strings.HasSuffix(trimmed, "。") ||
				strings.HasSuffix(trimmed, "！") ||
				strings.HasSuffix(trimmed, "？") ||
				strings.HasSuffix(trimmed, ".") ||
				strings.HasSuffix(trimmed, "!") ||
				strings.HasSuffix(trimmed, "?")
			isClauseBreak := strings.HasSuffix(trimmed, "，") ||
				strings.HasSuffix(trimmed, ",") ||
				strings.HasSuffix(trimmed, "、") ||
				strings.HasSuffix(trimmed, "；") ||
				strings.HasSuffix(trimmed, ";")
			nextEnd := ts + 0.35
			if i+1 < len(parsed.Timestamps) && parsed.Timestamps[i+1] > ts {
				nextEnd = parsed.Timestamps[i+1]
			}
			eqLen := tokenEquivLen(curText.String())
			elapsed := ts - curStart
			isWordBound := i+1 >= len(parsed.Tokens) || strings.HasPrefix(parsed.Tokens[i+1], " ") || eqLen >= 58
			if isSentenceEnd ||
				elapsed >= SenseVoiceMaxCueSec ||
				(isClauseBreak && eqLen >= 40 && elapsed >= 0.9) ||
				(eqLen >= 52 && elapsed >= 0.9 && isWordBound) {
				flush(nextEnd)
			}
		}
		flush(lastTs + 0.5)
		if len(cues) > 0 {
			return cues
		}
	}

	txt := normalizeCueText(parsed.Text)
	if txt == "" {
		return nil
	}
	return []Cue{{Start: 0, End: SenseVoiceMaxCueSec, Text: txt}}
}

// FormatCuesSRT 将 Cue 列表格式化为标准 SRT 文本（用于纯原文导出或兼容老调用方）。
func FormatCuesSRT(cues []Cue) string {
	var b strings.Builder
	idx := 1
	for _, c := range cues {
		txt := normalizeCueText(c.Text)
		if txt == "" {
			continue
		}
		fmt.Fprintf(&b, "%d\n%s --> %s\n%s\n\n", idx, formatSRTClock(c.Start), formatSRTClock(c.End), txt)
		idx++
	}
	return b.String()
}

func formatSRTClock(sec float64) string {
	if sec < 0 {
		sec = 0
	}
	ms := int64(math.Round(sec * 1000))
	h := ms / 3600000
	ms %= 3600000
	m := ms / 60000
	ms %= 60000
	s := ms / 1000
	ms %= 1000
	return fmt.Sprintf("%02d:%02d:%02d,%03d", h, m, s, ms)
}

func tokenEquivLen(s string) int {
	n := 0
	for _, r := range strings.TrimSpace(s) {
		if unicode.In(r, unicode.Han, unicode.Hiragana, unicode.Katakana, unicode.Hangul) {
			n += 2
		} else {
			n++
		}
	}
	return n
}
