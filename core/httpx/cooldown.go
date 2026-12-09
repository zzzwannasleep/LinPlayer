package httpx

import (
	"math/rand/v2"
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
	cooldownMu     sync.Mutex
	cooldownUntil  = map[string]time.Time{}
	cooldownStreak = map[string]int{}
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
// 若响应携带有效 Retry-After，则优先按 Retry-After 退避；否则按连续 429 次数做指数退避 + 半抖动（上限 60s）。
func RecordCooldown(rawURL, retryAfterHeader string, defWait time.Duration) time.Duration {
	if defWait <= 0 {
		defWait = 15 * time.Second
	}
	origin := OriginOf(rawURL)
	cooldownMu.Lock()
	defer cooldownMu.Unlock()

	streak := 1
	if origin != "" {
		streak = cooldownStreak[origin] + 1
		if streak > 6 {
			streak = 6
		}
		cooldownStreak[origin] = streak
	}

	var wait time.Duration
	if strings.TrimSpace(retryAfterHeader) != "" {
		wait = ParseRetryAfter(retryAfterHeader, defWait)
	} else {
		exp := defWait << (streak - 1)
		if exp > 60*time.Second || exp <= 0 {
			exp = 60 * time.Second
		}
		half := exp / 2
		if half > 0 {
			wait = half + time.Duration(rand.Int64N(int64(half)+1))
		} else {
			wait = exp
		}
		if wait < 5*time.Second {
			wait = 5 * time.Second
		}
	}

	if origin == "" {
		return wait
	}
	until := time.Now().Add(wait)
	if prev, ok := cooldownUntil[origin]; !ok || until.After(prev) {
		cooldownUntil[origin] = until
	}
	return wait
}

// ResetCooldownStreak 在某 origin 成功返回非 429 响应后重置连续限流计数。
func ResetCooldownStreak(rawURL string) {
	origin := OriginOf(rawURL)
	if origin == "" {
		return
	}
	cooldownMu.Lock()
	delete(cooldownStreak, origin)
	cooldownMu.Unlock()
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
