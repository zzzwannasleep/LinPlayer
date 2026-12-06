package httpx

import (
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

// originCooldown 记录同一 origin（scheme://host[:port]）触发 HTTP 429 后的退避截止时间。
// Emby JSON API、本地图片代理（localserve）与预取代理（prefetch）共用同一份状态，
// 任何一条通路撞到 429 时，其它通路立即熔断，避免继续轰炸同一台反代/WAF。
var (
	cooldownMu    sync.Mutex
	cooldownUntil = map[string]time.Time{}
)

// OriginOf 提取 URL 的归一化 origin（scheme://host[:port]）。解析失败则退回小写去尾斜杠。
func OriginOf(raw string) string {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return ""
	}
	u, err := url.Parse(raw)
	if err == nil && u.Scheme != "" && u.Host != "" {
		return strings.ToLower(u.Scheme) + "://" + strings.ToLower(u.Host)
	}
	return strings.TrimRight(strings.ToLower(raw), "/")
}

// ParseRetryAfter 解析 HTTP Retry-After（秒数或 HTTP 日期），结果夹在 [5s, 120s]。
func ParseRetryAfter(h string, defWait time.Duration) time.Duration {
	if defWait <= 0 {
		defWait = 15 * time.Second
	}
	h = strings.TrimSpace(h)
	if h == "" {
		return defWait
	}
	if secs, err := strconv.Atoi(h); err == nil && secs > 0 {
		return clampCooldown(time.Duration(secs) * time.Second)
	}
	if t, err := http.ParseTime(h); err == nil {
		return clampCooldown(time.Until(t))
	}
	return defWait
}

func clampCooldown(d time.Duration) time.Duration {
	if d < 5*time.Second {
		return 5 * time.Second
	}
	if d > 120*time.Second {
		return 120 * time.Second
	}
	return d
}

// RecordCooldown 登记某 origin 收到 HTTP 429，返回本次退避时长。
func RecordCooldown(rawURL, retryAfterHeader string, defWait time.Duration) time.Duration {
	wait := ParseRetryAfter(retryAfterHeader, defWait)
	origin := OriginOf(rawURL)
	if origin == "" {
		return wait
	}
	until := time.Now().Add(wait)
	cooldownMu.Lock()
	if prev, ok := cooldownUntil[origin]; !ok || until.After(prev) {
		cooldownUntil[origin] = until
	}
	cooldownMu.Unlock()
	return wait
}

// CooldownRemaining 返回某 origin 剩余的 429 冷却时长；0 表示未处于限流冷却。
func CooldownRemaining(rawURL string) time.Duration {
	origin := OriginOf(rawURL)
	if origin == "" {
		return 0
	}
	cooldownMu.Lock()
	defer cooldownMu.Unlock()
	until, ok := cooldownUntil[origin]
	if !ok {
		return 0
	}
	rem := time.Until(until)
	if rem <= 0 {
		delete(cooldownUntil, origin)
		return 0
	}
	return rem
}

// ClearCooldown 清除某 origin 的冷却状态（仅测试用）。
func ClearCooldown(rawURL string) {
	origin := OriginOf(rawURL)
	if origin == "" {
		return
	}
	cooldownMu.Lock()
	delete(cooldownUntil, origin)
	cooldownMu.Unlock()
}
