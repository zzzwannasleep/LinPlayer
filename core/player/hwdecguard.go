package player

import (
	"os"
	"path/filepath"
	"runtime"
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
//  1. 每次在 Android 上以 hwdec != "no" 起播前，落盘 hwdec_arming 哨兵文件；
//  2. 一旦播放进度正常推进（pos > 0.5s），删除 hwdec_arming；
//  3. 若下次起播发现 hwdec_arming 仍存在，说明上次硬解在出画前即闪退，
//     自动熔断写入 hwdec_tripped 并降级为 hwdec=no（软解）。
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

	// 上次带硬解起播还没推进到正常画面就崩溃了 → 触发熔断
	if b, err := os.ReadFile(armPath); err == nil {
		failedMode := strings.TrimSpace(string(b))
		if failedMode == "" {
			failedMode = req
		}
		_ = os.Remove(armPath)
		_ = os.WriteFile(tripPath, []byte(failedMode), 0o600)
		hwdecArmed.Store(false)
		bus.Logf("warn", "检测到上次硬解(%s)起播异常退出，已自动熔断降级为软解(hwdec=no)", failedMode)
		return "no"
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

	if err := os.WriteFile(armPath, []byte(req), 0o600); err == nil {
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
