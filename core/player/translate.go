package player

import (
	"context"
	"errors"
	"fmt"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/translate"
)

// TranslateStatus 当前 AI 翻译任务的实时状态快照。
type TranslateStatus struct {
	State         string  `json:"state"`          // idle | extracting | translating | done | error | canceled
	Done          int     `json:"done"`           // 已翻译句数
	Total         int     `json:"total"`          // 总待翻句数
	Percent       float64 `json:"percent"`        // 0..100
	Message       string  `json:"message"`        // 面向用户的中文状态描述
	Source        string  `json:"source"`         // external | emby_embedded | local_ffmpeg | cached_ffmpeg
	Partial       bool    `json:"partial"`        // 是否为本地缓冲区间局部提取
	CachedEndSec  float64 `json:"cached_end_sec"` // 本地缓冲最远覆盖秒数
	TrackID       int     `json:"track_id"`
	SubID         int     `json:"sub_id"` // 挂载到 mpv 后的字幕轨 ID
	OutputPath    string  `json:"output_path"`
	SuggestedName string  `json:"suggested_name"` // Emby 规范文件名
	StylePreset   int     `json:"style_preset"`
	LayoutOrder   string  `json:"layout_order"`
	BilingualMode string  `json:"bilingual_mode"`
	ForceStyle    bool    `json:"force_style"`
	AppliedPreset bool    `json:"applied_preset"`
	CanExport     bool    `json:"can_export"`
}

type translateSession struct {
	mu            sync.Mutex
	gen           uint64
	cancel        context.CancelFunc
	status        TranslateStatus
	doc           *translate.Document
	trans         map[int]string
	trackLang     string
	mediaName     string
	outPath       string
	sourceTrackID int // 原始外语字幕轨 ID（防重复点击时误把 AI 译文轨当源轨套娃翻译）
	subID         int
}

var aiTrans = &translateSession{
	status: TranslateStatus{State: "idle"},
}

// cancelActiveTranslation 在切片或停播时取消进行中的 AI 翻译任务，避免把上一集字幕挂到下一集。
func cancelActiveTranslation() {
	aiTrans.mu.Lock()
	aiTrans.gen++
	cancel := aiTrans.cancel
	aiTrans.cancel = nil
	aiTrans.doc = nil
	aiTrans.trans = nil
	aiTrans.outPath = ""
	aiTrans.sourceTrackID = 0
	aiTrans.subID = 0
	aiTrans.status = TranslateStatus{State: "idle"}
	aiTrans.mu.Unlock()
	if cancel != nil {
		cancel()
	}
	cancelActiveASR()
}

func (s *translateSession) snapshot() TranslateStatus {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.status
}

func (s *translateSession) emitStatus() {
	st := s.snapshot()
	bus.Emit("player.translateProgress", st, "")
}

func registerTranslateCommands() {
	bus.Register("player.translateSubtitle", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		p := config.Current().PrefsOf().AITranslateOf()
		cfg := translate.Config{
			Provider:      p.Provider,
			BaseURL:       p.BaseURL,
			APIKey:        p.APIKey,
			Model:         p.Model,
			TargetLang:    p.TargetLang,
			StylePreset:   p.StylePreset,
			LayoutOrder:   p.LayoutOrder,
			ForceStyle:    p.ForceStyle,
			BilingualMode: p.BilingualMode,
			Concurrency:   p.Concurrency,
			Glossary:      p.Glossary,
		}
		if v, ok := a["style_preset"].(float64); ok && int(v) >= 1 && int(v) <= 4 {
			cfg.StylePreset = int(v)
		}
		if v, ok := a["layout_order"].(string); ok && (v == "trans_bottom" || v == "trans_top") {
			cfg.LayoutOrder = v
		}
		if v, ok := a["bilingual_mode"].(string); ok && (v == "bilingual" || v == "target_only") {
			cfg.BilingualMode = v
		}
		if v, ok := a["force_style"].(bool); ok {
			cfg.ForceStyle = v
		}
		if v, ok := a["target_lang"].(string); ok && strings.TrimSpace(v) != "" {
			cfg.TargetLang = strings.TrimSpace(v)
		}
		cfg = cfg.Normalized()
		if err := cfg.Validate(); err != nil {
			return nil, bus.NewErr(bus.EInvalid, "%v", err)
		}

		trackID := -1
		if v, ok := a["track_id"].(float64); ok {
			trackID = int(v)
		}
		mediaTitle, _ := a["media_title"].(string)
		mediaTitle = strings.TrimSpace(mediaTitle)

		startPos := propF("time-pos")
		if startPos < 0 {
			startPos = 0
		}

		// 防止把已挂载的 AI 翻译轨当成源字幕再次“套娃翻译”
		aiTrans.mu.Lock()
		prevSourceID := aiTrans.sourceTrackID
		prevSubID := aiTrans.subID
		aiTrans.mu.Unlock()

		if trackID <= 0 {
			if curSid, err := strconv.Atoi(strings.TrimSpace(Prop("sid"))); err == nil && curSid > 0 {
				trackID = curSid
			}
		}
		if trackID > 0 {
			if tr, ok := lookupSubTrack(trackID); ok && isAITranslatedTrack(tr, prevSubID) {
				if prevSourceID > 0 {
					trackID = prevSourceID
				} else if fallbackID := findFirstNonAISubTrackID(prevSubID); fallbackID > 0 {
					trackID = fallbackID
				} else {
					return nil, bus.NewErr(bus.EInvalid, "当前选中的是 AI 翻译字幕轨，请先切回原始外语字幕轨后再翻译")
				}
			}
		} else {
			if prevSourceID > 0 {
				if tr, ok := lookupSubTrack(prevSourceID); ok && !isAITranslatedTrack(tr, prevSubID) && !isBitmapCodec(tr.Codec) {
					trackID = prevSourceID
				}
			}
			if trackID <= 0 {
				if fallbackID := findFirstNonAISubTrackID(prevSubID); fallbackID > 0 {
					trackID = fallbackID
				}
			}
		}

		// 取消旧任务并启动新代任务（保留 prevSubID 和 prevSourceID 以便无感复用/重载轨道）
		taskCtx, cancel := context.WithCancel(context.Background())
		aiTrans.mu.Lock()
		oldCancel := aiTrans.cancel
		aiTrans.gen++
		myGen := aiTrans.gen
		aiTrans.cancel = cancel
		aiTrans.doc = nil
		aiTrans.trans = nil
		aiTrans.outPath = ""
		aiTrans.status = TranslateStatus{
			State:         "extracting",
			Message:       "正在提取字幕轨…",
			TrackID:       trackID,
			SubID:         prevSubID,
			StylePreset:   cfg.StylePreset,
			LayoutOrder:   cfg.LayoutOrder,
			BilingualMode: cfg.BilingualMode,
			ForceStyle:    cfg.ForceStyle,
		}
		aiTrans.mu.Unlock()
		if oldCancel != nil {
			oldCancel()
		}
		aiTrans.emitStatus()

		go runTranslationJob(taskCtx, myGen, trackID, mediaTitle, startPos, cfg)
		return aiTrans.snapshot(), nil
	})

	bus.Register("player.cancelTranslate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		aiTrans.mu.Lock()
		cancel := aiTrans.cancel
		aiTrans.cancel = nil
		if aiTrans.status.State == "extracting" || aiTrans.status.State == "translating" {
			aiTrans.status.State = "canceled"
			aiTrans.status.Message = "已取消 AI 翻译"
		}
		st := aiTrans.status
		aiTrans.mu.Unlock()
		if cancel != nil {
			cancel()
		}
		aiTrans.emitStatus()
		return st, nil
	})

	bus.Register("player.translateStatus", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return aiTrans.snapshot(), nil
	})

	// restyleTranslatedSub 零重译热切换样式 / 排布 / 双语模式 / 强制覆盖开关。
	bus.Register("player.restyleTranslatedSub", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		c := config.Current()
		p := c.PrefsOf()
		ai := p.AITranslateOf()

		if v, ok := a["style_preset"].(float64); ok && int(v) >= 1 && int(v) <= 4 {
			ai.StylePreset = int(v)
		}
		if v, ok := a["layout_order"].(string); ok && (v == "trans_bottom" || v == "trans_top") {
			ai.LayoutOrder = v
		}
		if v, ok := a["bilingual_mode"].(string); ok && (v == "bilingual" || v == "target_only") {
			ai.BilingualMode = v
		}
		if v, ok := a["force_style"].(bool); ok {
			ai.ForceStyle = v
		}
		ai = ai.Clamped()
		p.AITranslate = &ai
		_ = savePrefs(c, p)

		aiTrans.mu.Lock()
		doc := aiTrans.doc
		trans := make(map[int]string, len(aiTrans.trans))
		for k, v := range aiTrans.trans {
			trans[k] = v
		}
		trackLang := aiTrans.trackLang
		mediaName := aiTrans.mediaName
		outPath := aiTrans.outPath
		subID := aiTrans.subID
		aiTrans.status.StylePreset = ai.StylePreset
		aiTrans.status.LayoutOrder = ai.LayoutOrder
		aiTrans.status.BilingualMode = ai.BilingualMode
		aiTrans.status.ForceStyle = ai.ForceStyle
		aiTrans.mu.Unlock()

		if doc == nil || len(trans) == 0 {
			st := aiTrans.snapshot()
			aiTrans.emitStatus()
			return st, nil
		}

		applyPreset := translate.ShouldApplyPresetStyle(doc, trackLang, ai.ForceStyle)
		assText := translate.RenderASS(doc, trans, translate.RenderOptions{
			StylePreset:   ai.StylePreset,
			LayoutOrder:   ai.LayoutOrder,
			BilingualMode: ai.BilingualMode,
			ApplyPreset:   applyPreset,
			Title:         mediaName,
			CustomStyle:   customStyleFromPrefs(ai),
		})
		if outPath == "" {
			suggested := translate.EmbySubtitleFilename(mediaName, ai.TargetLang, firstNonEmpty(trackLang, doc.DetectedSrcLang), ai.BilingualMode != translate.ModeTargetOnly, "ass")
			outPath = filepath.Join(translate.CacheDir(), suggested)
		}
		if err := translate.WriteFileAtomic(outPath, []byte(assText)); err != nil {
			return nil, bus.NewErr(bus.EInternal, "重新写入样式字幕失败: %v", err)
		}
		// 无感重载当前 AI 字幕轨并强制选中可见
		subID = mountOrReloadAISubTrack(outPath, translate.LookupStyle(ai.StylePreset).Name, subID)

		aiTrans.mu.Lock()
		aiTrans.outPath = outPath
		aiTrans.subID = subID
		aiTrans.status.OutputPath = outPath
		aiTrans.status.SubID = subID
		aiTrans.status.AppliedPreset = applyPreset
		aiTrans.status.Message = "已切换为「" + translate.LookupStyle(ai.StylePreset).Name + "」"
		st := aiTrans.status
		aiTrans.mu.Unlock()
		aiTrans.emitStatus()
		return st, nil
	})

	// exportTranslatedSub 按 Emby 规范命名导出 .ass 或 .srt 文件。
	bus.Register("player.exportTranslatedSub", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		format := strings.ToLower(strings.TrimSpace(str(a, "format")))
		if format != "srt" {
			format = "ass"
		}
		dstPath := strings.TrimSpace(str(a, "path"))

		aiTrans.mu.Lock()
		doc := aiTrans.doc
		trans := make(map[int]string, len(aiTrans.trans))
		for k, v := range aiTrans.trans {
			trans[k] = v
		}
		st := aiTrans.status
		trackLang := aiTrans.trackLang
		mediaName := aiTrans.mediaName
		aiTrans.mu.Unlock()

		if doc == nil || len(trans) == 0 {
			return nil, bus.NewErr(bus.ENotFound, "当前没有可导出的 AI 翻译字幕，请先完成翻译")
		}

		ai := config.Current().PrefsOf().AITranslateOf()
		bilingual := st.BilingualMode != translate.ModeTargetOnly
		srcLang := firstNonEmpty(trackLang, doc.DetectedSrcLang)
		suggested := translate.EmbySubtitleFilename(mediaName, ai.TargetLang, srcLang, bilingual, format)

		if dstPath == "" {
			dstPath = filepath.Join(defaultExportDir(), suggested)
		} else if info, err := os.Stat(dstPath); err == nil && info.IsDir() {
			dstPath = filepath.Join(dstPath, suggested)
		}

		var content string
		if format == "srt" {
			content = translate.RenderSRT(doc, trans, bilingual, st.LayoutOrder)
		} else {
			applyPreset := translate.ShouldApplyPresetStyle(doc, trackLang, st.ForceStyle)
			content = translate.RenderASS(doc, trans, translate.RenderOptions{
				StylePreset:   st.StylePreset,
				LayoutOrder:   st.LayoutOrder,
				BilingualMode: st.BilingualMode,
				ApplyPreset:   applyPreset,
				Title:         mediaName,
				CustomStyle:   customStyleFromPrefs(ai),
			})
		}
		if err := translate.WriteFileAtomic(dstPath, []byte(content)); err != nil {
			return nil, bus.NewErr(bus.EInternal, "导出字幕失败: %v", err)
		}
		return map[string]any{
			"path":     dstPath,
			"filename": filepath.Base(dstPath),
			"format":   format,
			"size":     len(content),
		}, nil
	})

	// openTranslatedSubFolder 在资源管理器中高亮定位当前生成的字幕文件或缓存目录。
	bus.Register("player.openTranslatedSubFolder", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		targetPath := strings.TrimSpace(str(a, "path"))
		if targetPath == "" {
			aiTrans.mu.Lock()
			targetPath = aiTrans.outPath
			aiTrans.mu.Unlock()
		}
		if targetPath == "" {
			targetPath = translate.CacheDir()
			_ = os.MkdirAll(targetPath, 0o755)
		}
		if err := revealInExplorer(targetPath); err != nil {
			return nil, bus.NewErr(bus.EInternal, "打开文件夹失败: %v", err)
		}
		return map[string]any{"opened": targetPath}, nil
	})
}

func runTranslationJob(ctx context.Context, myGen uint64, trackID int, mediaTitle string, startPos float64, cfg translate.Config) {
	isStale := func() bool {
		aiTrans.mu.Lock()
		defer aiTrans.mu.Unlock()
		return aiTrans.gen != myGen
	}
	failJob := func(msg string) {
		if isStale() {
			return
		}
		aiTrans.mu.Lock()
		aiTrans.status.State = "error"
		aiTrans.status.Message = msg
		aiTrans.cancel = nil
		aiTrans.mu.Unlock()
		aiTrans.emitStatus()
	}

	initHint := 0.0
	if startPos > 20.0 {
		initHint = startPos - 15.0
	}
	ext, err := extractSubtitleByTrackIDWithOpts(ctx, trackID, false, initHint)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return
		}
		failJob(err.Error())
		return
	}
	if isStale() || ctx.Err() != nil {
		return
	}

	doc, err := translate.ParseSubtitle(ext.Text, ext.Format)
	if err != nil {
		failJob("解析字幕失败: " + err.Error())
		return
	}

	mediaName := resolveMediaBaseName(mediaTitle)
	applyPreset := translate.ShouldApplyPresetStyle(doc, ext.TrackLang, cfg.ForceStyle)
	if applyPreset {
		translate.SplitLongCues(doc)
	}
	bilingual := cfg.BilingualMode != translate.ModeTargetOnly
	srcLang := firstNonEmpty(ext.TrackLang, doc.DetectedSrcLang)
	suggestedName := translate.EmbySubtitleFilename(mediaName, cfg.TargetLang, srcLang, bilingual, "ass")

	cacheDir := translate.CacheDir()
	_ = os.MkdirAll(cacheDir, 0o755)
	// 用 Emby 规范文件名落在缓存目录下，用户直接「打开文件夹」即可拿到规范命名文件！
	outPath := filepath.Join(cacheDir, suggestedName)
	cacheKey := translate.CacheKey(doc, cfg.TargetLang, cfg.Glossary)
	mediaKey := translate.MediaCacheKey(mediaName, srcLang, cfg.TargetLang, cfg.Glossary)
	mediaCache := translate.LoadMediaCueCache(cacheDir, mediaKey)

	// 检查本地译文哈希缓存 + 按影片维度的跨断点/回跳增量缓存
	initialTrans := map[int]string{}
	cacheHitComplete := false
	if cached, ok := translate.LoadCachedTranslations(cacheDir, cacheKey); ok {
		for k, v := range cached.Translations {
			if v != "" {
				initialTrans[k] = v
			}
		}
		cacheHitComplete = cached.Complete
	}
	if ext.Partial && !doc.HasComplexASS && len(mediaCache.Entries) > 0 {
		hydrateDocFromMediaCache(doc, initialTrans, mediaCache)
	} else {
		hydrateTransFromMediaCache(doc, initialTrans, mediaCache)
	}
	var mediaCacheMu sync.Mutex
	flushMediaCache := func(curDoc *translate.Document, snap map[int]string) {
		if curDoc == nil || curDoc.HasComplexASS {
			return
		}
		mediaCacheMu.Lock()
		defer mediaCacheMu.Unlock()
		if mediaCache.Entries == nil {
			mediaCache.Entries = map[string]translate.MediaCueEntry{}
		}
		mediaCache.TargetLang = cfg.TargetLang
		updated := false
		for _, c := range curDoc.Cues {
			if c.SkipTranslate || strings.TrimSpace(c.Text) == "" {
				continue
			}
			sig := translate.CueSignature(c)
			tr := strings.TrimSpace(snap[c.Index])
			prev, exists := mediaCache.Entries[sig]
			if !exists || (tr != "" && prev.Trans != tr) {
				mediaCache.Entries[sig] = translate.MediaCueEntry{
					StartSec:   c.StartSec,
					EndSec:     c.EndSec,
					Text:       c.Text,
					PrefixTags: c.PrefixTags,
					Trans:      tr,
				}
				updated = true
			}
		}
		if updated {
			_ = translate.SaveMediaCueCache(cacheDir, mediaKey, mediaCache)
		}
	}

	totalCues := 0
	for _, c := range doc.Cues {
		if !c.SkipTranslate && c.Text != "" {
			totalCues++
		}
	}

	aiTrans.mu.Lock()
	if aiTrans.gen != myGen {
		aiTrans.mu.Unlock()
		return
	}
	aiTrans.doc = doc
	aiTrans.sourceTrackID = ext.TrackID
	aiTrans.trackLang = ext.TrackLang
	aiTrans.mediaName = mediaName
	aiTrans.outPath = outPath
	aiTrans.status.State = "translating"
	aiTrans.status.Source = ext.Source
	aiTrans.status.Partial = ext.Partial
	aiTrans.status.CachedEndSec = ext.CachedEndSec
	aiTrans.status.TrackID = ext.TrackID
	aiTrans.status.Total = totalCues
	aiTrans.status.OutputPath = outPath
	aiTrans.status.SuggestedName = suggestedName
	aiTrans.status.AppliedPreset = applyPreset
	aiTrans.status.Message = "字幕提取完成，正在翻译当前播放段…"
	aiTrans.mu.Unlock()
	aiTrans.emitStatus()

	mountOrReload := func(curDoc *translate.Document, snap map[int]string, done, total int, partial bool, cachedEnd float64) {
		if isStale() {
			return
		}
		// 读取最新样式偏好（避免运行期间用户热切样式后被下一批次冲掉）
		aiTrans.mu.Lock()
		if aiTrans.gen != myGen {
			aiTrans.mu.Unlock()
			return
		}
		stylePreset := aiTrans.status.StylePreset
		layoutOrder := aiTrans.status.LayoutOrder
		bilingualMode := aiTrans.status.BilingualMode
		forceStyle := aiTrans.status.ForceStyle
		curSubID := aiTrans.subID
		aiTrans.mu.Unlock()

		curApplyPreset := translate.ShouldApplyPresetStyle(curDoc, ext.TrackLang, forceStyle)
		liveAI := config.Current().PrefsOf().AITranslateOf()
		assText := translate.RenderASS(curDoc, snap, translate.RenderOptions{
			StylePreset:   stylePreset,
			LayoutOrder:   layoutOrder,
			BilingualMode: bilingualMode,
			ApplyPreset:   curApplyPreset,
			Title:         mediaName,
			CustomStyle:   customStyleFromPrefs(liveAI),
		})
		if err := translate.WriteFileAtomic(outPath, []byte(assText)); err != nil {
			bus.Logf("warn", "写 AI 翻译字幕缓存失败: %v", err)
			return
		}

		curSubID = mountOrReloadAISubTrack(outPath, translate.LookupStyle(stylePreset).Name, curSubID)

		pct := 0.0
		if total > 0 {
			pct = float64(done) * 100.0 / float64(total)
			if pct > 100 {
				pct = 100
			}
		}
		aiTrans.mu.Lock()
		if aiTrans.gen != myGen {
			aiTrans.mu.Unlock()
			return
		}
		aiTrans.doc = curDoc
		aiTrans.trans = snap
		aiTrans.subID = curSubID
		aiTrans.status.SubID = curSubID
		aiTrans.status.Done = done
		aiTrans.status.Total = total
		aiTrans.status.Percent = pct
		aiTrans.status.Partial = partial
		aiTrans.status.CachedEndSec = cachedEnd
		aiTrans.status.AppliedPreset = curApplyPreset
		aiTrans.status.CanExport = len(snap) > 0
		if done < total {
			if partial {
				aiTrans.status.Message = fmt.Sprintf("翻译中（已缓冲至 %s）：%d / %d 句", formatClockSec(cachedEnd), done, total)
			} else {
				aiTrans.status.Message = fmt.Sprintf("翻译中：%d / %d 句（已挂载实时预览）", done, total)
			}
		}
		aiTrans.mu.Unlock()
		aiTrans.emitStatus()
	}

	// 命中完整缓存 -> 秒挂秒开
	if cacheHitComplete && len(initialTrans) > 0 {
		mountOrReload(doc, initialTrans, totalCues, totalCues, false, ext.CachedEndSec)
		aiTrans.mu.Lock()
		if aiTrans.gen == myGen {
			aiTrans.status.State = "done"
			aiTrans.status.Percent = 100
			aiTrans.status.Message = fmt.Sprintf("已命中本地缓存（共 %d 句，秒开）", totalCues)
			aiTrans.status.CanExport = true
			aiTrans.cancel = nil
		}
		aiTrans.mu.Unlock()
		aiTrans.emitStatus()
		return
	}

	getLivePos := func() float64 {
		p := propF("time-pos")
		if p < 0 {
			return 0
		}
		return p
	}
	res, err := translate.RunSchedule(ctx, translate.ScheduleOptions{
		Doc:          doc,
		Config:       cfg,
		MediaTitle:   mediaName,
		StartPosSec:  startPos,
		GetPosSec:    getLivePos,
		InitialTrans: initialTrans,
		OnBatchDone: func(snapshot map[int]string, done, total int, firstReady bool) {
			mountOrReload(doc, snapshot, done, total, ext.Partial, ext.CachedEndSec)
			flushMediaCache(doc, snapshot)
		},
	})
	if err != nil {
		if errors.Is(err, context.Canceled) || ctx.Err() != nil {
			// 中途取消不污染完整缓存
			return
		}
		failJob("AI 翻译失败: " + err.Error())
		return
	}
	if isStale() {
		return
	}

	allTrans := res.Translations
	if allTrans == nil {
		allTrans = map[int]string{}
	}
	// 确保最终结果已刷盘并强制挂载可见
	flushMediaCache(doc, allTrans)
	mountOrReload(doc, allTrans, res.Translated, res.Total, ext.Partial, ext.CachedEndSec)

	// 统一随缓冲 + 任意前进/回跳 Seek 跟随引擎（.strm/302 本地环形缓存局部提取模式）
	if ext.Partial && ext.Source == "cached_ffmpeg" {
		var covered []timeInterval
		if ext.CachedEndSec > ext.CachedStartSec {
			covered = mergeTimeInterval(covered, ext.CachedStartSec, ext.CachedEndSec)
		}
		ticker := time.NewTicker(2 * time.Second)
		defer ticker.Stop()

		for {
			curEnd := maxCoveredEnd(covered, ext.CachedEndSec)
			aiTrans.mu.Lock()
			if aiTrans.gen == myGen {
				aiTrans.status.State = "translating"
				aiTrans.status.Done = len(allTrans)
				aiTrans.status.Total = countTranslatableCues(doc)
				aiTrans.status.Partial = true
				aiTrans.status.CachedEndSec = curEnd
				aiTrans.status.Message = fmt.Sprintf("已翻译 %d 句（覆盖至 %s），随播放/缓冲自动续译中…", len(allTrans), formatClockSec(curEnd))
			}
			aiTrans.mu.Unlock()
			aiTrans.emitStatus()

			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
			}
			if isStale() || ctx.Err() != nil {
				return
			}

			_, spans, kind := localSource()
			if kind != "proxy" || len(spans) == 0 {
				continue
			}
			dur := propF("duration")
			curPos := getLivePos()
			tStart, tEnd, okSpan := selectCachedTimeWindow(spans, dur, curPos)
			if !okSpan {
				continue
			}

			iv, inCovered := findTimeInterval(covered, curPos)
			needExtract := false
			resumeHint := 0.0
			if !inCovered {
				// 向前或向后 Seek 到了未提取过的新时间段：直接从当前播放位置抽帧并翻译
				needExtract = true
				if curPos > tStart+20.0 {
					resumeHint = curPos - 15.0
				}
			} else if tEnd > iv.End+5.0 || (curPos > iv.End-12.0 && tEnd > iv.End+1.0) {
				// 正常顺序播放，缓冲继续向前推进：从当前已覆盖区间的末尾无缝续抽
				needExtract = true
				if iv.End > tStart+20.0 {
					resumeHint = iv.End - 15.0
				}
			}

			if !needExtract {
				if dur > 0 && len(covered) == 1 && covered[0].Start <= 5.0 && covered[0].End >= dur-5.0 && !hasUntranslatedCues(doc, allTrans) {
					ext.Partial = false
					break
				}
				if hasUntranslatedNear(doc, allTrans, curPos) {
					res2, err := translate.RunSchedule(ctx, translate.ScheduleOptions{
						Doc:          doc,
						Config:       cfg,
						MediaTitle:   mediaName,
						StartPosSec:  curPos,
						GetPosSec:    getLivePos,
						InitialTrans: allTrans,
						OnBatchDone: func(snapshot map[int]string, done, total int, firstReady bool) {
							mountOrReload(doc, snapshot, done, total, true, curEnd)
							flushMediaCache(doc, snapshot)
						},
					})
					if err == nil && res2 != nil {
						if res2.Translations != nil {
							allTrans = res2.Translations
						}
						res = res2
						flushMediaCache(doc, allTrans)
						mountOrReload(doc, allTrans, res.Translated, res.Total, true, curEnd)
					}
				}
				continue
			}

			newExt, err := extractSubtitleByTrackIDWithOpts(ctx, ext.TrackID, true, resumeHint)
			if err != nil {
				if errors.Is(err, context.Canceled) || ctx.Err() != nil {
					return
				}
				continue
			}
			if newExt.CachedEndSec > newExt.CachedStartSec {
				covered = mergeTimeInterval(covered, newExt.CachedStartSec, newExt.CachedEndSec)
			}
			curEnd = maxCoveredEnd(covered, curEnd)

			newDoc, err := translate.ParseSubtitle(newExt.Text, newExt.Format)
			if err != nil || newDoc == nil {
				continue
			}
			if applyPreset {
				translate.SplitLongCues(newDoc)
			}
			added := mergeExtractedCues(doc, allTrans, newDoc)
			if added > 0 {
				hydrateTransFromMediaCache(doc, allTrans, mediaCache)
			}

			if added > 0 || hasUntranslatedNear(doc, allTrans, curPos) {
				res2, err := translate.RunSchedule(ctx, translate.ScheduleOptions{
					Doc:          doc,
					Config:       cfg,
					MediaTitle:   mediaName,
					StartPosSec:  curPos,
					GetPosSec:    getLivePos,
					InitialTrans: allTrans,
					OnBatchDone: func(snapshot map[int]string, done, total int, firstReady bool) {
						mountOrReload(doc, snapshot, done, total, newExt.Partial, curEnd)
						flushMediaCache(doc, snapshot)
					},
				})
				if err != nil {
					if errors.Is(err, context.Canceled) || ctx.Err() != nil {
						return
					}
					bus.Logf("warn", "缓存增量续译本批失败，稍后重试: %v", err)
					continue
				}
				if res2.Translations != nil {
					allTrans = res2.Translations
				}
				res = res2
				flushMediaCache(doc, allTrans)
				mountOrReload(doc, allTrans, res.Translated, res.Total, newExt.Partial, curEnd)
			}

			if !newExt.Partial && dur > 0 && len(covered) == 1 && covered[0].Start <= 5.0 && covered[0].End >= dur-5.0 {
				ext.Partial = false
				break
			}
		}
	}

	// 全量完成才落盘完整译文缓存
	if res.Complete && !ext.Partial {
		finalKey := translate.CacheKey(doc, cfg.TargetLang, cfg.Glossary)
		_ = translate.SaveCachedTranslations(cacheDir, finalKey, translate.CachedTranslations{
			TargetLang:   cfg.TargetLang,
			TotalCues:    res.Total,
			Complete:     true,
			Translations: allTrans,
		})
	}

	msg := fmt.Sprintf("AI 翻译完成（共 %d 句）", res.Translated)
	aiTrans.mu.Lock()
	if aiTrans.gen == myGen {
		aiTrans.doc = doc
		aiTrans.trans = allTrans
		aiTrans.status.State = "done"
		aiTrans.status.Done = res.Translated
		aiTrans.status.Total = res.Total
		aiTrans.status.Percent = 100
		aiTrans.status.Partial = false
		aiTrans.status.Message = msg
		aiTrans.status.CanExport = len(allTrans) > 0
		aiTrans.cancel = nil
	}
	aiTrans.mu.Unlock()
	aiTrans.emitStatus()
}

// mountOrReloadAISubTrack 挂载或无感重载 AI 字幕轨，并确保 mpv 强制选中该轨可见。
func mountOrReloadAISubTrack(outPath, styleName string, existingSubID int) int {
	title := "AI 翻译 · " + styleName
	curID := existingSubID
	if curID <= 0 {
		curID = findSubTrackByFile(outPath)
	}
	if curID > 0 {
		if err := command("sub-reload", strconv.Itoa(curID)); err == nil {
			setProp("sid", strconv.Itoa(curID))
			return curID
		}
		// sub-reload 失败（例如 Windows 文件锁或轨道已被移除）时，卸载旧轨并重新挂载
		_ = command("sub-remove", strconv.Itoa(curID))
		curID = 0
	}
	if err := command("sub-add", outPath, "select", title); err == nil {
		if id := findSubTrackByFile(outPath); id > 0 {
			curID = id
		} else {
			curID = subIDOf("")
		}
		if curID > 0 {
			setProp("sid", strconv.Itoa(curID))
		}
	} else {
		bus.Logf("warn", "挂载 AI 翻译字幕失败: %v", err)
	}
	return curID
}

// mergeExtractedCues 将新提取出的增量字幕合并到 base 中，保留已有译文映射并返回新增句数。
func mergeExtractedCues(base *translate.Document, baseTrans map[int]string, incoming *translate.Document) int {
	if base == nil || incoming == nil || len(incoming.Cues) == 0 {
		return 0
	}
	type cueWithTrans struct {
		cue   translate.Cue
		trans string
	}
	existing := make([]cueWithTrans, 0, len(base.Cues)+len(incoming.Cues))
	for _, c := range base.Cues {
		existing = append(existing, cueWithTrans{cue: c, trans: baseTrans[c.Index]})
	}

	isDup := func(nc translate.Cue) bool {
		nt := strings.TrimSpace(nc.Text)
		for _, ex := range existing {
			if math.Abs(ex.cue.StartSec-nc.StartSec) <= 0.15 &&
				math.Abs(ex.cue.EndSec-nc.EndSec) <= 0.25 &&
				strings.TrimSpace(ex.cue.Text) == nt {
				return true
			}
		}
		return false
	}

	added := 0
	for _, nc := range incoming.Cues {
		if strings.TrimSpace(nc.Text) == "" || isDup(nc) {
			continue
		}
		existing = append(existing, cueWithTrans{cue: nc})
		added++
	}
	if added == 0 {
		return 0
	}

	sort.SliceStable(existing, func(i, j int) bool {
		if existing[i].cue.StartSec != existing[j].cue.StartSec {
			return existing[i].cue.StartSec < existing[j].cue.StartSec
		}
		return existing[i].cue.EndSec < existing[j].cue.EndSec
	})

	newCues := make([]translate.Cue, len(existing))
	for k := range baseTrans {
		delete(baseTrans, k)
	}
	for i, item := range existing {
		item.cue.Index = i + 1
		newCues[i] = item.cue
		if item.trans != "" {
			baseTrans[item.cue.Index] = item.trans
		}
	}
	base.Cues = newCues
	return added
}

func customStyleFromPrefs(p config.AITranslatePrefs) *translate.CustomStyle {
	c := p.Clamped()
	return &translate.CustomStyle{
		OrigFont:     c.CustomOrigFont,
		TransFont:    c.CustomTransFont,
		OrigSize:     c.CustomOrigSize,
		TransSize:    c.CustomTransSize,
		LineGap:      c.CustomLineGap,
		OrigColor:    c.CustomOrigColor,
		OrigOutline:  c.CustomOrigOutline,
		TransColor:   c.CustomTransColor,
		TransOutline: c.CustomTransOutline,
	}
}

type timeInterval struct {
	Start float64
	End   float64
}

func mergeTimeInterval(list []timeInterval, s, e float64) []timeInterval {
	if e <= s {
		return list
	}
	list = append(list, timeInterval{Start: s, End: e})
	sort.Slice(list, func(i, j int) bool {
		if list[i].Start != list[j].Start {
			return list[i].Start < list[j].Start
		}
		return list[i].End < list[j].End
	})
	merged := make([]timeInterval, 0, len(list))
	for _, iv := range list {
		if len(merged) == 0 || iv.Start > merged[len(merged)-1].End+2.0 {
			merged = append(merged, iv)
		} else if iv.End > merged[len(merged)-1].End {
			merged[len(merged)-1].End = iv.End
		}
	}
	return merged
}

func findTimeInterval(list []timeInterval, pos float64) (timeInterval, bool) {
	for _, iv := range list {
		if pos >= iv.Start-2.0 && pos <= iv.End+2.0 {
			return iv, true
		}
	}
	return timeInterval{}, false
}

func maxCoveredEnd(list []timeInterval, fallback float64) float64 {
	best := fallback
	for _, iv := range list {
		if iv.End > best {
			best = iv.End
		}
	}
	return best
}

func hydrateTransFromMediaCache(doc *translate.Document, trans map[int]string, cache *translate.MediaCueCache) {
	if doc == nil || cache == nil || len(cache.Entries) == 0 {
		return
	}
	for _, c := range doc.Cues {
		if c.SkipTranslate || strings.TrimSpace(c.Text) == "" || trans[c.Index] != "" {
			continue
		}
		if e, ok := cache.Entries[translate.CueSignature(c)]; ok && strings.TrimSpace(e.Trans) != "" {
			trans[c.Index] = e.Trans
		}
	}
}

func hydrateDocFromMediaCache(doc *translate.Document, trans map[int]string, cache *translate.MediaCueCache) {
	if doc == nil || cache == nil || len(cache.Entries) == 0 {
		return
	}
	hydrateTransFromMediaCache(doc, trans, cache)
	cachedDoc := &translate.Document{
		Format:          doc.Format,
		DetectedSrcLang: doc.DetectedSrcLang,
		Cues:            make([]translate.Cue, 0, len(cache.Entries)),
	}
	for _, e := range cache.Entries {
		if strings.TrimSpace(e.Text) == "" || strings.TrimSpace(e.Trans) == "" {
			continue
		}
		cachedDoc.Cues = append(cachedDoc.Cues, translate.Cue{
			StartSec:   e.StartSec,
			EndSec:     e.EndSec,
			Text:       e.Text,
			RawText:    e.Text,
			PrefixTags: e.PrefixTags,
		})
	}
	if len(cachedDoc.Cues) == 0 {
		return
	}
	mergeExtractedCues(doc, trans, cachedDoc)
	hydrateTransFromMediaCache(doc, trans, cache)
}

func hasUntranslatedCues(doc *translate.Document, trans map[int]string) bool {
	if doc == nil {
		return false
	}
	for _, c := range doc.Cues {
		if !c.SkipTranslate && strings.TrimSpace(c.Text) != "" && trans[c.Index] == "" {
			return true
		}
	}
	return false
}

func hasUntranslatedNear(doc *translate.Document, trans map[int]string, pos float64) bool {
	if doc == nil {
		return false
	}
	for _, c := range doc.Cues {
		if c.SkipTranslate || strings.TrimSpace(c.Text) == "" || trans[c.Index] != "" {
			continue
		}
		if c.EndSec >= pos-5.0 && c.StartSec <= pos+90.0 {
			return true
		}
	}
	return false
}

func countTranslatableCues(doc *translate.Document) int {
	if doc == nil {
		return 0
	}
	n := 0
	for _, c := range doc.Cues {
		if !c.SkipTranslate && strings.TrimSpace(c.Text) != "" {
			n++
		}
	}
	return n
}

func formatClockSec(sec float64) string {
	if sec < 0 {
		sec = 0
	}
	total := int(sec)
	h := total / 3600
	m := (total % 3600) / 60
	s := total % 60
	if h > 0 {
		return fmt.Sprintf("%d:%02d:%02d", h, m, s)
	}
	return fmt.Sprintf("%02d:%02d", m, s)
}

func resolveMediaBaseName(explicitTitle string) string {
	if t := Current(); t != nil && strings.TrimSpace(t.SourceName) != "" {
		return strings.TrimSpace(t.SourceName)
	}
	if explicitTitle != "" {
		return explicitTitle
	}
	playURLMu.Lock()
	p := playURL
	playURLMu.Unlock()
	if p != "" && !strings.Contains(p, "://") {
		return filepath.Base(p)
	}
	if mt := strings.TrimSpace(Prop("media-title")); mt != "" {
		return mt
	}
	return "subtitle"
}

func defaultExportDir() string {
	home, err := os.UserHomeDir()
	if err == nil && home != "" {
		dl := filepath.Join(home, "Downloads")
		if st, err := os.Stat(dl); err == nil && st.IsDir() {
			return dl
		}
		return home
	}
	return translate.CacheDir()
}

func revealInExplorer(p string) error {
	clean := filepath.Clean(p)
	info, err := os.Stat(clean)
	isFile := err == nil && !info.IsDir()

	switch runtime.GOOS {
	case "windows":
		if isFile {
			return exec.Command("explorer.exe", "/select,"+clean).Start()
		}
		return exec.Command("explorer.exe", clean).Start()
	case "darwin":
		if isFile {
			return exec.Command("open", "-R", clean).Start()
		}
		return exec.Command("open", clean).Start()
	default:
		dir := clean
		if isFile {
			dir = filepath.Dir(clean)
		}
		return exec.Command("xdg-open", dir).Start()
	}
}
