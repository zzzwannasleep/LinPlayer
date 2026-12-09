package translate

import (
	"context"
	"errors"
	"fmt"
	"sync"
)

// BatchConfig 分片调度参数。
type BatchConfig struct {
	MaxItemsPerBatch int // 默认 20 句/批
	MaxCharsPerBatch int // 默认 1800 字符/批
	ContextLines     int // 滑窗上下文行数，默认 4（SPEC: 3~5 句）
}

func (b BatchConfig) normalized() BatchConfig {
	if b.MaxItemsPerBatch <= 0 {
		b.MaxItemsPerBatch = 20
	}
	if b.MaxCharsPerBatch <= 0 {
		b.MaxCharsPerBatch = 1800
	}
	if b.ContextLines <= 0 {
		b.ContextLines = 4
	}
	return b
}

// ScheduleOptions 调度器执行参数。
type ScheduleOptions struct {
	Doc          *Document
	Config       Config
	MediaTitle   string
	StartPosSec  float64        // 初始播放进度（秒），优先翻译此处及后 2 片
	GetPosSec    func() float64 // 可选实时播放进度读取，用于在并发翻译途中响应前进/回跳 Seek
	MaxEndSec    float64        // >0 时只翻译 StartSec <= MaxEndSec 的区间（流量友好，尊重本地已缓存范围）
	InitialTrans map[int]string
	Batch        BatchConfig
	Client       *Client
	// OnBatchDone 每完成一个分片即回调（已持有最新完整译文快照拷贝、已完成数、总待翻数、是否首屏就绪）。
	OnBatchDone func(snapshot map[int]string, done, total int, firstReady bool)
}

// ScheduleResult 调度执行汇总。
type ScheduleResult struct {
	Translations map[int]string
	Translated   int
	Total        int
	Complete     bool // 所有文档内可翻译条目均已翻完（不含被 MaxEndSec 截断或被取消）
}

type cueBatch struct {
	orderIndex int // 原始时间顺序编号
	cues       []Cue
	startSec   float64
	endSec     float64
}

// RunSchedule 执行「按播放位置优先 + 缓冲窗口受限 + 并发推进」的翻译调度。
//
// 优先级队列：
//   - P0：包含 StartPosSec 的分片及其后 2 片（先串行或高优并发产出首屏，2~3 秒出字）；
//   - P1：P0 之后在 MaxEndSec 窗口内的其余分片（按时间顺序并发推进）；
//   - P2：StartPosSec 之前的历史分片（最后补齐）。
func RunSchedule(ctx context.Context, opt ScheduleOptions) (*ScheduleResult, error) {
	if opt.Doc == nil || len(opt.Doc.Cues) == 0 {
		return nil, fmt.Errorf("字幕文档为空")
	}
	cfg := opt.Config.Normalized()
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	client := opt.Client
	if client == nil {
		client = NewClient()
	}
	bc := opt.Batch.normalized()

	// 初始化已译表
	mu := sync.Mutex{}
	trans := make(map[int]string, len(opt.InitialTrans))
	for k, v := range opt.InitialTrans {
		if v != "" {
			trans[k] = v
		}
	}

	// 收集需要翻译的条目（跳过 SkipTranslate 与已译条目，并受 MaxEndSec 窗口限制）
	totalTranslatable := 0
	var pending []Cue
	for _, c := range opt.Doc.Cues {
		if c.SkipTranslate || c.Text == "" {
			continue
		}
		if opt.MaxEndSec > 0 && c.StartSec > opt.MaxEndSec {
			continue
		}
		totalTranslatable++
		if trans[c.Index] == "" {
			pending = append(pending, c)
		}
	}

	alreadyDone := totalTranslatable - len(pending)
	if len(pending) == 0 {
		snap := copyMap(trans)
		if opt.OnBatchDone != nil {
			opt.OnBatchDone(snap, totalTranslatable, totalTranslatable, true)
		}
		return &ScheduleResult{
			Translations: snap,
			Translated:   totalTranslatable,
			Total:        totalTranslatable,
			Complete:     opt.MaxEndSec <= 0,
		}, nil
	}

	batches := splitIntoBatches(pending, bc)
	ordered := prioritizeBatches(batches, opt.StartPosSec)

	// 预建 cue Index -> 所在 doc.Cues 下标，方便提取前 3~5 句滑窗上下文
	cuePos := make(map[int]int, len(opt.Doc.Cues))
	for i, c := range opt.Doc.Cues {
		cuePos[c.Index] = i
	}

	// P0 首片优先立刻翻译，保证 2~3 秒首屏出字并挂载
	doneCount := alreadyDone
	firstTriggered := false
	emitUpdate := func() {
		if opt.OnBatchDone == nil {
			return
		}
		mu.Lock()
		snap := copyMap(trans)
		d := doneCount
		first := !firstTriggered
		firstTriggered = true
		mu.Unlock()
		opt.OnBatchDone(snap, d, totalTranslatable, first)
	}

	runOne := func(b cueBatch) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		mu.Lock()
		ctxLines := collectContext(opt.Doc.Cues, cuePos[b.cues[0].Index], trans, bc.ContextLines)
		mu.Unlock()

		items := make([]BatchItem, 0, len(b.cues))
		for _, c := range b.cues {
			items = append(items, BatchItem{ID: c.Index, Text: c.Text})
		}
		got, err := client.TranslateBatch(ctx, cfg, BatchRequest{
			MediaTitle: opt.MediaTitle,
			TargetLang: cfg.TargetLang,
			Glossary:   cfg.Glossary,
			Context:    ctxLines,
			Items:      items,
		})
		if err != nil {
			return err
		}
		mu.Lock()
		for id, text := range got {
			if trans[id] == "" {
				doneCount++
			}
			trans[id] = text
		}
		mu.Unlock()
		emitUpdate()
		return nil
	}

	// 先同步跑第 1 批（当前播放位置所在片），确保首屏最快出字且随后批次能吃到上下文
	if err := runOne(ordered[0]); err != nil {
		return &ScheduleResult{
			Translations: copyMap(trans),
			Translated:   doneCount,
			Total:        totalTranslatable,
			Complete:     false,
		}, err
	}

	// 剩余分片按实时播放位置动态调度并发推进（支持播放中任意前进/回跳 Seek）
	rest := ordered[1:]
	if len(rest) > 0 {
		runCtx, cancel := context.WithCancel(ctx)
		defer cancel()

		remaining := append([]cueBatch(nil), rest...)
		var queueMu sync.Mutex
		popNext := func() (cueBatch, bool) {
			pos := opt.StartPosSec
			if opt.GetPosSec != nil {
				if p := opt.GetPosSec(); p >= 0 {
					pos = p
				}
			}
			queueMu.Lock()
			defer queueMu.Unlock()
			if len(remaining) == 0 {
				return cueBatch{}, false
			}
			pick := 0
			if pos > 0 && len(remaining) > 1 {
				// 优先找包含 pos 或在 pos 之后最近的分片；若均在 pos 之前，取离 pos 最近的
				bestIdx := -1
				for i, b := range remaining {
					if b.endSec >= pos-2.0 {
						if bestIdx < 0 || b.startSec < remaining[bestIdx].startSec {
							bestIdx = i
						}
					}
				}
				if bestIdx < 0 {
					bestDist := 1e18
					for i, b := range remaining {
						d := pos - b.endSec
						if d < 0 {
							d = -d
						}
						if d < bestDist {
							bestDist = d
							bestIdx = i
						}
					}
				}
				if bestIdx >= 0 {
					pick = bestIdx
				}
			}
			b := remaining[pick]
			remaining = append(remaining[:pick], remaining[pick+1:]...)
			return b, true
		}

		workers := cfg.Concurrency
		if workers > len(rest) {
			workers = len(rest)
		}
		var (
			wg       sync.WaitGroup
			errOnce  sync.Once
			firstErr error
		)
		for i := 0; i < workers; i++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				for {
					if runCtx.Err() != nil {
						return
					}
					b, ok := popNext()
					if !ok {
						return
					}
					if err := runOne(b); err != nil {
						errOnce.Do(func() {
							firstErr = err
							cancel()
						})
						return
					}
				}
			}()
		}
		wg.Wait()
		if firstErr != nil {
			// 如果是外部主动取消，返回 context.Canceled
			if errors.Is(ctx.Err(), context.Canceled) {
				firstErr = ctx.Err()
			}
			return &ScheduleResult{
				Translations: copyMap(trans),
				Translated:   doneCount,
				Total:        totalTranslatable,
				Complete:     false,
			}, firstErr
		}
	}

	complete := opt.MaxEndSec <= 0 && doneCount >= totalTranslatable
	return &ScheduleResult{
		Translations: copyMap(trans),
		Translated:   doneCount,
		Total:        totalTranslatable,
		Complete:     complete,
	}, nil
}

func splitIntoBatches(cues []Cue, bc BatchConfig) []cueBatch {
	var out []cueBatch
	var cur []Cue
	curChars := 0
	flush := func() {
		if len(cur) == 0 {
			return
		}
		out = append(out, cueBatch{
			orderIndex: len(out),
			cues:       cur,
			startSec:   cur[0].StartSec,
			endSec:     cur[len(cur)-1].EndSec,
		})
		cur = nil
		curChars = 0
	}
	for _, c := range cues {
		clen := len([]rune(c.Text))
		if len(cur) > 0 && (len(cur) >= bc.MaxItemsPerBatch || curChars+clen > bc.MaxCharsPerBatch) {
			flush()
		}
		cur = append(cur, c)
		curChars += clen
	}
	flush()
	return out
}

// prioritizeBatches 以 startPosSec 为中心重排分片：
// [当前分片, 当前+1, 当前+2, 后续分片..., 之前分片...]
func prioritizeBatches(batches []cueBatch, startPosSec float64) []cueBatch {
	if len(batches) <= 1 || startPosSec <= 0 {
		return batches
	}
	pivot := 0
	for i, b := range batches {
		if b.endSec >= startPosSec {
			pivot = i
			break
		}
		pivot = i
	}
	out := make([]cueBatch, 0, len(batches))
	out = append(out, batches[pivot:]...)
	out = append(out, batches[:pivot]...)
	return out
}

func collectContext(all []Cue, startIdx int, trans map[int]string, maxLines int) []ContextLine {
	if startIdx <= 0 || maxLines <= 0 {
		return nil
	}
	var rev []ContextLine
	for i := startIdx - 1; i >= 0 && len(rev) < maxLines; i-- {
		c := all[i]
		if c.SkipTranslate || c.Text == "" {
			continue
		}
		rev = append(rev, ContextLine{
			Orig:  c.Text,
			Trans: trans[c.Index],
		})
	}
	// 反转为时间正序
	for i, j := 0, len(rev)-1; i < j; i, j = i+1, j-1 {
		rev[i], rev[j] = rev[j], rev[i]
	}
	return rev
}

func copyMap(src map[int]string) map[int]string {
	dst := make(map[int]string, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}
