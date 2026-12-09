package emby

import (
	"context"
	"fmt"
	"io"
	"math"
	"net/http"
	"sync"
	"time"

	"linplayer/core/httpx"
)

// 单 origin 主动流控参数：防止切页、媒体库分面、聚合搜索或日历匹配瞬时并发打穿服主 WAF / 反代限流。
const (
	// maxOriginConcurrency 同一台 Emby 服务器同时在途的 API 请求上限。
	maxOriginConcurrency = 3
	// defaultOriginPace 同一台 Emby 服务器相邻两次 API 请求的最小发包间隔。
	defaultOriginPace = 70 * time.Millisecond
)

type originGate struct {
	sem  chan struct{}
	mu   sync.Mutex
	next time.Time
}

var (
	gateMu    sync.Mutex
	gates     = map[string]*originGate{}
	originPac = defaultOriginPace
)

func gateFor(server string) *originGate {
	origin := httpx.OriginOf(server)
	if origin == "" {
		origin = server
	}
	gateMu.Lock()
	defer gateMu.Unlock()
	g, ok := gates[origin]
	if !ok {
		g = &originGate{sem: make(chan struct{}, maxOriginConcurrency)}
		gates[origin] = g
	}
	return g
}

// acquireGate 按 origin 申请并发槽并平滑节拍。若该 origin 已处于 429 冷却窗口则直接熔断返回错误。
func acquireGate(ctx context.Context, server string) (func(), error) {
	if rem := RateLimitRemaining(server); rem > 0 {
		return nil, cooldownErr(rem)
	}
	g := gateFor(server)
	select {
	case g.sem <- struct{}{}:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	release := func() { <-g.sem }

	// 排队等到槽位后再查一次冷却，防止排队期间其他请求已经撞上 429
	if rem := RateLimitRemaining(server); rem > 0 {
		release()
		return nil, cooldownErr(rem)
	}

	pace := originPac
	if pace > 0 {
		var wait time.Duration
		g.mu.Lock()
		now := time.Now()
		if now.Before(g.next) {
			wait = g.next.Sub(now)
			g.next = g.next.Add(pace)
		} else {
			g.next = now.Add(pace)
		}
		g.mu.Unlock()
		if wait > 0 {
			timer := time.NewTimer(wait)
			select {
			case <-timer.C:
			case <-ctx.Done():
				timer.Stop()
				release()
				return nil, ctx.Err()
			}
			if rem := RateLimitRemaining(server); rem > 0 {
				release()
				return nil, cooldownErr(rem)
			}
		}
	}
	return release, nil
}

// do 统一执行 Emby HTTP 请求：单 origin 限流 + 429 冷却预检 + 429 响应自动登记与熔断。
func (c *Client) do(req *http.Request, server string) (*http.Response, error) {
	if server == "" && req.URL != nil {
		server = req.URL.String()
	}
	release, err := acquireGate(req.Context(), server)
	if err != nil {
		return nil, err
	}
	defer release()

	resp, err := c.HTTP.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode == http.StatusTooManyRequests {
		retryAfter := resp.Header.Get("Retry-After")
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		_ = resp.Body.Close()
		return nil, rateLimitErr(server, retryAfter)
	}
	httpx.ResetCooldownStreak(server)
	return resp, nil
}

// RecordRateLimit 登记某台服务器触发了 HTTP 429，并返回本次退避时长。
// 与 localserve / prefetch 共用 httpx.RecordCooldown，任何一路 429 都会同步暂停其他通路。
func RecordRateLimit(server, retryAfterHeader string) time.Duration {
	return httpx.RecordCooldown(server, retryAfterHeader, 15*time.Second)
}

// RateLimitRemaining 返回某台服务器剩余的 429 冷却时长。
func RateLimitRemaining(server string) time.Duration {
	return httpx.CooldownRemaining(server)
}

// IsRateLimited 返回某台服务器当前是否处于 429 限流退避窗口内。
func IsRateLimited(server string) bool {
	return httpx.CooldownRemaining(server) > 0
}

func cooldownErr(rem time.Duration) error {
	secs := int(math.Ceil(rem.Seconds()))
	if secs < 1 {
		secs = 1
	}
	return &StatusError{
		Status:  http.StatusTooManyRequests,
		What:    "请求",
		Message: fmt.Sprintf("服务器请求过于频繁（HTTP 429 限流），已暂停后台请求，请 %d 秒后重试", secs),
	}
}

// rateLimitErr 统一构造带状态码 429 与退避秒数的人话限流错误。
func rateLimitErr(server, retryAfterHeader string) error {
	wait := RecordRateLimit(server, retryAfterHeader)
	return cooldownErr(wait)
}
