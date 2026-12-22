package plugin

// 应用事件的**来源**(SPEC 9.1 的事件那一节,D94)。
//
// 两路来源:
//   · 播放类由核心层自己的 `player.status` / `player.reportExternalState` 推导 ——
//     状态机在这儿,壳不该也推一遍;
//   · 导航、服务器切换、前后台由壳报(`plugin.appEvent`):只有壳知道用户在哪一页。
//
// ☠ 推导要**按状态变化发**,不是按 status 到达发:status 是周期推送的,
//   照发的话 player.pause 每秒来好几条,插件那边的 scrobble 会把上游打爆。

import (
	"context"
	"encoding/json"
	"math"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/plugin/rt"
)

type playerItemMeta struct {
	title      string
	seriesName string
	season     float64
	episode    float64
}

type playerSnapshot struct {
	itemID       string
	position     float64 // 最后有效位置（仅在 itemID 非空且 >= 0 时更新）
	duration     float64 // 最后有效时长（> 0 时更新）
	paused       bool
	eof          bool
	endEmitted   bool   // 本次播放会话是否已发出过 player.end
	endedForItem string // 已发出过 player.end 的条目 ID（严格防双发）
	buffering    bool
	started      bool
	meta         playerItemMeta
}

type playerStatusInput struct {
	ItemID     string  `json:"item_id"`
	Position   float64 `json:"position"`
	Duration   float64 `json:"duration"`
	Paused     *bool   `json:"paused"`
	Playing    *bool   `json:"playing"`
	EOF        bool    `json:"eof"`
	Buffering  bool    `json:"buffering"`
	Event      string  `json:"event"`
	Title      string  `json:"title"`
	SeriesName string  `json:"series_name"`
	Season     float64 `json:"season"`
	Episode    float64 `json:"episode"`
	Engine     string  `json:"engine"`
	Error      string  `json:"error"`
}

type pendingPlayerEvent struct {
	name      string
	itemID    string
	position  float64
	duration  float64
	paused    bool
	reason    string
	buffering bool
	meta      playerItemMeta
	isBufOnly bool
}

const (
	playerEvQueueCap = 64
	playerEvTimeout  = 5 * time.Second
)

type playerEventTask struct {
	ev      pendingPlayerEvent
	barrier chan struct{} // 仅用于测试重置时等待已入队事件派发完毕
}

var (
	evMu            sync.Mutex
	evLast          playerSnapshot
	playerEvOnce    sync.Once
	playerEvCh      chan playerEventTask
	playerEvStarted bool
)

func ensurePlayerEventWorker() chan playerEventTask {
	playerEvOnce.Do(func() {
		ch := make(chan playerEventTask, playerEvQueueCap)
		evMu.Lock()
		playerEvCh = ch
		playerEvStarted = true
		evMu.Unlock()
		go runPlayerEventWorker(ch)
	})
	return playerEvCh
}

func runPlayerEventWorker(ch <-chan playerEventTask) {
	for task := range ch {
		if task.barrier != nil {
			close(task.barrier)
			continue
		}
		dispatchPendingPlayerEvent(task.ev)
	}
}

func enqueuePlayerEvent(ev pendingPlayerEvent) {
	ch := ensurePlayerEventWorker()
	select {
	case ch <- playerEventTask{ev: ev}:
	default:
		// 队列已满时丢弃，绝不阻塞 pumpStatus / bus.Tap 调用线程
		bus.Logf("warn", "插件播放事件异步队列已满，丢弃 %s(%s)", ev.name, ev.itemID)
	}
}

func dispatchPendingPlayerEvent(ev pendingPlayerEvent) {
	if ev.isBufOnly {
		rt.EmitAppEvent(ev.name, map[string]any{"buffering": ev.buffering})
		return
	}
	payload := buildNowPlayingWithTimeout(ev, playerEvTimeout)
	payload["paused"] = ev.paused
	if ev.reason != "" {
		payload["reason"] = ev.reason
	}
	rt.EmitAppEvent(ev.name, payload)
}

func buildNowPlayingWithTimeout(ev pendingPlayerEvent, timeout time.Duration) map[string]any {
	done := make(chan map[string]any, 1)
	go func() {
		done <- buildNowPlaying(ev.itemID, ev.position, ev.duration, ev.meta)
	}()
	t := time.NewTimer(timeout)
	defer t.Stop()
	select {
	case payload := <-done:
		return payload
	case <-t.C:
		return fallbackNowPlaying(ev)
	}
}

func fallbackNowPlaying(ev pendingPlayerEvent) map[string]any {
	item := map[string]any{
		"id":    ev.itemID,
		"kind":  "movie",
		"title": ev.meta.title,
	}
	if ev.meta.seriesName != "" {
		item["seriesName"] = ev.meta.seriesName
	}
	if ev.meta.season > 0 {
		item["seasonNo"] = ev.meta.season
	}
	if ev.meta.episode > 0 {
		item["episodeNo"] = ev.meta.episode
	}
	return map[string]any{
		"item":        item,
		"positionSec": ev.position,
		"durationSec": ev.duration,
	}
}

func resetPlayerEventsForTest() {
	evMu.Lock()
	evLast = playerSnapshot{}
	started := playerEvStarted
	ch := playerEvCh
	evMu.Unlock()
	if started && ch != nil {
		b := make(chan struct{})
		select {
		case ch <- playerEventTask{barrier: b}:
			select {
			case <-b:
			case <-time.After(time.Second):
			}
		default:
		}
	}
}

func isValidPos(v float64) bool {
	return !math.IsNaN(v) && !math.IsInf(v, 0) && v >= 0
}

func isValidDur(v float64) bool {
	return !math.IsNaN(v) && !math.IsInf(v, 0) && v > 0
}

func mergeMeta(base, incoming playerItemMeta) playerItemMeta {
	out := base
	if incoming.title != "" {
		out.title = incoming.title
	}
	if incoming.seriesName != "" {
		out.seriesName = incoming.seriesName
	}
	if incoming.season > 0 {
		out.season = incoming.season
	}
	if incoming.episode > 0 {
		out.episode = incoming.episode
	}
	return out
}

func buildNowPlaying(itemID string, pos, dur float64, meta playerItemMeta) map[string]any {
	np := nowPlaying(itemID, pos, dur)
	if item, ok := np["item"].(map[string]any); ok {
		// 拷贝一份 item map 再补齐元数据，避免直接改写 npCache 内的共享 map 导致并发读写竞态。
		cloned := make(map[string]any, len(item)+4)
		for k, v := range item {
			cloned[k] = v
		}
		if meta.title != "" && strOf(cloned["title"]) == "" {
			cloned["title"] = meta.title
		}
		if meta.seriesName != "" && strOf(cloned["seriesName"]) == "" {
			cloned["seriesName"] = meta.seriesName
		}
		if meta.season > 0 {
			if _, has := cloned["seasonNo"]; !has {
				cloned["seasonNo"] = meta.season
			}
		}
		if meta.episode > 0 {
			if _, has := cloned["episodeNo"]; !has {
				cloned["episodeNo"] = meta.episode
			}
		}
		np["item"] = cloned
	}
	return np
}

// onPlayerStatus 由 core/commands 把 `player.status` 事件转进来。
func onPlayerStatus(raw json.RawMessage) {
	var s playerStatusInput
	if json.Unmarshal(raw, &s) != nil {
		return
	}
	applyPlayerStatus(s)
}

func applyPlayerStatus(s playerStatusInput) {
	evName := strings.ToLower(strings.TrimSpace(s.Event))
	hasPaused := s.Paused != nil
	paused := false
	if s.Paused != nil {
		paused = *s.Paused
	}
	if s.Playing != nil && (evName == "" || evName == "status" || evName == "seek" || evName == "eof") {
		paused = !*s.Playing
		hasPaused = true
	}
	eof := s.EOF
	isStop := false
	switch evName {
	case "pause":
		paused = true
		hasPaused = true
	case "resume", "start":
		paused = false
		hasPaused = true
	case "eof":
		eof = true
	case "stop":
		isStop = true
	case "episode_change":
		eof = false
	}

	inMeta := playerItemMeta{
		title:      strings.TrimSpace(s.Title),
		seriesName: strings.TrimSpace(s.SeriesName),
		season:     s.Season,
		episode:    s.Episode,
	}

	var pending []pendingPlayerEvent

	evMu.Lock()
	prev := evLast
	now := playerSnapshot{}

	switch {
	case isStop:
		now.started = false
		now.itemID = ""
	case s.ItemID != "":
		now.started = true
		now.itemID = s.ItemID
	case eof && prev.started:
		// 外部内核发 event="eof" 且未重复传 item_id 时，沿用当前在播条目
		now.started = true
		now.itemID = prev.itemID
	default:
		now.started = false
		now.itemID = ""
	}

	switch {
	case now.started && !prev.started:
		// 起播
		if isValidPos(s.Position) {
			now.position = s.Position
		}
		if isValidDur(s.Duration) {
			now.duration = s.Duration
		}
		now.paused = paused
		now.eof = eof
		now.buffering = s.Buffering
		now.endEmitted = false
		now.endedForItem = ""
		now.meta = inMeta
		pending = append(pending, pendingPlayerEvent{
			name:     "player.start",
			itemID:   now.itemID,
			position: now.position,
			duration: now.duration,
			paused:   now.paused,
			meta:     now.meta,
		})
		if now.eof {
			endPos := now.position
			if now.duration > endPos {
				endPos = now.duration
			}
			now.endEmitted = true
			now.endedForItem = now.itemID
			pending = append(pending, pendingPlayerEvent{
				name:     "player.end",
				itemID:   now.itemID,
				position: endPos,
				duration: now.duration,
				paused:   now.paused,
				reason:   "eof",
				meta:     now.meta,
			})
		}

	case now.started && prev.started && now.itemID != prev.itemID:
		// 切集：先对上一集补发 player.end（带上一集最后有效位置），再发 player.episodeChange
		if !(prev.endEmitted && prev.endedForItem == prev.itemID) {
			pending = append(pending, pendingPlayerEvent{
				name:     "player.end",
				itemID:   prev.itemID,
				position: prev.position,
				duration: prev.duration,
				paused:   prev.paused,
				reason:   "switch",
				meta:     prev.meta,
			})
		}
		if isValidPos(s.Position) {
			now.position = s.Position
		}
		if isValidDur(s.Duration) {
			now.duration = s.Duration
		}
		now.paused = paused
		now.eof = eof
		now.buffering = s.Buffering
		now.endEmitted = false
		now.endedForItem = ""
		now.meta = inMeta
		pending = append(pending, pendingPlayerEvent{
			name:     "player.episodeChange",
			itemID:   now.itemID,
			position: now.position,
			duration: now.duration,
			paused:   now.paused,
			meta:     now.meta,
		})

	case !now.started && prev.started:
		// 停播：若当前条目已发过 player.end（例如自然播完 EOF 后关播放器），严禁双发
		now.endEmitted = prev.endEmitted
		now.endedForItem = prev.endedForItem
		if !(prev.endEmitted && prev.endedForItem == prev.itemID) {
			endPos := prev.position
			// 若停播帧明确携带了同条目的有效正位置，或此前未记录过位置，则采纳；
			// 停播瞬间归零（s.Position == 0）时保留 prev.position，避免恒算 0%。
			if isValidPos(s.Position) && s.Position > 0 && (s.ItemID == prev.itemID || prev.position == 0) {
				endPos = s.Position
			}
			endDur := prev.duration
			if endDur <= 0 && isValidDur(s.Duration) {
				endDur = s.Duration
			}
			reason := "stop"
			if prev.eof {
				reason = "eof"
			}
			now.endEmitted = true
			now.endedForItem = prev.itemID
			pending = append(pending, pendingPlayerEvent{
				name:     "player.end",
				itemID:   prev.itemID,
				position: endPos,
				duration: endDur,
				paused:   prev.paused,
				reason:   reason,
				meta:     prev.meta,
			})
		}

	case now.started && prev.started && now.itemID == prev.itemID:
		// 同条目状态更新
		now.position = prev.position
		if isValidPos(s.Position) {
			// EOF 帧若瞬间把 position 归零，则保留上一帧有效位置
			if !(eof && s.Position == 0 && prev.position > 0) {
				now.position = s.Position
			}
		}
		now.duration = prev.duration
		if isValidDur(s.Duration) {
			now.duration = s.Duration
		}
		now.paused = prev.paused
		if hasPaused {
			now.paused = paused
		}
		now.eof = eof
		now.buffering = s.Buffering
		now.endEmitted = prev.endEmitted
		now.endedForItem = prev.endedForItem
		now.meta = mergeMeta(prev.meta, inMeta)

		if now.paused != prev.paused && !(now.eof && !prev.eof) {
			name := "player.resume"
			if now.paused {
				name = "player.pause"
			}
			pending = append(pending, pendingPlayerEvent{
				name:     name,
				itemID:   now.itemID,
				position: now.position,
				duration: now.duration,
				paused:   now.paused,
				meta:     now.meta,
			})
		}
		if now.eof && !prev.eof && !(prev.endEmitted && prev.endedForItem == now.itemID) {
			eofPos := now.position
			if now.duration > eofPos {
				eofPos = now.duration
			}
			now.endEmitted = true
			now.endedForItem = now.itemID
			pending = append(pending, pendingPlayerEvent{
				name:     "player.end",
				itemID:   now.itemID,
				position: eofPos,
				duration: now.duration,
				paused:   now.paused,
				reason:   "eof",
				meta:     now.meta,
			})
		}
		if now.buffering != prev.buffering {
			pending = append(pending, pendingPlayerEvent{
				name:      "player.buffering",
				buffering: now.buffering,
				isBufOnly: true,
			})
		}
	}

	evLast = now
	evMu.Unlock()

	for _, ev := range pending {
		enqueuePlayerEvent(ev)
	}
}

func registerEvents() {
	// 壳报的那几路(导航、服务器、前后台):只有壳知道用户在哪一页。
	bus.Register("plugin.appEvent", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		name, _ := a["name"].(string)
		if name == "" {
			return nil, bus.NewErr(bus.EInvalid, "缺少 name")
		}
		rt.EmitAppEvent(name, a["data"])
		return nil, nil
	})
	// 外部播放内核（如 Android ExoPlayer）状态与生命周期上报，统一喂入同一状态机。
	bus.Register("player.reportExternalState", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		b, err := json.Marshal(a)
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "参数序列化失败: %v", err)
		}
		var s playerStatusInput
		if err := json.Unmarshal(b, &s); err != nil {
			return nil, bus.NewErr(bus.EInvalid, "参数格式错误: %v", err)
		}
		applyPlayerStatus(s)
		return map[string]any{"ok": true}, nil
	})
}

// ObservePlayerStatus 由 core/commands 在注册完之后挂上。
//
// 走 bus 的事件旁路而不是 import core/player:那边的状态机在包内,
// 直接调等于再开一条不受它管的路(和 player 命名空间同一条理由)。
func ObservePlayerStatus() func(name string, data json.RawMessage) {
	return func(name string, data json.RawMessage) {
		if name == "player.status" {
			onPlayerStatus(data)
		}
	}
}
