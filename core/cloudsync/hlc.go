package cloudsync

import (
	"fmt"
	"strconv"
	"strings"
	"sync"
	"time"
)

const maxHLCCounter uint32 = 9999

// HLC 表示一个混合逻辑时钟戳（SPEC §4.4）："<wall_ms_13d>:<counter_4d>:<device_id_short>"。
type HLC struct {
	WallMs   int64
	Counter  uint32
	DeviceID string
}

// ShortDeviceID 将任意设备 ID 规范化为简短安全的 HLC 节点标识（不含冒号与空白）。
func ShortDeviceID(deviceID string) string {
	var b strings.Builder
	for _, r := range strings.TrimSpace(deviceID) {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_' {
			b.WriteRune(r)
			if b.Len() >= 12 {
				break
			}
		}
	}
	if b.Len() == 0 {
		return "dev"
	}
	return strings.ToLower(b.String())
}

// Format 将 HLC 格式化为可字典序全序比较的标准字符串。
func (h HLC) Format() string {
	dev := ShortDeviceID(h.DeviceID)
	wall := h.WallMs
	if wall < 0 {
		wall = 0
	}
	return fmt.Sprintf("%013d:%04d:%s", wall, h.Counter, dev)
}

// ParseHLC 解析标准 HLC 字符串。
func ParseHLC(s string) (HLC, error) {
	parts := strings.SplitN(strings.TrimSpace(s), ":", 3)
	if len(parts) != 3 {
		return HLC{}, fmt.Errorf("非法 HLC 格式: %q", s)
	}
	wall, err := strconv.ParseInt(parts[0], 10, 64)
	if err != nil || wall < 0 {
		return HLC{}, fmt.Errorf("非法 HLC 物理时间: %q", s)
	}
	cnt, err := strconv.ParseUint(parts[1], 10, 32)
	if err != nil {
		return HLC{}, fmt.Errorf("非法 HLC 逻辑计数: %q", s)
	}
	dev := ShortDeviceID(parts[2])
	return HLC{WallMs: wall, Counter: uint32(cnt), DeviceID: dev}, nil
}

// CompareHLC 对两个 HLC 字符串进行严格全序比较：
// 返回 -1 (a < b)、0 (a == b)、+1 (a > b)。
// 比较顺序：物理毫秒 → 逻辑计数 → 设备 ID。
func CompareHLC(a, b string) int {
	ha, erra := ParseHLC(a)
	hb, errb := ParseHLC(b)
	if erra != nil && errb != nil {
		return strings.Compare(a, b)
	}
	if erra != nil {
		return -1
	}
	if errb != nil {
		return 1
	}
	if ha.WallMs != hb.WallMs {
		if ha.WallMs < hb.WallMs {
			return -1
		}
		return 1
	}
	if ha.Counter != hb.Counter {
		if ha.Counter < hb.Counter {
			return -1
		}
		return 1
	}
	return strings.Compare(ha.DeviceID, hb.DeviceID)
}

// MaxHLC 返回两个 HLC 字符串中较大的一个。
func MaxHLC(a, b string) string {
	if CompareHLC(a, b) >= 0 {
		return a
	}
	return b
}

// Clock 维护当前设备的线程安全混合逻辑时钟。
type Clock struct {
	mu       sync.Mutex
	wallMs   int64
	counter  uint32
	deviceID string
	nowFn    func() int64
}

// NewClock 创建一个新的 HLC 时钟实例。
func NewClock(deviceID string) *Clock {
	return &Clock{
		deviceID: ShortDeviceID(deviceID),
		nowFn:    func() int64 { return time.Now().UnixMilli() },
	}
}

// SetNowFunc 允许测试注入可控物理时钟。
func (c *Clock) SetNowFunc(fn func() int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if fn != nil {
		c.nowFn = fn
	}
}

// SetDeviceID 更新时钟的节点标识。
func (c *Clock) SetDeviceID(deviceID string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.deviceID = ShortDeviceID(deviceID)
}

// Current 返回最近一次推进的 HLC 字符串（空表示尚未生成过）。
func (c *Clock) Current() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.wallMs == 0 && c.counter == 0 {
		return ""
	}
	return (HLC{WallMs: c.wallMs, Counter: c.counter, DeviceID: c.deviceID}).Format()
}

// Restore 在启动时恢复已持久化的 HLC 下界。
func (c *Clock) Restore(raw string) {
	h, err := ParseHLC(raw)
	if err != nil {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if h.WallMs > c.wallMs || (h.WallMs == c.wallMs && h.Counter > c.counter) {
		c.wallMs = h.WallMs
		c.counter = h.Counter
	}
}

// Now 推进并返回严格单调递增的新 HLC 字符串。
func (c *Clock) Now() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	phys := c.nowFn()
	if phys > c.wallMs {
		c.wallMs = phys
		c.counter = 0
	} else {
		c.bumpLocked()
	}
	return (HLC{WallMs: c.wallMs, Counter: c.counter, DeviceID: c.deviceID}).Format()
}

// Observe 在收到远端 HLC 后推进本地时钟，保证因果序。
func (c *Clock) Observe(remote string) string {
	r, err := ParseHLC(remote)
	if err != nil {
		return c.Now()
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	phys := c.nowFn()
	maxW := phys
	if c.wallMs > maxW {
		maxW = c.wallMs
	}
	if r.WallMs > maxW {
		maxW = r.WallMs
	}
	switch {
	case maxW == c.wallMs && maxW == r.WallMs:
		if r.Counter > c.counter {
			c.counter = r.Counter
		}
		c.bumpLocked()
	case maxW == c.wallMs:
		c.bumpLocked()
	case maxW == r.WallMs:
		c.wallMs = r.WallMs
		c.counter = r.Counter
		c.bumpLocked()
	default:
		c.wallMs = maxW
		c.counter = 0
	}
	return (HLC{WallMs: c.wallMs, Counter: c.counter, DeviceID: c.deviceID}).Format()
}

func (c *Clock) bumpLocked() {
	if c.counter >= maxHLCCounter {
		c.wallMs++
		c.counter = 0
		return
	}
	c.counter++
}
