package player

import (
	"os"
	"strings"
	"testing"

	"linplayer/core/paths"
)

func setupHwdecGuardTest(t *testing.T) {
	t.Helper()
	oldRoot := paths.Root()
	oldEnabled := hwdecGuardEnabled
	dir := t.TempDir()
	paths.SetRoot(dir)
	hwdecGuardEnabled = func() bool { return true }
	resetHwdecGuardMem()
	t.Cleanup(func() {
		resetHwdecGuardMem()
		hwdecGuardEnabled = oldEnabled
		paths.SetRoot(oldRoot)
	})
}

func resetHwdecGuardMem() {
	hwdecGuardMu.Lock()
	hwdecGuard = hwdecGuardState{}
	hwdecGuardMu.Unlock()
}

// 复现 Sentry 现场：
// 第 1 次续播（resume=233.6）在 MediaCodec 首帧崩溃前，不能因为 time-pos=233.6 > 0.5 就误判健康；
// 连续 2 次起播崩溃后，第 3 次必须触发熔断降级为 hwdec=no。
func TestHwdecGuard_续播大位置不误判健康_两次崩溃必熔断(t *testing.T) {
	setupHwdecGuardTest(t)

	// 第 1 次起播（续播 233.6s）
	if got := hwdecGuardResolve("auto-safe"); got != "auto-safe" {
		t.Fatalf("第 1 次起播应保持 auto-safe，实得 %q", got)
	}
	hwdecGuardOnFileLoaded()
	// 续播起跳：首帧 time-pos 直接落到 233.6，随后在 MediaCodec 初始化时崩溃（未持续推进）
	hwdecGuardObserveProgress(233.6, false, false, false)
	if _, err := os.Stat(hwdecArmPath()); err != nil {
		t.Fatalf("续播首拍 233.6s 不应误判健康删除哨兵: %v", err)
	}
	// 模拟进程 SIGSEGV 重启（仅清内存，保留磁盘文件）
	resetHwdecGuardMem()

	// 第 2 次起播（从头 0.0s）→ 又在出画前 SIGSEGV
	if got := hwdecGuardResolve("auto-safe"); got != "auto-safe" {
		t.Fatalf("第 2 次起播应继续观察 auto-safe，实得 %q", got)
	}
	b, err := os.ReadFile(hwdecArmPath())
	if err != nil || strings.TrimSpace(string(b)) != "auto-safe:2" {
		t.Fatalf("第 2 次起播哨兵应记录 auto-safe:2，实得 %q (err=%v)", string(b), err)
	}
	resetHwdecGuardMem()

	// 第 3 次起播 → 连续 2 次崩溃，必须熔断降级为软解
	if got := hwdecGuardResolve("auto-safe"); got != "no" {
		t.Fatalf("连续 2 次崩溃后必须熔断返回 no，实得 %q", got)
	}
	if _, err := os.Stat(hwdecArmPath()); !os.IsNotExist(err) {
		t.Fatalf("熔断后应移除 hwdec_arming")
	}
	tb, err := os.ReadFile(hwdecTripPath())
	if err != nil || strings.TrimSpace(string(tb)) != "auto-safe" {
		t.Fatalf("熔断后应写入 hwdec_tripped=auto-safe，实得 %q (err=%v)", string(tb), err)
	}

	// 第 4 次起播 → 仍在熔断期，保持软解
	resetHwdecGuardMem()
	if got := hwdecGuardResolve("auto-safe"); got != "no" {
		t.Fatalf("已熔断状态下应继续返回 no，实得 %q", got)
	}
}

// 复现 Sentry 现场：第 1 次硬解崩溃后，第 2 次遇到 HTTP 404（END_FILE reason=4）触发 Disarm，
// 必须回滚本次计数而非把前 1 次真实崩溃清零；否则第 3 次再崩仍无法熔断。
func TestHwdecGuard_Disarm保留先前崩溃计数_404不误清(t *testing.T) {
	setupHwdecGuardTest(t)

	// 第 1 次起播崩溃 → 盘上留 auto-safe:1
	if got := hwdecGuardResolve("auto-safe"); got != "auto-safe" {
		t.Fatalf("实得 %q", got)
	}
	resetHwdecGuardMem()

	// 第 2 次起播：读到 prevStrikes=1，写入 auto-safe:2，随后上游 HTTP 404 → Disarm
	if got := hwdecGuardResolve("auto-safe"); got != "auto-safe" {
		t.Fatalf("实得 %q", got)
	}
	hwdecGuardDisarm()

	b, err := os.ReadFile(hwdecArmPath())
	if err != nil || strings.TrimSpace(string(b)) != "auto-safe:1" {
		t.Fatalf("Disarm 应回滚为 auto-safe:1 保留先前崩溃记录，实得 %q (err=%v)", string(b), err)
	}

	// 第 3 次起播再次崩溃 → 盘上留 auto-safe:2
	if got := hwdecGuardResolve("auto-safe"); got != "auto-safe" {
		t.Fatalf("实得 %q", got)
	}
	resetHwdecGuardMem()

	// 第 4 次起播 → 必须熔断
	if got := hwdecGuardResolve("auto-safe"); got != "no" {
		t.Fatalf("累计 2 次真实崩溃后必须熔断返回 no，实得 %q", got)
	}
}

// 在 FILE_LOADED 到达之前，状态轮询可能读到上一部片的 time-pos，不能误判为新片健康。
func TestHwdecGuard_未FileLoaded前忽略上一片残留进度(t *testing.T) {
	setupHwdecGuardTest(t)

	hwdecGuardResolve("auto-safe")
	for i := 0; i < 20; i++ {
		hwdecGuardObserveProgress(100.0+float64(i)*0.25, false, false, false)
	}
	if _, err := os.Stat(hwdecArmPath()); err != nil {
		t.Fatalf("未收到 FILE_LOADED 前不应清除哨兵: %v", err)
	}
}

// FILE_LOADED 后必须真实连续推进 >= 2.0s 才清零哨兵；seek 跳变不计入推进量。
func TestHwdecGuard_连续播放满2秒才清零计数(t *testing.T) {
	setupHwdecGuardTest(t)

	// 先留 1 次历史崩溃
	hwdecGuardResolve("auto-safe")
	resetHwdecGuardMem()

	// 本次起播成功加载
	hwdecGuardResolve("auto-safe")
	hwdecGuardOnFileLoaded()

	// 首拍 10.0s，随后发生一次 seek 跳到 300.0s（delta=290 > 1.5s，不计入推进）
	hwdecGuardObserveProgress(10.0, false, false, false)
	hwdecGuardObserveProgress(300.0, false, false, false)
	// 再连续平滑推进 7 拍（1.75s < 2.0s），哨兵应仍在
	for i := 1; i <= 7; i++ {
		hwdecGuardObserveProgress(300.0+float64(i)*0.25, false, false, false)
	}
	if _, err := os.Stat(hwdecArmPath()); err != nil {
		t.Fatalf("仅推进 1.75s 不应提前清零哨兵: %v", err)
	}
	// 暂停/缓冲期间不计入
	hwdecGuardObserveProgress(302.0, true, false, false)
	hwdecGuardObserveProgress(302.0, false, true, false)
	if _, err := os.Stat(hwdecArmPath()); err != nil {
		t.Fatalf("暂停/缓冲帧不应清零哨兵: %v", err)
	}
	// 第 8 拍（累计 2.0s）→ 判定健康并清零哨兵
	hwdecGuardObserveProgress(302.0, false, false, false)
	if _, err := os.Stat(hwdecArmPath()); !os.IsNotExist(err) {
		t.Fatalf("连续推进满 2.0s 后应删除 hwdec_arming")
	}
}

// 同进程内未停播直接切换下一部片，不能把尚未完成的前一次 arming 误算作一次崩溃。
func TestHwdecGuard_同进程连续切片不误计为崩溃(t *testing.T) {
	setupHwdecGuardTest(t)

	for i := 0; i < 5; i++ {
		if got := hwdecGuardResolve("auto-safe"); got != "auto-safe" {
			t.Fatalf("同进程第 %d 次连续切片不应误触发熔断，实得 %q", i+1, got)
		}
	}
	b, err := os.ReadFile(hwdecArmPath())
	if err != nil || strings.TrimSpace(string(b)) != "auto-safe:1" {
		t.Fatalf("同进程连续切片计数应维持 auto-safe:1，实得 %q (err=%v)", string(b), err)
	}
}

func TestHwdecGuard_用户切软解清除熔断(t *testing.T) {
	setupHwdecGuardTest(t)

	_ = os.WriteFile(hwdecTripPath(), []byte("auto-safe"), 0o600)
	if got := hwdecGuardResolve("auto-safe"); got != "no" {
		t.Fatalf("熔断期应返回 no，实得 %q", got)
	}
	if got := hwdecGuardResolve("no"); got != "no" {
		t.Fatalf("显式切软解应返回 no，实得 %q", got)
	}
	if _, err := os.Stat(hwdecTripPath()); !os.IsNotExist(err) {
		t.Fatalf("显式切软解后应清除旧熔断文件")
	}
	if got := hwdecGuardResolve("auto-safe"); got != "auto-safe" {
		t.Fatalf("清除熔断后应允许重新尝试 auto-safe，实得 %q", got)
	}
}
