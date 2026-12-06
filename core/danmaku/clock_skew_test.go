package danmaku

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"
)

func TestDanmakuClockSkewCalibrationAndRetry(t *testing.T) {
	clockOffsetSec.Store(0)
	defer clockOffsetSec.Store(0)

	// 模拟服务端时钟比本机快 10 分钟，只接受偏移 ±30 秒内的 X-Timestamp 签名。
	serverNow := time.Now().UTC().Add(10 * time.Minute)
	calls := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		w.Header().Set("Date", serverNow.Format(http.TimeFormat))
		ts, _ := strconv.ParseInt(r.Header.Get("X-Timestamp"), 10, 64)
		diff := ts - serverNow.Unix()
		if diff < -30 || diff > 30 {
			w.WriteHeader(http.StatusForbidden)
			_, _ = w.Write([]byte(`{"errorCode":403,"errorMessage":"timestamp expired"}`))
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"animes": []any{
				map[string]any{"animeId": 100, "animeTitle": "时钟校准测试番"},
			},
		})
	}))
	defer srv.Close()

	cfg := &SourceConfig{
		ID:        "test-sig",
		Name:      "测试签名源",
		APIURL:    srv.URL,
		AuthType:  AuthSignature,
		AppID:     "demo-app",
		AppSecret: "demo-secret",
	}
	got, err := cfg.SearchAnime(context.Background(), "时钟校准")
	if err != nil {
		t.Fatalf("期望校准时钟后自动重试成功, 实得错误: %v", err)
	}
	if calls != 2 {
		t.Fatalf("期望首请求触发校准 + 二次重试共 2 次请求, 实得 %d", calls)
	}
	if len(got) != 1 || got[0].AnimeTitle != "时钟校准测试番" {
		t.Fatalf("返回结果不符合预期: %+v", got)
	}
}
