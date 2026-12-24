package player

import (
	"math"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"

	"linplayer/core/bus"
	"linplayer/core/paths"
)

// Android 硬解崩溃自动熔断闸。
//
// 部分老款 32 位 Android TV 盒子的 MediaCodec / OMX 驱动在起播打开第一帧时会
// 直接触发原生 SIGSEGV/SIGABRT（尤其是 auto-safe → mediacodec-copy 的 ByteBuffer 模式），
// mpv 来不及回退软解进程即闪退。
// 机制：
//  1. 每次在 Android 上以 hwdec != "no" 起播前，落盘 hwdec_arming（记录 "<mode>:<连续未恢复次数>"）；
//  2. 仅当本次起播收到 FILE_LOADED 且播放进度真实连续推进 >= 2.0s（排除续播 start=233.6 的瞬时跳变与上一片残留）后，
//     才判定健康并删除 hwdec_arming（清零历史计数）；
//  3. 若本次起播因正常 Stop()/Close()/loadfile 失败/上游 HTTP 404（END_FILE error）而未崩退出，
//     只回滚本次计数（恢复 prevStrikes），绝不把之前真实崩溃的 strikes 误清零；
//  4. 仅当连续 2 次都在稳定出画前异常退出时才触发熔断写入 hwdec_tripped 并降级为 hwdec=no，
//     避免单次 OOM 强杀把 1GB 电视永久锁死在 CPU 软解。
const (
	// hwdecHealthyAdvanceSecs 需要观察到真实连续前进播放的累计秒数，才认为硬解出画稳定。
	hwdecHealthyAdvanceSecs = 2.0
	// hwdecMaxTickStepSecs 单次状态轮询（250ms）允许计入连续推进的最大步长；
	// 超过该值视为续播起跳（start=233.6）或手动 seek，不计入健康推进。
	hwdecMaxTickStepSecs = 1.5
)

type hwdecGuardState struct {
	armed       bool
	mode        string
	prevStrikes int
	fileLoaded  bool
	hasLastPos  bool
	lastPos     float64
	advanced    float64
}

var (
	hwdecGuardMu      sync.Mutex
	hwdecGuard        hwdecGuardState
	hwdecGuardEnabled = func() bool { return runtime.GOOS == "android" }
)

func hwdecArmPath() string {
	dir := paths.Root()
	if dir == "" {
		return ""
	}
	return filepath.Join(dir, "hwdec_arming")
}

func hwdecTripPath() string {
	dir := paths.Root()
	if dir == "" {
		return ""
	}
	return filepath.Join(dir, "hwdec_tripped")
}

func parseArmRecord(raw string) (mode string, strikes int) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", 0
	}
	if i := strings.LastIndexByte(s, ':'); i > 0 {
		if n, err := strconv.Atoi(strings.TrimSpace(s[i+1:])); err == nil && n > 0 {
			return strings.TrimSpace(s[:i]), n
		}
	}
	return s, 1
}

func hwdecGuardResolve(requested string) string {
	if !hwdecGuardEnabled() {
		return requested
	}
	req := strings.TrimSpace(requested)
	armPath := hwdecArmPath()
	tripPath := hwdecTripPath()
	if armPath == "" || tripPath == "" {
		return req
	}

	hwdecGuardMu.Lock()
	defer hwdecGuardMu.Unlock()

	if req == "no" {
		hwdecGuard = hwdecGuardState{}
		_ = os.Remove(armPath)
		_ = os.Remove(tripPath)
		return req
	}

	// 检查上次带硬解起播是否在稳定出画前异常退出。
	// 若同进程内前一次起播仍在 arming 中（例如快速切片未先 Stop），进程并未崩溃，
	// 沿用其 prevStrikes，避免同进程切片误计为崩溃。
	strikes := 0
	if hwdecGuard.armed {
		if hwdecGuard.mode == "" || hwdecGuard.mode == req {
			strikes = hwdecGuard.prevStrikes
		}
	} else if b, err := os.ReadFile(armPath); err == nil {
		failedMode, prev := parseArmRecord(string(b))
		if failedMode == "" || failedMode == req {
			strikes = prev
		}
	}

	if strikes >= 2 {
		_ = os.Remove(armPath)
		_ = os.WriteFile(tripPath, []byte(req), 0o600)
		hwdecGuard = hwdecGuardState{}
		bus.Logf("warn", "检测到硬解(%s)连续 %d 次起播异常退出，已自动熔断降级为软解(hwdec=no)", req, strikes)
		return "no"
	}

	// 已经熔断过且用户仍是同一档硬解 → 保持软解
	if b, err := os.ReadFile(tripPath); err == nil {
		trippedMode := strings.TrimSpace(string(b))
		if trippedMode == "" || trippedMode == req {
			hwdecGuard = hwdecGuardState{}
			bus.Logf("info", "硬解(%s)处于崩溃熔断状态，继续使用软解(hwdec=no)", req)
			return "no"
		}
		// 用户在设置中切换了另一档硬解，解除旧熔断重新尝试
		_ = os.Remove(tripPath)
	}

	nextStrikes := strikes + 1
	if strikes > 0 {
		bus.Logf("warn", "检测到上次硬解(%s)起播异常退出（累计 %d/2 次），本次继续观察", req, strikes)
	}
	if err := os.WriteFile(armPath, []byte(req+":"+strconv.Itoa(nextStrikes)), 0o600); err == nil {
		hwdecGuard = hwdecGuardState{
			armed:       true,
			mode:        req,
			prevStrikes: strikes,
		}
	} else {
		bus.Logf("warn", "写入硬解哨兵失败(%s): %v", armPath, err)
	}
	return req
}

// hwdecGuardOnFileLoaded 在 mpv 发出 FILE_LOADED 后打开进度观察闸，
// 避免 loadfile 尚未生效时被上一部片的 time-pos 误判为健康。
func hwdecGuardOnFileLoaded() {
	if !hwdecGuardEnabled() {
		return
	}
	hwdecGuardMu.Lock()
	defer hwdecGuardMu.Unlock()
	if !hwdecGuard.armed {
		return
	}
	hwdecGuard.fileLoaded = true
	hwdecGuard.hasLastPos = false
	hwdecGuard.lastPos = 0
	hwdecGuard.advanced = 0
}

// hwdecGuardObserveProgress 由状态轮询调用，仅在 FILE_LOADED 后观测到
// 连续平滑前进播放累计达到 hwdecHealthyAdvanceSecs 时才清除崩溃哨兵。
func hwdecGuardObserveProgress(pos float64, paused, buffering, eof bool) {
	if !hwdecGuardEnabled() {
		return
	}
	hwdecGuardMu.Lock()
	if !hwdecGuard.armed || !hwdecGuard.fileLoaded {
		hwdecGuardMu.Unlock()
		return
	}
	if paused || buffering || eof || pos < 0 || math.IsNaN(pos) || math.IsInf(pos, 0) {
		hwdecGuardMu.Unlock()
		return
	}
	if !hwdecGuard.hasLastPos {
		hwdecGuard.hasLastPos = true
		hwdecGuard.lastPos = pos
		hwdecGuardMu.Unlock()
		return
	}
	delta := pos - hwdecGuard.lastPos
	hwdecGuard.lastPos = pos
	if delta > 0 && delta <= hwdecMaxTickStepSecs {
		hwdecGuard.advanced += delta
	}
	if hwdecGuard.advanced < hwdecHealthyAdvanceSecs {
		hwdecGuardMu.Unlock()
		return
	}
	hwdecGuard = hwdecGuardState{}
	hwdecGuardMu.Unlock()

	if p := hwdecArmPath(); p != "" {
		_ = os.Remove(p)
	}
}

func hwdecGuardMarkHealthy() {
	if !hwdecGuardEnabled() {
		return
	}
	hwdecGuardMu.Lock()
	if !hwdecGuard.armed {
		hwdecGuardMu.Unlock()
		return
	}
	hwdecGuard = hwdecGuardState{}
	hwdecGuardMu.Unlock()

	if p := hwdecArmPath(); p != "" {
		_ = os.Remove(p)
	}
}

// hwdecGuardDisarm 在正常停播 / 关闭 / loadfile 失败 / 上游 HTTP 错误（END_FILE error）时
// 撤销本次起播的哨兵：仅回滚本次计数，保留之前真实崩溃留下的 prevStrikes，避免 404 等非崩溃失败把熔断计数误清零。
func hwdecGuardDisarm() {
	if !hwdecGuardEnabled() {
		return
	}
	hwdecGuardMu.Lock()
	if !hwdecGuard.armed {
		hwdecGuardMu.Unlock()
		return
	}
	prev := hwdecGuard.prevStrikes
	mode := hwdecGuard.mode
	hwdecGuard = hwdecGuardState{}
	hwdecGuardMu.Unlock()

	p := hwdecArmPath()
	if p == "" {
		return
	}
	if prev > 0 && mode != "" {
		_ = os.WriteFile(p, []byte(mode+":"+strconv.Itoa(prev)), 0o600)
		return
	}
	_ = os.Remove(p)
}
