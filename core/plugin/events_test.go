package plugin

import (
	"context"
	"encoding/json"
	"sync"
	"testing"
	"time"

	"linplayer/core/bus"
	"linplayer/core/paths"
	"linplayer/core/plugin/rt"
)

type capturedAppEvent struct {
	Name string         `json:"name"`
	Data map[string]any `json:"data"`
}

func startEventCapture(t *testing.T) func() []capturedAppEvent {
	t.Helper()
	paths.SetRoot(t.TempDir())
	r, err := rt.New(rt.Options{
		ID:      "test/evcap",
		Version: "1.0.0",
		PkgDir:  t.TempDir(),
		DataDir: t.TempDir(),
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(r.Close)

	src := `
		const { definePlugin, events } = ` + rt.SDKGlobal + `;
		globalThis.__evs = [];
		const names = ['player.start', 'player.pause', 'player.resume', 'player.buffering', 'player.end', 'player.episodeChange'];
		for (const n of names) {
			events.on(n, (data) => { globalThis.__evs.push({ name: n, data }); });
		}
		definePlugin({
			commands: {
				drain() {
					const out = globalThis.__evs;
					globalThis.__evs = [];
					return out;
				}
			}
		});
	`
	if _, err := r.Eval(context.Background(), rt.BudgetData, "cap.js", src); err != nil {
		t.Fatalf("加载事件采集插件失败: %v", err)
	}

	return func() []capturedAppEvent {
		// 等待投递到事件循环里的回调执行完成
		time.Sleep(40 * time.Millisecond)
		raw, err := r.Invoke(context.Background(), time.Second, "commands.drain", nil, map[string]any{})
		if err != nil {
			t.Fatalf("读取采集事件失败: %v", err)
		}
		var out []capturedAppEvent
		if err := json.Unmarshal(raw, &out); err != nil {
			t.Fatalf("解析采集事件失败: %v (%s)", err, string(raw))
		}
		return out
	}
}

func sendStatus(t *testing.T, v map[string]any) {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	onPlayerStatus(b)
}

func eventPos(ev capturedAppEvent) float64 {
	v, _ := ev.Data["positionSec"].(float64)
	return v
}

func eventDur(ev capturedAppEvent) float64 {
	v, _ := ev.Data["durationSec"].(float64)
	return v
}

func eventItemID(ev capturedAppEvent) string {
	item, _ := ev.Data["item"].(map[string]any)
	id, _ := item["id"].(string)
	return id
}

func TestPluginEvents_NoDoubleEndAndKeepLastPos(t *testing.T) {
	resetPlayerEventsForTest()
	t.Cleanup(resetPlayerEventsForTest)
	drain := startEventCapture(t)

	// 1. 起播 -> 播放到 600/1200 -> 停播瞬间归零：player.end 必须保留最后有效位置 600
	sendStatus(t, map[string]any{"item_id": "m-1", "position": 10, "duration": 1200, "paused": false})
	sendStatus(t, map[string]any{"item_id": "m-1", "position": 600, "duration": 1200, "paused": false})
	sendStatus(t, map[string]any{"item_id": "", "position": 0, "duration": 0, "paused": false})

	evs := drain()
	if len(evs) != 2 {
		t.Fatalf("停播场景期望 2 条事件 (start, end)，实际 %d: %+v", len(evs), evs)
	}
	if evs[0].Name != "player.start" || evs[1].Name != "player.end" {
		t.Fatalf("停播事件顺序异常: %+v", evs)
	}
	if eventPos(evs[1]) != 600 || eventDur(evs[1]) != 1200 || evs[1].Data["reason"] != "stop" {
		t.Fatalf("停播 player.end 未保留最后有效位置: %+v", evs[1])
	}

	// 2. 自然播完 EOF -> 再关播放器(!started)：绝不能发第二次 0% 的 player.end
	sendStatus(t, map[string]any{"item_id": "m-2", "position": 100, "duration": 1000, "paused": false})
	sendStatus(t, map[string]any{"item_id": "m-2", "position": 980, "duration": 1000, "paused": false})
	sendStatus(t, map[string]any{"item_id": "m-2", "position": 0, "duration": 1000, "eof": true})
	sendStatus(t, map[string]any{"item_id": "", "position": 0, "duration": 0, "eof": false})

	evs = drain()
	endCount := 0
	for _, ev := range evs {
		if ev.Name == "player.end" {
			endCount++
			if eventPos(ev) != 1000 || ev.Data["reason"] != "eof" {
				t.Fatalf("EOF player.end 载荷异常: %+v", ev)
			}
		}
	}
	if endCount != 1 {
		t.Fatalf("EOF -> stop 只能发出 1 次 player.end，实际 %d 次: %+v", endCount, evs)
	}

	// 3. 切集：先对上一集补发 player.end（带最后有效位置），再发 player.episodeChange
	sendStatus(t, map[string]any{"item_id": "ep-1", "position": 500, "duration": 1400, "paused": false})
	sendStatus(t, map[string]any{"item_id": "ep-2", "position": 0, "duration": 1500, "paused": false})

	evs = drain()
	if len(evs) != 3 {
		t.Fatalf("切集场景期望 3 条事件 (start, end, episodeChange)，实际 %d: %+v", len(evs), evs)
	}
	if evs[1].Name != "player.end" || eventItemID(evs[1]) != "ep-1" || eventPos(evs[1]) != 500 || evs[1].Data["reason"] != "switch" {
		t.Fatalf("切集未正确补发上一集 player.end: %+v", evs[1])
	}
	if evs[2].Name != "player.episodeChange" || eventItemID(evs[2]) != "ep-2" {
		t.Fatalf("切集未发出新集 player.episodeChange: %+v", evs[2])
	}

	// 4. 播放中主动 seek 到 0 秒后停播，应上报 0 而不是旧位置
	sendStatus(t, map[string]any{"item_id": "ep-2", "position": 300, "duration": 1500, "paused": false})
	sendStatus(t, map[string]any{"item_id": "ep-2", "position": 0, "duration": 1500, "paused": false})
	sendStatus(t, map[string]any{"item_id": "", "position": 0, "duration": 0})
	evs = drain()
	if len(evs) == 0 || evs[len(evs)-1].Name != "player.end" || eventPos(evs[len(evs)-1]) != 0 {
		t.Fatalf("主动 seek 到 0 秒停播应上报 0: %+v", evs)
	}
}

var testRegisterEventsOnce sync.Once

func ensureEventsRegistered() {
	testRegisterEventsOnce.Do(func() {
		found := false
		for _, c := range bus.Commands() {
			if c == "player.reportExternalState" {
				found = true
				break
			}
		}
		if !found {
			registerEvents()
		}
	})
}

func TestPluginEvents_ReportExternalState(t *testing.T) {
	ensureEventsRegistered()
	resetPlayerEventsForTest()
	t.Cleanup(resetPlayerEventsForTest)
	drain := startEventCapture(t)

	// 外部内核起播（带 title/series_name/season/episode）
	if _, err := bus.Invoke(context.Background(), "player.reportExternalState", map[string]any{
		"engine":      "exo",
		"event":       "start",
		"item_id":     "exo-101",
		"title":       "第 1 集",
		"series_name": "测试番剧",
		"season":      1,
		"episode":     1,
		"position":    5,
		"duration":    1440,
		"playing":     true,
	}); err != nil {
		t.Fatalf("reportExternalState start 失败: %v", err)
	}

	// 暂停（playing=false）
	if _, err := bus.Invoke(context.Background(), "player.reportExternalState", map[string]any{
		"engine":   "exo",
		"event":    "pause",
		"item_id":  "exo-101",
		"position": 420,
		"duration": 1440,
		"playing":  false,
	}); err != nil {
		t.Fatalf("reportExternalState pause 失败: %v", err)
	}

	// EOF 后再 stop（防双发）
	if _, err := bus.Invoke(context.Background(), "player.reportExternalState", map[string]any{
		"engine":   "exo",
		"event":    "eof",
		"item_id":  "exo-101",
		"position": 1438,
		"duration": 1440,
	}); err != nil {
		t.Fatalf("reportExternalState eof 失败: %v", err)
	}
	if _, err := bus.Invoke(context.Background(), "player.reportExternalState", map[string]any{
		"engine":   "exo",
		"event":    "stop",
		"item_id":  "",
		"position": 0,
		"duration": 0,
	}); err != nil {
		t.Fatalf("reportExternalState stop 失败: %v", err)
	}

	evs := drain()
	if len(evs) != 3 {
		t.Fatalf("期望 3 条事件 (start, pause, end)，实际 %d: %+v", len(evs), evs)
	}
	if evs[0].Name != "player.start" {
		t.Fatalf("首条应为 player.start: %+v", evs[0])
	}
	item, _ := evs[0].Data["item"].(map[string]any)
	if item["title"] != "第 1 集" || item["seriesName"] != "测试番剧" {
		t.Fatalf("元数据透传缺失: %+v", item)
	}
	if evs[1].Name != "player.pause" || eventPos(evs[1]) != 420 {
		t.Fatalf("pause 事件异常: %+v", evs[1])
	}
	if evs[2].Name != "player.end" || eventPos(evs[2]) != 1440 || evs[2].Data["reason"] != "eof" {
		t.Fatalf("end 事件异常: %+v", evs[2])
	}
}
