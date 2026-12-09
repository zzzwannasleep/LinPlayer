package httpx

import (
	"testing"
	"time"
)

func TestRecordCooldownPerOriginIsolationAndBackoff(t *testing.T) {
	srvA := "https://a.example.com/emby/Items"
	srvB := "https://b.example.com/emby/Items"

	// 1) 无 Retry-After 时第 1 次冷却应在 [defWait/2, defWait] 范围内（默认 10s -> [5s, 10s]）
	d1 := RecordCooldown(srvA, "", 10*time.Second)
	if d1 < 5*time.Second || d1 > 10*time.Second {
		t.Fatalf("unexpected 1st cooldown: %v", d1)
	}
	if CooldownRemaining(srvA) <= 0 {
		t.Fatalf("expected srvA to be in cooldown")
	}
	if CooldownRemaining(srvB) != 0 {
		t.Fatalf("expected srvB not to be affected by srvA cooldown")
	}

	// 2) 连续 429 指数退避（第 2 次 base=20s -> [10s, 20s]，第 3 次 base=40s -> [20s, 40s]）
	d2 := RecordCooldown(srvA, "", 10*time.Second)
	if d2 < 10*time.Second || d2 > 20*time.Second {
		t.Fatalf("unexpected 2nd cooldown: %v", d2)
	}
	d3 := RecordCooldown(srvA, "", 10*time.Second)
	if d3 < 20*time.Second || d3 > 40*time.Second {
		t.Fatalf("unexpected 3rd cooldown: %v", d3)
	}

	// 3) 显式 Retry-After 优先
	d4 := RecordCooldown(srvA, "25", 10*time.Second)
	if d4 != 25*time.Second {
		t.Fatalf("expected Retry-After 25s, got %v", d4)
	}

	// 4) 成功响应重置连续计数后回到第 1 档范围
	ResetCooldownStreak(srvA)
	dReset := RecordCooldown(srvA, "", 10*time.Second)
	if dReset < 5*time.Second || dReset > 10*time.Second {
		t.Fatalf("unexpected cooldown after streak reset: %v", dReset)
	}
}
