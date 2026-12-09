package player

import (
	"context"
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/paths"
	"linplayer/core/transcribe"
	"linplayer/core/translate"
)

// ASRStatus 边看边听译任务的实时状态快照。
type ASRStatus struct {
	State           string  `json:"state"`            // idle | listening | waiting_cache | done | error | canceled
	Model           string  `json:"model"`            // sensevoice-small | kotoba-whisper | whisper-turbo
	Backend         string  `json:"backend"`          // auto | cpu | gpu
	ResolvedBackend string  `json:"resolved_backend"` // cpu | gpu
	Language        string  `json:"language"`         // auto | ja | ko | en | zh
	AutoTranslate   bool    `json:"auto_translate"`
	HeardUntilSec   float64 `json:"heard_until_sec"`
	HeardCues       int     `json:"heard_cues"`
	TranslatedCues  int     `json:"translated_cues"`
	Message         string  `json:"message"`
	RawSRTPath      string  `json:"raw_srt_path"`
	OutputPath      string  `json:"output_path"`
	SubID           int     `json:"sub_id"`
	CanExport       bool    `json:"can_export"`
	HasTextSubs     bool    `json:"has_text_subs"`
}

type asrSession struct {
	mu     sync.Mutex
	gen    uint64
	cancel context.CancelFunc
	status ASRStatus
	cues   []transcribe.Cue
}

var aiASR = &asrSession{
	status: ASRStatus{State: "idle"},
}

// cancelActiveASR 在切集、停播或启动新任务时取消进行中的本地 AI 听译任务。
func cancelActiveASR() {
	aiASR.mu.Lock()
	aiASR.gen++
	cancel := aiASR.cancel
	aiASR.cancel = nil
	aiASR.cues = nil
	aiASR.status = ASRStatus{State: "idle"}
	aiASR.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func (s *asrSession) snapshot() ASRStatus {
	s.mu.Lock()
	st := s.status
	s.mu.Unlock()
	st.HasTextSubs = findFirstNonAISubTrackID(aiTrans.currentSubID()) > 0
	return st
}

func (s *asrSession) emitStatus() {
	bus.Emit("player.asrProgress", s.snapshot(), "")
}

func (s *translateSession) currentSubID() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.subID
}

func registerASRCommands() {
	bus.Register("player.asrTranslate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		p := config.Current().PrefsOf()
		asrCfg := p.ASROf()
		trPrefs := p.AITranslateOf()

		if v, ok := a["model"].(string); ok && strings.TrimSpace(v) != "" {
			if m, err := transcribe.ModelOf(strings.TrimSpace(v)); err == nil {
				asrCfg.DefaultModel = string(m)
			} else {
				return nil, bus.NewErr(bus.EInvalid, "%v", err)
			}
		}
		if v, ok := a["backend"].(string); ok && strings.TrimSpace(v) != "" {
			asrCfg.Backend = string(transcribe.NormalizeBackend(v))
		}
		if v, ok := a["language"].(string); ok && strings.TrimSpace(v) != "" {
			asrCfg.Language = strings.ToLower(strings.TrimSpace(v))
		}
		if v, ok := a["auto_translate"].(bool); ok {
			asrCfg.AutoTranslate = v
		}

		model, err := transcribe.ModelOf(asrCfg.DefaultModel)
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "%v", err)
		}
		if !transcribe.Downloaded(model) {
			return nil, bus.NewErr(bus.ENotFound, "听写模型「%s」尚未下载，请先在设置 → AI 字幕与听译 中下载", model.DisplayName())
		}
		backend := transcribe.NormalizeBackend(asrCfg.Backend)
		gpuActive := p.GPURenderActive()
		deps := transcribe.ResolveDepsFor(model.Engine(), backend, gpuActive, "", "")
		if !deps.Ready {
			if deps.FFmpeg == "" {
				return nil, bus.NewErr(bus.ENotFound, "找不到 ffmpeg，请先安装 ffmpeg")
			}
			if backend == transcribe.BackendGPU {
				return nil, bus.NewErr(bus.ENotFound, "已强制 GPU 后端，但尚未下载 GPU 版听译引擎；请在设置 → AI 字幕与听译 下载 GPU 引擎或切换为 CPU")
			}
			return nil, bus.NewErr(bus.ENotFound, "尚未下载本地听译引擎，请先在设置 → AI 字幕与听译 下载 CPU 或 GPU 引擎")
		}

		src, _, kind := localSource()
		if src == "" {
			return nil, bus.NewErr(bus.ENotFound, "当前没有可用的本地文件或预取缓存源，请先开启本地缓存再启动 AI 听译")
		}

		trCfg := translate.Config{
			Provider:      trPrefs.Provider,
			BaseURL:       trPrefs.BaseURL,
			APIKey:        trPrefs.APIKey,
			Model:         trPrefs.Model,
			TargetLang:    trPrefs.TargetLang,
			StylePreset:   trPrefs.StylePreset,
			LayoutOrder:   trPrefs.LayoutOrder,
			ForceStyle:    true, // ASR 听写产出纯文本，默认套用用户 5 套预设样式
			BilingualMode: trPrefs.BilingualMode,
			Concurrency:   trPrefs.Concurrency,
			Glossary:      trPrefs.Glossary,
		}
		if v, ok := a["style_preset"].(float64); ok && int(v) >= 1 && int(v) <= 4 {
			trCfg.StylePreset = int(v)
		}
		if v, ok := a["layout_order"].(string); ok && (v == "trans_bottom" || v == "trans_top") {
			trCfg.LayoutOrder = v
		}
		if v, ok := a["bilingual_mode"].(string); ok && (v == "bilingual" || v == "target_only") {
			trCfg.BilingualMode = v
		}

		// 若开启听后自动翻译但未配置 API Key（且非本地 Ollama），自动退化为仅听写原文模式并提示用户
		doTranslate := asrCfg.AutoTranslate && (strings.TrimSpace(trCfg.APIKey) != "" || trCfg.Provider == "ollama")

		startPos := propF("time-pos")
		if startPos < 0 {
			startPos = 0
		}
		mediaTitle, _ := a["media_title"].(string)
		mediaTitle = resolveMediaBaseName(strings.TrimSpace(mediaTitle))

		// 取消可能正在跑的纯字幕翻译任务（保留 prevSubID 以便原地重载）
		aiTrans.mu.Lock()
		oldTrCancel := aiTrans.cancel
		aiTrans.gen++
		prevSubID := aiTrans.subID
		aiTrans.cancel = nil
		aiTrans.mu.Unlock()
		if oldTrCancel != nil {
			oldTrCancel()
		}

		taskCtx, cancel := context.WithCancel(context.Background())
		aiASR.mu.Lock()
		oldASRCancel := aiASR.cancel
		aiASR.gen++
		myGen := aiASR.gen
		aiASR.cancel = cancel
		aiASR.cues = nil
		aiASR.status = ASRStatus{
			State:           "listening",
			Model:           string(model),
			Backend:         string(backend),
			ResolvedBackend: string(deps.ResolvedBackend),
			Language:        asrCfg.Language,
			AutoTranslate:   doTranslate,
			SubID:           prevSubID,
			Message:         fmt.Sprintf("正在使用 %s（%s）从 %s 开始听写…", model.DisplayName(), strings.ToUpper(string(deps.ResolvedBackend)), formatClockSec(startPos)),
		}
		aiASR.mu.Unlock()
		if oldASRCancel != nil {
			oldASRCancel()
		}
		aiASR.emitStatus()

		go runASRJob(taskCtx, myGen, model, backend, gpuActive, asrCfg.Language, doTranslate, trCfg, mediaTitle, startPos, kind, prevSubID)
		return aiASR.snapshot(), nil
	})

	bus.Register("player.cancelAsrTranslate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		aiASR.mu.Lock()
		cancel := aiASR.cancel
		aiASR.cancel = nil
		if aiASR.status.State == "listening" || aiASR.status.State == "waiting_cache" {
			aiASR.status.State = "canceled"
			aiASR.status.Message = "已停止本地 AI 听译"
		}
		st := aiASR.status
		aiASR.mu.Unlock()
		if cancel != nil {
			cancel()
		}
		aiASR.emitStatus()
		return st, nil
	})

	bus.Register("player.asrTranslateStatus", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return aiASR.snapshot(), nil
	})
}

func asrCachePath(mediaTitle string, model transcribe.Model, lang string) string {
	dir := filepath.Join(paths.CacheDir(), "subs", "asr")
	_ = os.MkdirAll(dir, 0o755)
	h := sha1.Sum([]byte(mediaTitle + "|" + string(model) + "|" + lang))
	return filepath.Join(dir, hex.EncodeToString(h[:8])+"_"+string(model)+"_"+lang+".json")
}

func loadASRCueCache(path string) []transcribe.Cue {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil
	}
	var cues []transcribe.Cue
	if err := json.Unmarshal(raw, &cues); err != nil {
		return nil
	}
	return cues
}

func saveASRCueCache(path string, cues []transcribe.Cue) {
	b, err := json.Marshal(cues)
	if err != nil {
		return
	}
	_ = os.WriteFile(path, b, 0o644)
}

func runASRJob(
	ctx context.Context,
	gen uint64,
	model transcribe.Model,
	backend transcribe.Backend,
	gpuActive bool,
	lang string,
	doTranslate bool,
	trCfg translate.Config,
	mediaTitle string,
	startPos float64,
	initialKind string,
	prevSubID int,
) {
	isCurrent := func() bool {
		aiASR.mu.Lock()
		defer aiASR.mu.Unlock()
		return aiASR.gen == gen
	}
	updateStatus := func(fn func(*ASRStatus)) {
		aiASR.mu.Lock()
		if aiASR.gen != gen {
			aiASR.mu.Unlock()
			return
		}
		fn(&aiASR.status)
		aiASR.mu.Unlock()
		aiASR.emitStatus()
	}

	cacheFile := asrCachePath(mediaTitle, model, lang)
	cues := loadASRCueCache(cacheFile)
	transMap := make(map[string]string) // key: fmt.Sprintf("%.2f|%.2f|%s", start, end, text) -> translated text
	trClient := translate.NewClient()
	subID := prevSubID

	// 准备输出路径（与现有 AI 翻译共享 Emby 规范命名）
	srcLang := lang
	if srcLang == "" || srcLang == "auto" {
		srcLang = "und"
	}
	extLang := srcLang
	bilingual := doTranslate && trCfg.BilingualMode != translate.ModeTargetOnly
	outName := translate.EmbySubtitleFilename(mediaTitle, trCfg.TargetLang, extLang, bilingual, "ass")
	if !doTranslate {
		outName = translate.EmbySubtitleFilename(mediaTitle, extLang, extLang, false, "ass")
	}
	outPath := filepath.Join(translate.CacheDir(), outName)
	rawSRTPath := filepath.Join(translate.CacheDir(), translate.EmbySubtitleFilename(mediaTitle, extLang, extLang, false, "srt"))
	_ = os.MkdirAll(translate.CacheDir(), 0o755)

	renderAndMount := func(allCues []transcribe.Cue) {
		if len(allCues) == 0 || !isCurrent() {
			return
		}
		// 同步落盘纯听写原文 SRT
		_ = translate.WriteFileAtomic(rawSRTPath, []byte(transcribe.FormatCuesSRT(allCues)))

		detectedSrc := srcLang
		switch strings.ToLower(strings.TrimSpace(lang)) {
		case "ja", "jpn":
			detectedSrc = "jpn"
		case "ko", "kor":
			detectedSrc = "kor"
		case "zh", "chs", "cht":
			detectedSrc = "chs"
		case "en", "eng":
			detectedSrc = "eng"
		}
		doc := &translate.Document{
			Format:          "srt",
			DetectedSrcLang: detectedSrc,
			Cues:            make([]translate.Cue, len(allCues)),
		}
		idxTrans := make(map[int]string, len(allCues))
		for i, c := range allCues {
			doc.Cues[i] = translate.Cue{
				Index:    i,
				StartSec: c.Start,
				EndSec:   c.End,
				Text:     c.Text,
			}
			key := fmt.Sprintf("%.2f|%.2f|%s", c.Start, c.End, c.Text)
			if t, ok := transMap[key]; ok && strings.TrimSpace(t) != "" {
				idxTrans[i] = t
			}
		}

		// 动态读取用户最新的样式与排布，确保热切换即时生效
		livePrefs := config.Current().PrefsOf().AITranslateOf()
		liveCfg := trCfg
		liveCfg.StylePreset = livePrefs.StylePreset
		liveCfg.LayoutOrder = livePrefs.LayoutOrder
		liveCfg.BilingualMode = livePrefs.BilingualMode
		liveCfg.ForceStyle = true
		if !doTranslate {
			liveCfg.BilingualMode = translate.ModeTargetOnly
			for i, c := range allCues {
				idxTrans[i] = c.Text
			}
		}

		rendered := translate.RenderASS(doc, idxTrans, translate.RenderOptions{
			StylePreset:   liveCfg.StylePreset,
			LayoutOrder:   liveCfg.LayoutOrder,
			BilingualMode: liveCfg.BilingualMode,
			ApplyPreset:   true,
			Title:         mediaTitle,
			CustomStyle:   customStyleFromPrefs(livePrefs),
		})
		if err := translate.WriteFileAtomic(outPath, []byte(rendered)); err != nil {
			bus.Logf("warn", "ASR 字幕落盘失败: %v", err)
			return
		}

		label := "AI 听译 · " + model.DisplayName()
		if !doTranslate {
			label = "AI 听写原文 · " + model.DisplayName()
		}
		newSubID := mountOrReloadAISubTrack(outPath, label, subID)
		if newSubID > 0 {
			subID = newSubID
		}

		// 同步到 aiTrans，让 5 套样式热切换（restyleTranslatedSub）与 Emby 导出直接生效
		aiTrans.mu.Lock()
		aiTrans.doc = doc
		aiTrans.trans = idxTrans
		aiTrans.trackLang = extLang
		aiTrans.mediaName = mediaTitle
		aiTrans.outPath = outPath
		aiTrans.subID = subID
		aiTrans.status.OutputPath = outPath
		aiTrans.status.SuggestedName = outName
		aiTrans.status.SubID = subID
		aiTrans.status.StylePreset = liveCfg.StylePreset
		aiTrans.status.LayoutOrder = liveCfg.LayoutOrder
		aiTrans.status.BilingualMode = liveCfg.BilingualMode
		aiTrans.status.AppliedPreset = true
		aiTrans.status.CanExport = true
		aiTrans.mu.Unlock()
	}

	// 固定 30s 窗口 + 1.5s 重叠推进，严格受本地缓存边界约束，支持 Seek 重排
	anchor := math.Floor(startPos/transcribe.DefaultWindowStrideSec) * transcribe.DefaultWindowStrideSec
	winIdx := 0
	var lastResolved transcribe.Backend

	for {
		if ctx.Err() != nil || !isCurrent() {
			return
		}

		// 检测用户是否大幅拖动进度条（Seek 重排）
		curPos := propF("time-pos")
		if curPos < 0 {
			curPos = 0
		}
		winStart, winEnd := transcribe.BuildWindow(anchor, winIdx, transcribe.DefaultWindowStrideSec, transcribe.DefaultWindowOverlapSec)
		if winIdx > 0 && math.Abs(curPos-winStart) > 45.0 {
			anchor = math.Floor(curPos/transcribe.DefaultWindowStrideSec) * transcribe.DefaultWindowStrideSec
			winIdx = 0
			winStart, winEnd = transcribe.BuildWindow(anchor, winIdx, transcribe.DefaultWindowStrideSec, transcribe.DefaultWindowOverlapSec)
			bus.Logf("info", "AI 听译检测到进度跳转至 %.1fs，从 %.1fs 重排窗口", curPos, winStart)
		}

		dur := propF("duration")
		if dur > 0 && winStart >= dur-0.5 {
			updateStatus(func(s *ASRStatus) {
				s.State = "done"
				s.HeardUntilSec = dur
				s.HeardCues = len(cues)
				s.TranslatedCues = len(transMap)
				s.OutputPath = outPath
				s.RawSRTPath = rawSRTPath
				s.SubID = subID
				s.CanExport = len(cues) > 0
				s.Message = fmt.Sprintf("AI 听译完成：共听写 %d 句，已翻译 %d 句", len(cues), len(transMap))
			})
			return
		}
		if dur > 0 && winEnd > dur {
			winEnd = dur
		}

		src, spans, kind := localSource()
		if src == "" {
			updateStatus(func(s *ASRStatus) {
				s.State = "error"
				s.Message = "媒体源已断开，AI 听译已停止"
			})
			return
		}

		// 流量友好闸：远程流（.strm / 302）严格只在 CachedSpans 已落盘区间内抽音频
		if kind == "proxy" {
			cStart, cEnd, okSpan := selectCachedTimeWindow(spans, dur, winStart)
			if !okSpan || cEnd < winStart+3.0 || cStart > winStart+2.0 {
				updateStatus(func(s *ASRStatus) {
					s.State = "waiting_cache"
					s.HeardCues = len(cues)
					s.TranslatedCues = len(transMap)
					s.Message = fmt.Sprintf("等待本地缓存推进至 %s（已听写 %d 句 · 零额外流量）", formatClockSec(winStart), len(cues))
				})
				select {
				case <-ctx.Done():
					return
				case <-time.After(2 * time.Second):
				}
				continue
			}
			if winEnd > cEnd {
				winEnd = cEnd
			}
		}

		sliceDur := winEnd - winStart
		if sliceDur < 1.5 {
			select {
			case <-ctx.Done():
				return
			case <-time.After(2 * time.Second):
			}
			continue
		}

		updateStatus(func(s *ASRStatus) {
			s.State = "listening"
			s.HeardCues = len(cues)
			s.TranslatedCues = len(transMap)
			s.Message = fmt.Sprintf("正在听写 %s~%s（已听写 %d 句 · 已翻译 %d 句）", formatClockSec(winStart), formatClockSec(winEnd), len(cues), len(transMap))
		})

		preWav := ""
		var preWavCleanup func()
		if kind == "proxy" && winStart > 5.0 && dur > 0 {
			if r0, r1, okRatio := binarySearchSpanForTime(spans, dur, winStart, winEnd); okRatio {
				if ff := transcribe.ResolveFFmpeg(""); ff != "" {
					if tmpWav, tmpErr := os.CreateTemp(paths.TempDir(), "asr-slice-*.wav"); tmpErr == nil {
						tmpPath := tmpWav.Name()
						_ = tmpWav.Close()
						hint := (winStart - 10.0) / dur
						if hint < r0 {
							hint = r0
						}
						if aErr := extractAudioFromCachedMKVSpan(ctx, ff, src, r0, r1, hint, winStart, sliceDur, tmpPath); aErr == nil {
							preWav = tmpPath
							preWavCleanup = func() { _ = os.Remove(tmpPath) }
						} else {
							_ = os.Remove(tmpPath)
						}
					}
				}
			}
		}

		newCues, resolved, err := transcribe.TranscribeSlice(ctx, transcribe.SliceOptions{
			URL:             src,
			StartSec:        winStart,
			DurationSec:     sliceDur,
			Lang:            lang,
			Model:           model,
			Backend:         backend,
			GPURenderActive: gpuActive,
			PreExtractedWav: preWav,
		})
		if preWavCleanup != nil {
			preWavCleanup()
		}
		if err != nil {
			if ctx.Err() != nil || !isCurrent() {
				return
			}
			// 远程缓存边沿偶发不可读，稍等缓冲推进后重试
			if kind == "proxy" {
				bus.Logf("warn", "AI 听译缓存切片 %.1fs~%.1fs 暂未就绪，等待重试: %v", winStart, winEnd, err)
				select {
				case <-ctx.Done():
					return
				case <-time.After(2 * time.Second):
				}
				continue
			}
			updateStatus(func(s *ASRStatus) {
				s.State = "error"
				s.Message = fmt.Sprintf("本地听写失败: %v", err)
			})
			return
		}
		lastResolved = resolved

		overlapStart := winStart
		overlapEnd := winStart + transcribe.DefaultWindowOverlapSec
		cues = transcribe.MergeWindowCues(cues, newCues, overlapStart, overlapEnd)
		saveASRCueCache(cacheFile, cues)

		// Stage 2: 增量翻译新增原文句
		if doTranslate && len(cues) > 0 {
			var pendingItems []translate.BatchItem
			var pendingKeys []string
			for i, c := range cues {
				key := fmt.Sprintf("%.2f|%.2f|%s", c.Start, c.End, c.Text)
				if _, ok := transMap[key]; ok {
					continue
				}
				pendingItems = append(pendingItems, translate.BatchItem{ID: i, Text: c.Text})
				pendingKeys = append(pendingKeys, key)
			}
			if len(pendingItems) > 0 {
				res, trErr := trClient.TranslateBatch(ctx, trCfg, translate.BatchRequest{
					MediaTitle: mediaTitle,
					TargetLang: trCfg.TargetLang,
					Glossary:   trCfg.Glossary,
					Items:      pendingItems,
				})
				if trErr != nil {
					bus.Logf("warn", "ASR 增量翻译失败（已保留原文上屏）: %v", trErr)
				} else {
					for i, item := range pendingItems {
						if txt, ok := res[item.ID]; ok && strings.TrimSpace(txt) != "" {
							transMap[pendingKeys[i]] = txt
						}
					}
				}
			}
		}

		renderAndMount(cues)

		updateStatus(func(s *ASRStatus) {
			s.State = "listening"
			s.ResolvedBackend = string(lastResolved)
			s.HeardUntilSec = winEnd
			s.HeardCues = len(cues)
			s.TranslatedCues = len(transMap)
			s.OutputPath = outPath
			s.RawSRTPath = rawSRTPath
			s.SubID = subID
			s.CanExport = len(cues) > 0
			if doTranslate {
				s.Message = fmt.Sprintf("已听写至 %s · 已翻译 %d 句（%s）", formatClockSec(winEnd), len(transMap), strings.ToUpper(string(lastResolved)))
			} else {
				s.Message = fmt.Sprintf("已听写至 %s · 共 %d 句原文（%s）", formatClockSec(winEnd), len(cues), strings.ToUpper(string(lastResolved)))
			}
		})

		// 若本窗口未达到完整 30s（缓存尚在推进中），保持在同一窗口推进
		if kind == "proxy" && sliceDur < transcribe.DefaultWindowStrideSec-1.0 {
			anchor = winEnd
			winIdx = 0
		} else {
			winIdx++
		}
	}
}
