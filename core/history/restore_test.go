package history

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"linplayer/core/config"
	"linplayer/core/emby"
)

func i64(v int64) *int64 { return &v }

// ★★ 服务器上已经有同等或更靠后的进度时,**不要回写** —— 只更新本地的匹配信息。
//
// 无脑回写的后果是把用户在这台服务器上看到的更靠后的进度**倒回去**。
// 那是恢复功能能造成的最严重的伤害:它本来是来救进度的。
func TestRestoreAction_服务器更靠后时不回写(t *testing.T) {
	rec := Record{Played: false, LastPositionTicks: 100 * TicksPerSec}
	// 服务器已经播到 500 秒 —— 比本地靠后
	ahead := Candidate{ID: "x", PositionTicks: 500 * TicksPerSec}
	if got := RestoreAction(rec, ahead, ConfStrong); got != ActionUpdateOnly {
		t.Fatalf("服务器更靠后却判成 %v —— 会把用户的进度倒回去", got)
	}
	// 服务器什么都没有 —— 该恢复
	behind := Candidate{ID: "x"}
	if got := RestoreAction(rec, behind, ConfStrong); got != ActionAuto {
		t.Fatalf("强匹配 + 服务器没进度,应当自动恢复,实得 %v", got)
	}
}

// ★★ 只有**强匹配**才自动写。
//
// 可能匹配交给用户确认,弱匹配 / 不匹配直接放过 —— 自动写弱匹配的后果是
// 把进度写到另一部片上,而且看起来一切正常。
func TestRestoreAction_按置信度分流(t *testing.T) {
	rec := Record{Played: true}
	item := Candidate{ID: "x"}
	cases := map[Confidence]Action{
		ConfStrong:   ActionAuto,
		ConfPossible: ActionPrompt,
		ConfWeak:     ActionIgnore,
		ConfNone:     ActionIgnore,
	}
	for conf, want := range cases {
		if got := RestoreAction(rec, item, conf); got != want {
			t.Fatalf("置信度 %v 应当 %v,实得 %v", conf, want, got)
		}
	}
}

// ★ 已看完 → 标记已看;有进度 → 上报三连;都没有 → 无可写(**不是失败**)。
func TestRestoreWrite(t *testing.T) {
	if k, _ := RestoreWrite(Record{Played: true, LastPositionTicks: 5}); k != WriteMarkPlayed {
		t.Fatalf("已看完应当标记已看,实得 %v", k)
	}
	k, ticks := RestoreWrite(Record{LastPositionTicks: 123})
	if k != WriteProgress || ticks != 123 {
		t.Fatalf("有进度应当上报进度,实得 %v/%d", k, ticks)
	}
	if k, _ := RestoreWrite(Record{}); k != WriteNothing {
		t.Fatalf("没看完也没进度,应当无可写,实得 %v", k)
	}
}

// ★★ 兜底只对「本地已看完」成立,而且必须有时长。
//
// 兜底的做法是「定位到片尾再 stopped,让服务器自己判已看」——
// 对一条只看了一半的记录这么干,等于把它标成看完了。
func TestRestoreFallbackTicks(t *testing.T) {
	item := Candidate{RunTimeTicks: i64(9000)}
	if got, ok := RestoreFallbackTicks(Record{Played: true}, item); !ok || got != 9000 {
		t.Fatalf("已看完 + 条目带时长,应当拿条目的时长,实得 %d/%v", got, ok)
	}
	// 条目没时长时退回记录自己记的
	if got, ok := RestoreFallbackTicks(Record{Played: true, RunTimeTicks: i64(7000)}, Candidate{}); !ok || got != 7000 {
		t.Fatalf("应当退回记录里的时长,实得 %d/%v", got, ok)
	}
	// ★ 没看完的**绝不能**兜底 —— 那会把它标成看完
	if _, ok := RestoreFallbackTicks(Record{Played: false, RunTimeTicks: i64(7000)}, item); ok {
		t.Fatal("没看完的记录不该走兜底 —— 会被标成看完了")
	}
	// 两边都没有时长 → 没法兜底
	if _, ok := RestoreFallbackTicks(Record{Played: true}, Candidate{}); ok {
		t.Fatal("拿不到时长时没法兜底")
	}
}

// S-6：ScanRestorePage 支持 offset/limit 分页与 truncated/next_offset/total_records 返回，上限 50。
func TestScanRestorePage_PaginationAndTruncation(t *testing.T) {
	var itemHits atomic.Int64
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.URL.Path, "/Users/u1/Items/") {
			itemHits.Add(1)
			parts := strings.Split(r.URL.Path, "/")
			id := parts[len(parts)-1]
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"Id":       id,
				"Name":     "Movie " + id,
				"Type":     "Movie",
				"RunTimeTicks": 1000 * TicksPerSec,
				"ProviderIds":  map[string]string{"Tmdb": id},
				"UserData": map[string]any{
					"PlaybackPositionTicks": 0,
					"Played":                false,
				},
			})
			return
		}
		if strings.Contains(r.URL.Path, "/PlayedItems/") && r.Method == http.MethodPost {
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer srv.Close()

	s := newStore(t)
	scope := ScopeKey(srv.URL, "u1")
	yes := true
	for i := 1; i <= 18; i++ {
		id := fmt.Sprintf("%d", i)
		s.Capture(CaptureOpts{
			ScopeKey: scope,
			Candidate: Candidate{
				ID: id, Type: "Movie", Name: "Movie " + id, TmdbID: sp(id),
				RunTimeTicks: i64(1000 * TicksPerSec),
			},
			ForcePlayed: &yes, Force: true,
		})
	}

	sess := &emby.Session{Server: srv.URL, Token: "tok", UserID: "u1", DeviceID: "dev"}
	client := emby.NewClient("test")

	p1 := ScanRestorePage(context.Background(), client, sess, s, scope, 0, 5)
	if p1.TotalRecords != 18 || p1.Offset != 0 || p1.NextOffset != 5 || !p1.Truncated || p1.Scanned != 5 || p1.AutoRestored != 5 || p1.UpdatedRecords != 5 {
		t.Fatalf("第一页分页报告不对: %+v", p1)
	}
	if len(p1.Errors) != 0 {
		t.Fatalf("不应有错误: %+v", p1.Errors)
	}

	pLast := ScanRestorePage(context.Background(), client, sess, s, scope, 15, 5)
	if pLast.TotalRecords != 18 || pLast.Offset != 15 || pLast.NextOffset != 18 || pLast.Truncated || pLast.Scanned != 3 {
		t.Fatalf("尾页分页报告不对: %+v", pLast)
	}

	if off, lim := clampRestorePage(-3, 999); off != 0 || lim != MaxScanRecordsLimit {
		t.Fatalf("clampRestorePage(-3, 999) = (%d,%d), want (0,%d)", off, lim, MaxScanRecordsLimit)
	}
}

// S-6：emby.watchHistoryList 装饰字段 server_name / removed。
func TestDecorateRecords_ServerName(t *testing.T) {
	oldCfg := config.Current()
	_ = oldCfg
	recs := []Record{
		{RecordID: "1", ScopeKey: "https://unknown-removed.example:u1", Title: "Gone"},
	}
	out := decorateRecords(recs)
	if len(out) != 1 || out[0].ServerName != "已移除服务器" || !out[0].Removed {
		t.Fatalf("已移除服务器应回落文案并置 removed=true, 实得 %+v", out)
	}
}
