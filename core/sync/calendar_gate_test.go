package sync

import (
	"context"
	"strings"
	"testing"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/paths"
)

// registerOnce 整个包只能注册一次(bus.Register 重复注册 panic)。
func withCommands(t *testing.T) {
	t.Helper()
	paths.SetRoot(t.TempDir())
	if _, err := config.Load(); err != nil {
		t.Fatal(err)
	}
	regOnce.Do(func() { RegisterCommands("test") })
}

// TestCalendarGate_无需解锁直接可用：四条日历命令在未填写订单号时一律放行，不再返回 E_PERMISSION。
func TestCalendarGate_无需解锁直接可用(t *testing.T) {
	withCommands(t)

	if !calendarUnlocked() {
		t.Fatal("追剧日历应已直接开放，calendarUnlocked 不应为 false")
	}
	for _, cmd := range gatedCalendarCommands {
		_, err := bus.Invoke(context.Background(), cmd, map[string]any{"only_mine": true})
		if e, ok := err.(*bus.Err); ok && e.Code == bus.EPermission {
			t.Fatalf("%s 未解锁时仍被 E_PERMISSION 拦截: %v", cmd, err)
		}
	}
}

// TestCalendarGate_名单覆盖全部日历命令：确保所有日历命令都在测试覆盖范围内。
func TestCalendarGate_名单覆盖全部日历命令(t *testing.T) {
	withCommands(t)

	in := map[string]bool{}
	for _, c := range gatedCalendarCommands {
		in[c] = true
	}
	for _, c := range bus.Commands() {
		if !strings.HasPrefix(c, "sync.") || !strings.Contains(strings.ToLower(c), "calendar") {
			continue
		}
		if !in[c] {
			t.Fatalf("%s 是日历命令却未纳入测试清单", c)
		}
	}
}
