package emby

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"linplayer/core/httpx"
)

func TestResolveStreamHTTP429SetsRateLimitCooldown(t *testing.T) {
	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		w.Header().Set("Retry-After", "25")
		w.WriteHeader(http.StatusTooManyRequests)
	}))
	defer srv.Close()

	httpx.ClearCooldown(srv.URL)

	c := NewClient("LinPlayer-Test")
	c.HTTP = srv.Client()
	sess := &Session{Server: srv.URL, Token: "t", UserID: "u1", DeviceID: "d1"}
	_, err := c.ResolveStream(context.Background(), sess, "mv-1", "", "")
	if err == nil {
		t.Fatal("期望 429 返回错误, 实得 nil")
	}
	if StatusOf(err) != http.StatusTooManyRequests {
		t.Fatalf("429 应返回 StatusError(429) 以免误判为网络断开, 实得 StatusOf=%d, err=%v", StatusOf(err), err)
	}
	if !strings.Contains(err.Error(), "429") || !strings.Contains(err.Error(), "25") {
		t.Fatalf("429 错误信息应含状态码与退避秒数, 实得: %v", err)
	}
	if !IsRateLimited(srv.URL) {
		t.Fatal("429 后 IsRateLimited 应为 true 以熔断后台预加载")
	}
	// 处于冷却窗口时，后续请求必须本地直接熔断，不再打向服务器
	_, err2 := c.Search(context.Background(), sess, "test", nil, 10, "")
	if StatusOf(err2) != http.StatusTooManyRequests {
		t.Fatalf("冷却窗口内请求应直接熔断返回 429, 实得: %v", err2)
	}
	if hits.Load() != 1 {
		t.Fatalf("冷却期内不应再向服务器发请求, 实际命中 %d 次", hits.Load())
	}
	httpx.ClearCooldown(srv.URL)
}

func TestEmbyPageLimitStrictlyAtMost99(t *testing.T) {
	if ServerPageCap <= 0 || ServerPageCap > 99 {
		t.Fatalf("ServerPageCap 必须 <= 99 兼容限流/404 服, 实得 %d", ServerPageCap)
	}
	if heroMaxFetch <= 0 || heroMaxFetch > 99 {
		t.Fatalf("heroMaxFetch 必须 <= 99, 实得 %d", heroMaxFetch)
	}
	if got := clampLimit(200, 50); got > 99 {
		t.Fatalf("clampLimit(200) 不得超过 99, 实得 %d", got)
	}
	if got := clampLimit(0, 50); got != 50 {
		t.Fatalf("clampLimit(0, 50) 应返回默认值 50, 实得 %d", got)
	}
}
