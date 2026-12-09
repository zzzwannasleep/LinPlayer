package player

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net/http"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	"linplayer/core/bus"
	"linplayer/core/emby"
	"linplayer/core/httpx"
	"linplayer/core/transcribe"
	"linplayer/core/translate"
)

// ExtractedSubtitle 字幕提取结果（统一覆盖外挂、Emby 服务端导出、本地 FFmpeg 抽取与环形缓存抽取）。
type ExtractedSubtitle struct {
	TrackID      int     `json:"track_id"`
	Format       string  `json:"format"` // ass | srt | vtt
	Text         string  `json:"text"`
	TrackLang    string  `json:"track_lang"`
	TrackTitle   string  `json:"track_title"`
	Codec        string  `json:"codec"`
	Source       string  `json:"source"`         // external | emby_embedded | local_ffmpeg | cached_ffmpeg
	Partial        bool    `json:"partial"`          // true 表示仅从本地已缓存区间提取（.strm/302 流量友好模式）
	CachedStartSec float64 `json:"cached_start_sec"` // 本地已缓存覆盖的起始时间点（秒）
	CachedEndSec   float64 `json:"cached_end_sec"`   // 本地已缓存覆盖的最大时间点（秒），0 表示全片可用
}

type mpvSubTrack struct {
	ID         int
	SubOrder   int // 在内封字幕轨中的 0-based 序号（供 ffmpeg -map 0:s:N 兜底）
	FFIndex    int64
	External   bool
	ExtFile    string
	Codec      string
	Lang       string
	Title      string
}

func isBitmapCodec(codec string) bool {
	c := strings.ToLower(strings.TrimSpace(codec))
	switch c {
	case "pgs", "pgssub", "hdmv_pgs_subtitle", "dvdsub", "dvd_subtitle", "dvbsub", "dvb_subtitle", "vobsub", "xsub":
		return true
	}
	return strings.Contains(c, "pgs") || strings.Contains(c, "dvdsub") || strings.Contains(c, "vobsub")
}

// lookupSubTrack 从 mpv track-list 中读取指定字幕轨的完整元数据。
func lookupSubTrack(trackID int) (*mpvSubTrack, bool) {
	n, _ := strconv.Atoi(strings.TrimSpace(Prop("track-list/count")))
	embeddedOrder := 0
	for i := 0; i < n; i++ {
		p := "track-list/" + strconv.Itoa(i) + "/"
		if strings.TrimSpace(Prop(p+"type")) != "sub" {
			continue
		}
		extFile := strings.TrimSpace(Prop(p + "external-filename"))
		isExt := Prop(p+"external") == "yes" || extFile != ""
		curOrder := -1
		if !isExt {
			curOrder = embeddedOrder
			embeddedOrder++
		}
		id, _ := strconv.Atoi(strings.TrimSpace(Prop(p + "id")))
		if id != trackID {
			continue
		}
		ff := int64(-1)
		if rawFF := strings.TrimSpace(Prop(p + "ff-index")); rawFF != "" {
			if v, err := strconv.ParseInt(rawFF, 10, 64); err == nil {
				ff = v
			}
		}
		return &mpvSubTrack{
			ID:       id,
			SubOrder: curOrder,
			FFIndex:  ff,
			External: isExt,
			ExtFile:  extFile,
			Codec:    strings.ToLower(strings.TrimSpace(Prop(p + "codec"))),
			Lang:     strings.TrimSpace(Prop(p + "lang")),
			Title:    strings.TrimSpace(Prop(p + "title")),
		}, true
	}
	return nil, false
}

// extractSubtitleByTrackID 按 SPEC §2 的四条路径提取指定字幕轨文本。
//
// 路径优先级：
//  1. 图形字幕直接拦截并报错；
//  2. 外挂字幕：直接读取 URL / 本地文件；
//  3. Emby 内封文本轨：优先走 DeliveryURL / 标准导出路由（45s 超时）；
//  4. 本地文件 & .strm/302 本地环形缓存兜底：
//     - 本地文件：调用 FFmpeg 直接抽取；
//     - 远程流本地环形缓存：通过 CachedURL（未缓存字节返回 416，零额外上游流量）+ CachedSpans()
//       仅抽取本地已缓存区间内的字幕。
func extractSubtitleByTrackID(ctx context.Context, trackID int) (*ExtractedSubtitle, error) {
	return extractSubtitleByTrackIDWithOpts(ctx, trackID, false, 0)
}

func extractSubtitleByTrackIDWithOpts(ctx context.Context, trackID int, skipEmby bool, resumeHintSec float64) (*ExtractedSubtitle, error) {
	if trackID <= 0 {
		n, err := strconv.Atoi(strings.TrimSpace(Prop("sid")))
		if err != nil || n <= 0 {
			return nil, bus.NewErr(bus.ENotFound, "当前没有选中的字幕轨，请先选择一条外挂或内封文本字幕")
		}
		trackID = n
	}

	tr, ok := lookupSubTrack(trackID)
	if !ok {
		return nil, bus.NewErr(bus.ENotFound, "找不到第 %d 号字幕轨", trackID)
	}
	if isBitmapCodec(tr.Codec) {
		return nil, bus.NewErr(bus.EUnsupported, "图形字幕（%s）无法直接文本翻译，请选择外挂文本字幕或其它文本内封轨", tr.Codec)
	}

	// 1. 外挂字幕（URL 或本地文件）
	if tr.ExtFile != "" {
		text, err := readSubtitleSource(ctx, tr.ExtFile)
		if err != nil {
			return nil, bus.NewErr(bus.EUpstream, "读取外挂字幕失败: %v", err)
		}
		if strings.TrimSpace(text) == "" {
			return nil, bus.NewErr(bus.ENotFound, "外挂字幕内容为空")
		}
		return &ExtractedSubtitle{
			TrackID:    trackID,
			Format:     formatOf(tr.ExtFile, text),
			Text:       text,
			TrackLang:  tr.Lang,
			TrackTitle: tr.Title,
			Codec:      tr.Codec,
			Source:     "external",
		}, nil
	}

	// 2. 内封字幕 —— 先查 Emby PlaybackTarget.EmbeddedSubs
	var embyErr error
	target := Current()
	if !skipEmby && target != nil && len(target.EmbeddedSubs) > 0 {
		if es, matched := matchEmbeddedSub(target.EmbeddedSubs, tr); matched {
			if es.IsBitmap {
				return nil, bus.NewErr(bus.EUnsupported, "图形字幕（%s）无法直接文本翻译，请选择文本字幕轨", es.Codec)
			}
			if es.DeliveryURL != "" {
				text, err := fetchEmbySubtitle(ctx, es.DeliveryURL, target.Headers)
				if err == nil && strings.TrimSpace(text) != "" {
					return &ExtractedSubtitle{
						TrackID:    trackID,
						Format:     formatOf(es.DeliveryURL, text),
						Text:       text,
						TrackLang:  firstNonEmpty(tr.Lang, strDeref(es.Lang)),
						TrackTitle: firstNonEmpty(tr.Title, es.Title),
						Codec:      firstNonEmpty(tr.Codec, es.Codec),
						Source:     "emby_embedded",
					}, nil
				}
				embyErr = err
				bus.Logf("info", "Emby 服务端导出内封字幕未成功（可能是 .strm/302 直链），尝试本地缓存/FFmpeg 兜底: %v", err)
			}
		}
	}

	// 3. 本地文件 或 本地环形缓存（CachedURL，只读本地已落盘字节，零额外上游流量）
	src, spans, kind := localSource()
	if src == "" {
		if embyErr != nil {
			return nil, bus.NewErr(bus.EUpstream, "Emby 服务端无法导出该内封字幕（%v），且当前未启用本地预取缓存；请开启多线程/本地缓存或改选外挂字幕", embyErr)
		}
		return nil, bus.NewErr(bus.ENotFound, "第 %d 轨为内封字幕，但无法获取媒体源；请先开启本地缓存或改选外挂字幕", trackID)
	}

	ffmpegBin := transcribe.ResolveFFmpeg("")
	if ffmpegBin == "" {
		if embyErr != nil {
			return nil, bus.NewErr(bus.EUpstream, "服务端无法导出内封字幕（.strm/302 直链常见），本地兜底抽取需要 FFmpeg，但未检测到 ffmpeg.exe")
		}
		return nil, bus.NewErr(bus.ENotFound, "提取内封字幕需要 FFmpeg，请将 ffmpeg.exe 放到程序目录或系统 PATH 中")
	}

	outFmt := ffmpegSubFormat(tr.Codec)
	if kind == "file" {
		text, err := ExtractSubtitleWithFFmpeg(ctx, ffmpegBin, src, tr.FFIndex, tr.SubOrder, outFmt, 0, 0)
		if err != nil {
			return nil, bus.NewErr(bus.EInternal, "FFmpeg 提取本地内封字幕失败: %v", err)
		}
		return &ExtractedSubtitle{
			TrackID:    trackID,
			Format:     outFmt,
			Text:       text,
			TrackLang:  tr.Lang,
			TrackTitle: tr.Title,
			Codec:      tr.Codec,
			Source:     "local_ffmpeg",
		}, nil
	}

	// kind == "proxy": 严格仅读取本地已缓存的区间（CachedURL 遇到未缓存字节直接 416，不触发任何上游流量）
	dur := propF("duration")
	pos := propF("time-pos")
	if pos < 0 {
		pos = 0
	}
	tStart, tEnd, okSpan := selectCachedTimeWindow(spans, dur, pos)
	if !okSpan {
		return nil, bus.NewErr(bus.ENotFound, "本地环形缓存尚无可用区间，请稍等片刻缓冲后再试，或改选外挂字幕")
	}

	// ★ 对 CachedURL（416 只读端点），绝不能在 MKV Cues 未缓存时盲目带 -ss 跳读（ffmpeg 会因 seek 416 退化为只吐第 1 句）。
	// 策略：
	//   1) 若 tStart <= 5s（或连续头段已覆盖），直接从 0 顺序读到 416 为止（不传 -ss/-to），拿满全部连续已缓存字幕；
	//   2) 若 tStart > 5s，先尝试带 -ss tStart -to tEnd 提取，并校验最大时间戳是否真到达 tStart-5s；
	//      若未到达（说明 seek 失败退化回片头），则回退到从 0 顺序读取并按真实提取时间修正 CachedStartSec/CachedEndSec。
	var text string
	var err error
	actualStart, actualEnd := tStart, tEnd
	if tStart <= 5.0 {
		text, err = ExtractSubtitleWithFFmpeg(ctx, ffmpegBin, src, tr.FFIndex, tr.SubOrder, outFmt, 0, 0)
		actualStart = 0
		if maxEnd := maxExtractedCueEndSec(text, outFmt); maxEnd > actualEnd {
			actualEnd = maxEnd
		}
	} else {
		// 优先使用 MKV 头部 + Cluster 边界对齐拼接直喂 pipe:0（零 seek、不依赖文件尾 Cues、100% 原时间戳）
		var mkvErr error
		var truncated bool
		if r0, r1, okRatio := binarySearchSpanForTime(spans, dur, tStart, tEnd); okRatio {
			hintRatio := 0.0
			if resumeHintSec > tStart && dur > 0 {
				hintRatio = resumeHintSec / dur
			}
			text, truncated, mkvErr = extractSubtitleFromCachedMKVSpan(ctx, ffmpegBin, src, tr.FFIndex, tr.SubOrder, outFmt, r0, r1, hintRatio)
		}
		if mkvErr == nil && strings.TrimSpace(text) != "" {
			if maxEnd := maxExtractedCueEndSec(text, outFmt); maxEnd > 0 {
				if truncated || maxEnd > actualEnd {
					actualEnd = maxEnd
				}
			}
		} else {
			text, err = ExtractSubtitleWithFFmpeg(ctx, ffmpegBin, src, tr.FFIndex, tr.SubOrder, outFmt, tStart, tEnd)
			maxEnd := maxExtractedCueEndSec(text, outFmt)
			if err != nil || strings.TrimSpace(text) == "" || maxEnd < tStart-5.0 {
				text2, err2 := ExtractSubtitleWithFFmpeg(ctx, ffmpegBin, src, tr.FFIndex, tr.SubOrder, outFmt, 0, 0)
				if err2 != nil || strings.TrimSpace(text2) == "" {
					if err != nil {
						return nil, bus.NewErr(bus.EUpstream, "已从本地缓存尝试提取内封字幕（%.0fs~%.0fs）但未取得有效文本（%v）；建议等待更多缓存或改选外挂字幕", tStart, tEnd, err)
					}
					return nil, bus.NewErr(bus.EUpstream, "已从本地缓存尝试提取内封字幕（%.0fs~%.0fs）但未取得有效文本；建议等待更多缓存或改选外挂字幕", tStart, tEnd)
				}
				text = text2
				actualStart = 0
				actualEnd = contiguousHeadEndSec(spans, dur)
				if maxEnd2 := maxExtractedCueEndSec(text, outFmt); maxEnd2 > actualEnd {
					actualEnd = maxEnd2
				}
			} else if maxEnd > actualEnd {
				actualEnd = maxEnd
			}
		}
	}

	return &ExtractedSubtitle{
		TrackID:        trackID,
		Format:         outFmt,
		Text:           text,
		TrackLang:      tr.Lang,
		TrackTitle:     tr.Title,
		Codec:          tr.Codec,
		Source:         "cached_ffmpeg",
		Partial:        actualEnd > 0 && dur > 0 && (actualStart > 5 || actualEnd < dur-5),
		CachedStartSec: actualStart,
		CachedEndSec:   actualEnd,
	}, nil
}

// isAITranslatedTrack 判断某条 mpv 字幕轨是否为 LinPlayer 自己生成的 AI 翻译轨，防止重复套娃翻译。
func isAITranslatedTrack(tr *mpvSubTrack, mountedSubID int) bool {
	if tr == nil {
		return false
	}
	if mountedSubID > 0 && tr.ID == mountedSubID {
		return true
	}
	if strings.HasPrefix(strings.TrimSpace(tr.Title), "AI 翻译") {
		return true
	}
	if tr.ExtFile != "" {
		cacheDir := filepath.Clean(translate.CacheDir())
		extClean := filepath.Clean(tr.ExtFile)
		if runtime.GOOS == "windows" {
			if strings.HasPrefix(strings.ToLower(extClean), strings.ToLower(cacheDir)+string(filepath.Separator)) {
				return true
			}
		} else if strings.HasPrefix(extClean, cacheDir+string(filepath.Separator)) {
			return true
		}
	}
	return false
}

// findFirstNonAISubTrackID 在 mpv track-list 中找第一条非 AI 翻译且非图形的字幕轨。
// 优先返回非中文文本轨（如 eng/jpn/kor），若无则退回任意非 AI 文本轨。
func findFirstNonAISubTrackID(mountedSubID int) int {
	n, _ := strconv.Atoi(strings.TrimSpace(Prop("track-list/count")))
	fallbackID := 0
	for i := 0; i < n; i++ {
		p := "track-list/" + strconv.Itoa(i) + "/"
		if strings.TrimSpace(Prop(p+"type")) != "sub" {
			continue
		}
		id, _ := strconv.Atoi(strings.TrimSpace(Prop(p + "id")))
		if id <= 0 {
			continue
		}
		tr, ok := lookupSubTrack(id)
		if !ok || isAITranslatedTrack(tr, mountedSubID) || isBitmapCodec(tr.Codec) {
			continue
		}
		if fallbackID == 0 {
			fallbackID = id
		}
		if !isChineseSubLang(tr.Lang) {
			return id
		}
	}
	return fallbackID
}

func isChineseSubLang(lang string) bool {
	l := strings.ToLower(strings.TrimSpace(lang))
	switch l {
	case "zh", "chi", "zho", "chs", "cht", "zh-cn", "zh-tw", "zh-hk", "zh-hans", "zh-hant", "cmn", "yue":
		return true
	}
	return strings.HasPrefix(l, "zh-") || strings.HasPrefix(l, "zh_")
}

func contiguousHeadEndSec(spans [][2]float64, dur float64) float64 {
	if len(spans) == 0 || dur <= 0 {
		return 0
	}
	if spans[0][0]*dur <= 5.0 {
		e := spans[0][1] * dur
		if e > dur {
			e = dur
		}
		if e > 0 {
			return e
		}
	}
	return 0
}

func maxExtractedCueEndSec(text, format string) float64 {
	if strings.TrimSpace(text) == "" {
		return 0
	}
	doc, err := translate.ParseSubtitle(text, format)
	if err != nil || doc == nil {
		return 0
	}
	maxEnd := 0.0
	for _, c := range doc.Cues {
		if c.EndSec > maxEnd {
			maxEnd = c.EndSec
		}
	}
	return maxEnd
}

// findSubTrackByFile 在 mpv track-list 中按 external-filename 定位已挂载的外挂字幕轨 ID。
func findSubTrackByFile(targetPath string) int {
	want := filepath.Clean(strings.TrimSpace(targetPath))
	if want == "" {
		return 0
	}
	n, _ := strconv.Atoi(strings.TrimSpace(Prop("track-list/count")))
	for i := 0; i < n; i++ {
		p := "track-list/" + strconv.Itoa(i) + "/"
		if strings.TrimSpace(Prop(p+"type")) != "sub" {
			continue
		}
		extFile := strings.TrimSpace(Prop(p + "external-filename"))
		if extFile == "" {
			continue
		}
		got := filepath.Clean(extFile)
		matched := got == want
		if !matched && runtime.GOOS == "windows" {
			matched = strings.EqualFold(got, want)
		}
		if matched {
			id, _ := strconv.Atoi(strings.TrimSpace(Prop(p + "id")))
			if id > 0 {
				return id
			}
		}
	}
	return 0
}

func matchEmbeddedSub(list []emby.EmbeddedSub, tr *mpvSubTrack) (emby.EmbeddedSub, bool) {
	if tr.FFIndex >= 0 {
		for _, es := range list {
			if es.Index == tr.FFIndex {
				return es, true
			}
		}
	}
	if tr.SubOrder >= 0 && tr.SubOrder < len(list) {
		return list[tr.SubOrder], true
	}
	return emby.EmbeddedSub{}, false
}

// fetchEmbySubtitle 请求 Emby 内封字幕导出端点（首次服务端解复用可能需要 10~30s，给予 45s 超时）。
func fetchEmbySubtitle(ctx context.Context, u string, headers map[string]string) (string, error) {
	subCtx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()

	req, err := http.NewRequestWithContext(subCtx, http.MethodGet, u, nil)
	if err != nil {
		return "", err
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := httpx.EmbyClient().Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, 16<<20))
	if err != nil {
		return "", err
	}
	return string(b), nil
}

func ffmpegSubFormat(codec string) string {
	switch strings.ToLower(strings.TrimSpace(codec)) {
	case "ass", "ssa":
		return "ass"
	case "webvtt", "vtt":
		return "vtt"
	default:
		return "srt"
	}
}

// ExtractSubtitleWithFFmpeg 使用本地 FFmpeg 从文件或只读本地缓存端点抽取指定文本字幕轨。
// 当 endSec > startSec 时只读取 [startSec, endSec] 区间（配合 CachedURL 实现“缓存多少抽多少”）。
func ExtractSubtitleWithFFmpeg(ctx context.Context, ffmpegBin, input string, ffIndex int64, subOrder int, outFmt string, startSec, endSec float64) (string, error) {
	runCtx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()

	mapSpec := "0:s:0"
	if ffIndex >= 0 {
		mapSpec = fmt.Sprintf("0:%d", ffIndex)
	} else if subOrder >= 0 {
		mapSpec = fmt.Sprintf("0:s:%d", subOrder)
	}

	muxFmt := "srt"
	codecArg := "srt"
	switch strings.ToLower(outFmt) {
	case "ass":
		muxFmt = "ass"
		codecArg = "ass"
	case "vtt":
		muxFmt = "webvtt"
		codecArg = "webvtt"
	}

	args := []string{"-nostdin", "-hide_banner", "-loglevel", "error"}
	if startSec > 0 {
		args = append(args, "-ss", fmt.Sprintf("%.3f", startSec))
	}
	args = append(args, "-i", input)
	if startSec > 0 || (endSec > startSec && endSec > 0) {
		// 保留原始容器绝对时间戳，防止截段后时间轴归零错位
		args = append(args, "-copyts")
	}
	if endSec > startSec && endSec > 0 {
		// -to 作为输出选项放在 -i 之后，确保对纯字幕流 (-vn -an) 严格在 endSec 截停
		args = append(args, "-to", fmt.Sprintf("%.3f", endSec))
	}
	args = append(args, "-map", mapSpec, "-vn", "-an", "-c:s", codecArg, "-f", muxFmt, "pipe:1")

	cmd := exec.CommandContext(runCtx, ffmpegBin, args...)
	hideCmdWindow(cmd)
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr

	err := cmd.Run()
	out := strings.TrimSpace(stdout.String())
	// 对本地环形缓存端点（CachedURL），ffmpeg 读到已缓存区间尾部的 416 时可能会返回非 0 退出码，
	// 但 stdout 已经成功吐出了整个已缓存区间的全部字幕条目！只要 stdout 有效就视为成功。
	if out != "" {
		return out, nil
	}
	if err != nil {
		msg := strings.TrimSpace(stderr.String())
		if len(msg) > 240 {
			msg = msg[len(msg)-240:]
		}
		if msg != "" {
			return "", fmt.Errorf("%v (%s)", err, msg)
		}
		return "", err
	}
	return "", fmt.Errorf("未抽取出任何字幕内容")
}

// selectCachedTimeWindow 根据本地环形缓存比例区间 spans([0..1]) 和片长 dur，
// 挑出包含当前播放位置 pos 的连续已缓存时间窗（若未命中则选覆盖最靠前的有效区间）。
func selectCachedTimeWindow(spans [][2]float64, dur, pos float64) (startSec, endSec float64, ok bool) {
	if len(spans) == 0 {
		return 0, 0, false
	}
	if dur <= 0 {
		return 0, 0, true
	}
	// 优先命中包含当前播放位置的已缓存连续区间
	for _, sp := range spans {
		s := sp[0] * dur
		e := sp[1] * dur
		if e <= s {
			continue
		}
		if pos >= s-5 && pos <= e+5 {
			if s < 0 {
				s = 0
			}
			if e > dur {
				e = dur
			}
			return s, e, true
		}
	}
	// 其次选最长的已缓存区间
	bestLen := 0.0
	for _, sp := range spans {
		s := sp[0] * dur
		e := sp[1] * dur
		if e-s > bestLen {
			bestLen = e - s
			startSec, endSec = s, e
			ok = true
		}
	}
	return startSec, endSec, ok
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return strings.TrimSpace(v)
		}
	}
	return ""
}
