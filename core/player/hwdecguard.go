package player

import (
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"

	"linplayer/core/bus"
	"linplayer/core/paths"
)

// Android 硬解崩溃自动熔断闸。
//
// 部分老款 32 位 Android TV 盒子的 MediaCodec / OMX 驱动在起播打开第一帧时会
// 直接触发原生 SIGSEGV/SIGABRT，mpv 来不及回退软解进程即闪退。
// 机制：
//  1. 每次在 Android 上以 hwdec != "no" 起播前，落盘 hwdec_arming（记录 "<mode>:<连续未恢复次数>"）；
//  2. 一旦播放进度正常推进（pos > 0.5s）或正常 Stop()/Close()/loadfile 失败，删除 hwdec_arming；
//  3. 仅当连续 2 次都在出画前异常退出时才触发熔断写入 hwdec_tripped 并降级为 hwdec=no，
//     避免单次 OOM 强杀把 1GB 电视永久锁死在 CPU 软解。
var hwdecArmed atomic.Bool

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
	if runtime.GOOS != "android" {
		return requested
	}
	req := strings.TrimSpace(requested)
	armPath := hwdecArmPath()
	tripPath := hwdecTripPath()
	if armPath == "" || tripPath == "" {
		return req
	}

	if req == "no" {
		hwdecArmed.Store(false)
		_ = os.Remove(armPath)
		_ = os.Remove(tripPath)
		return req
	}

	// 检查上次带硬解起播是否在出画前异常退出
	strikes := 0
	if b, err := os.ReadFile(armPath); err == nil {
		failedMode, prev := parseArmRecord(string(b))
		if failedMode == "" || failedMode == req {
			strikes = prev
		}
		if strikes >= 2 {
			_ = os.Remove(armPath)
			_ = os.WriteFile(tripPath, []byte(req), 0o600)
			hwdecArmed.Store(false)
			bus.Logf("warn", "检测到硬解(%s)连续 %d 次起播异常退出，已自动熔断降级为软解(hwdec=no)", req, strikes)
			return "no"
		}
	}

	// 已经熔断过且用户仍是同一档硬解 → 保持软解
	if b, err := os.ReadFile(tripPath); err == nil {
		trippedMode := strings.TrimSpace(string(b))
		if trippedMode == "" || trippedMode == req {
			hwdecArmed.Store(false)
			bus.Logf("info", "硬解(%s)处于崩溃熔断状态，继续使用软解(hwdec=no)", req)
			return "no"
		}
		// 用户在设置中切换了另一档硬解，解除旧熔断重新尝试
		_ = os.Remove(tripPath)
	}

	nextStrikes := strikes + 1
	if err := os.WriteFile(armPath, []byte(req+":"+strconv.Itoa(nextStrikes)), 0o600); err == nil {
		hwdecArmed.Store(true)
	}
	return req
}

func hwdecGuardMarkHealthy() {
	if runtime.GOOS != "android" || !hwdecArmed.Swap(false) {
		return
	}
	if p := hwdecArmPath(); p != "" {
		_ = os.Remove(p)
	}
}

// hwdecGuardDisarm 在正常停播 / 关闭 / loadfile 失败时主动撤销哨兵，避免误判为硬解崩溃。
func hwdecGuardDisarm() {
	hwdecGuardMarkHealthy()
}
