package uhd

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"linplayer/core/config"
	"linplayer/core/danmaku"
	"linplayer/core/emby"
	"linplayer/core/paths"
)

func TestSyncDanmuSource_NoTokenPersistedAndCleansLegacy(t *testing.T) {
	paths.SetRoot(t.TempDir())
	c, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	// 模拟旧版本遗留在 config.json 中的 uhd-builtin 持久化条目
	legacy := []danmaku.SourceConfig{
		{ID: "uhd-builtin", Name: "UHDNow 官方弹幕", APIURL: "https://uhd.example/api/v1/danmu/OLD_SECRET", AuthType: danmaku.AuthNone},
		{ID: "custom-1", Name: "自建源", APIURL: "https://dm.example", AuthType: danmaku.AuthNone},
	}
	raw, _ := json.Marshal(legacy)
	c.DanmakuSources = raw
	if err := c.Save(); err != nil {
		t.Fatal(err)
	}

	acc := &config.Account{
		Server: "https://uhd.example",
		Token:  "NEW_SECRET_TOKEN",
	}
	acc.SetRestValue("source_kind", "uhd")

	urlGot := SyncDanmuSource(acc)
	if !strings.Contains(urlGot, "/api/v1/danmu/NEW_SECRET_TOKEN") {
		t.Fatalf("SyncDanmuSource 应返回运行时 URL，实得: %q", urlGot)
	}

	// 从磁盘重新加载，确认 uhd-builtin 已被清理且未把新 Token 落盘
	reloaded, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(reloaded.DanmakuSources), "uhd-builtin") ||
		strings.Contains(string(reloaded.DanmakuSources), "NEW_SECRET_TOKEN") ||
		strings.Contains(string(reloaded.DanmakuSources), "OLD_SECRET") {
		t.Fatalf("config.json 不应持久化 uhd-builtin 或 Token，实得: %s", string(reloaded.DanmakuSources))
	}
	if !strings.Contains(string(reloaded.DanmakuSources), "custom-1") {
		t.Fatalf("应保留用户自定义弹幕源 custom-1，实得: %s", string(reloaded.DanmakuSources))
	}
}

func TestClockOffset_UnhideCalibrated(t *testing.T) {
	paths.SetRoot(t.TempDir())
	_, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}

	// 测试 1：服务端时钟比本机快 1 小时（+3600s）
	skew := time.Hour
	var lastPlayedAt string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// 显式写入模拟的服务端 Date 头
		w.Header().Set("Date", time.Now().Add(skew).UTC().Format(http.TimeFormat))
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprintf(w, `{"ok":true,"data":{"resume":[{"item_type":"episode","item_id":"ep-1","media_id":"tv-1","title":"第1集","series_title":"剧A","duration":1800,"position_ms":600000,"progress_pct":33,"last_played_at":%q}],"next_up":[]}}`, lastPlayedAt)
	}))
	defer srv.Close()

	ad := &Adapter{
		client:       NewClient(),
		meta:         map[string]itemMeta{},
		cursors:      map[string]map[int]string{},
		genreNames:   map[string][]string{},
		clockOffsets: map[string]int64{},
	}
	sess := &emby.Session{Server: srv.URL, Token: "tok", UserID: "u1", SourceKind: "uhd"}
	ctx := context.Background()

	// 先隐藏 ep-1（隐藏时间为本机 now）
	emby.SetHiddenResume(sess, "ep-1", "tv-1", true)

	// 服务端时间比本机快 1 小时，但该次观看实际发生在隐藏前 10 秒：
	// 若无时钟偏移校准，raw unix (now+3590) > hiddenAt+5 会误解除隐藏！
	lastPlayedAt = time.Now().Add(skew - 10*time.Second).UTC().Format(time.RFC3339)
	if _, err := ad.Resume(ctx, sess, 20); err != nil {
		t.Fatal(err)
	}
	if _, hidden := emby.HiddenResumeAt(sess, "ep-1", "tv-1"); !hidden {
		t.Fatal("服务端时钟快 1h 且播放在隐藏前 10s，不应误解除隐藏")
	}

	// 清除 states 缓存，模拟在隐藏后 20 秒重新播放：必须正确解除隐藏
	ad.invalidateStatesCache()
	lastPlayedAt = time.Now().Add(skew + 20*time.Second).UTC().Format(time.RFC3339)
	if _, err := ad.Resume(ctx, sess, 20); err != nil {
		t.Fatal(err)
	}
	if _, hidden := emby.HiddenResumeAt(sess, "ep-1", "tv-1"); hidden {
		t.Fatal("播放在隐藏后 20s，应正确解除隐藏")
	}

	// 测试 2：服务端时钟比本机慢 1 小时（-3600s）
	skew = -time.Hour
	emby.SetHiddenResume(sess, "ep-1", "tv-1", true)
	ad.invalidateStatesCache()
	lastPlayedAt = time.Now().Add(skew + 20*time.Second).UTC().Format(time.RFC3339)
	if _, err := ad.Resume(ctx, sess, 20); err != nil {
		t.Fatal(err)
	}
	if _, hidden := emby.HiddenResumeAt(sess, "ep-1", "tv-1"); hidden {
		t.Fatal("服务端时钟慢 1h 且播放在隐藏后 20s，校准后应正确解除隐藏")
	}
}
