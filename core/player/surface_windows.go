//go:build windows

// 视频通道 A(Windows 原生 HWND 绑定) + 兼容通道 B(GL 渲染)。
//
// 新版 Rust + Slint 外壳走通道 A(kind=2, handle=Win32 HWND):
// mpv 自己持有 D3D11 设备与 SwapChain(`vo=gpu-next` + `gpu-api=d3d11`),
// `d3d11va` 零拷贝直出(见 SPIKE-1b)。旧 Avalonia 外壳仍走通道 B(`lp_gl_init`),
// 两边互不干扰,共存期间同一个 lpcore.dll 都能跑。
package player

/*
#include <stdlib.h>
#include <stdint.h>

extern int   mpv_set_option_string(void*, const char*, const char*);
extern int   mpv_set_property_string(void*, const char*, const char*);
extern char* mpv_get_property_string(void*, const char*);
extern void  mpv_free(void*);
*/
import "C"

import (
	"fmt"
	"strconv"
	"sync"
	"sync/atomic"
	"unsafe"

	"linplayer/core/bus"
)

const SurfaceKindHWND int32 = 2

var (
	surfMu        sync.Mutex
	surfWid       int64        // 当前已绑定到 mpv 的 HWND,0 = 未绑定
	surfReady     atomic.Bool  // 通道 A 就绪标志
	pendingWinWid atomic.Int64 // ensureMpv 首次初始化时读取,避免锁序反转
)

// videoOutReady:Windows 兼容两条视频通道——通道 A(HWND)或通道 B(GL render context)。
func videoOutReady() bool { return rctxSet.Load() || surfReady.Load() }

// windowsSurfaceOptions 返回 Windows 原生 HWND 播放的 mpv 选项,追加在 baseOptions 之后覆盖 vo。
// 抽成纯函数便于单测钉住关键参数(见 surface_windows_test.go)。
func windowsSurfaceOptions(wid int64) [][2]string {
	return [][2]string{
		{"wid", strconv.FormatInt(wid, 10)},
		{"force-window", "yes"},
		{"gpu-api", "d3d11"},
		{"gpu-context", "d3d11"},
		{"vo", "gpu-next"},
		// 高素质原生 GPU 缩放器，配合无分辨率限制的 Anime4K 超采样下缩更锐利干净
		{"scale", "ewa_lanczossharp"},
		{"cscale", "ewa_lanczos"},
		{"dscale", "mitchell"},
		{"correct-downscaling", "yes"},
		{"linear-downscaling", "yes"},
		// HDR 模式下限制文本与图形字幕峰值亮度为 SDR 参考白(203 nit)，避免纯白字幕过曝刺眼；
		// 放在 user mpv.conf 之前，用户仍可在自定义配置里覆盖。
		{"sub-hdr-peak", "203"},
		{"image-subs-hdr-peak", "203"},
	}
}

// platformOptions 在第一次 ensureMpv 时被调用:若宿主先调了 lp_set_surface(kind=2),
// 直接以 D3D11 + wid 起手,避开 vo=libmpv;否则保持 nil 让旧 Avalonia 走通道 B。
func platformOptions() [][2]string {
	if wid := pendingWinWid.Load(); wid != 0 {
		return windowsSurfaceOptions(wid)
	}
	return nil
}

// SetSurface 绑定或解绑 Win32 HWND(kind=2, handle=HWND; kind=0 解绑)。
//
// ☠ 解绑必须同步阻塞到 mpv 彻底停用该窗口(vo=null + 同步读属性屏障),
// 否则宿主 DestroyWindow 之后 mpv 后台线程还在 SwapChain Present → 崩溃或黑框。
func SetSurface(kind int32, handle int64, width, height int32) int32 {
	if kind != 0 && kind != SurfaceKindHWND {
		bus.Logf("warn", "lp_set_surface(windows):仅支持 kind=0 或 kind=2(HWND),收到 %d", kind)
		return -1
	}
	if kind == SurfaceKindHWND && handle <= 0 {
		bus.Logf("warn", "lp_set_surface(windows):无效 HWND=%d", handle)
		return -1
	}

	surfMu.Lock()
	defer surfMu.Unlock()

	if kind == 0 {
		pendingWinWid.Store(0)
		surfReady.Store(false)
		mpvMu.Lock()
		h := mpvH
		mpvMu.Unlock()
		if h != nil {
			detachWinLocked(h)
		}
		return 0
	}

	// 同一个 HWND 仅尺寸变化时 mpv 的 D3D11 SwapChain 会随子窗 WM_SIZE 自动适配,不重设 wid。
	if handle == surfWid && surfReady.Load() {
		return 0
	}

	mpvMu.Lock()
	firstInit := mpvH == nil
	mpvMu.Unlock()

	if firstInit {
		pendingWinWid.Store(handle)
		if rc := ensureMpv(); rc != 0 {
			pendingWinWid.Store(0)
			return rc
		}
		// 若 gpu-next 初始化失败(极老驱动/环境),退回 vo=gpu 保底。
		mpvMu.Lock()
		h := mpvH
		mpvMu.Unlock()
		if h != nil && Prop("current-vo") == "" {
			setWinSurfProp(h, "vo", "gpu")
		}
		surfWid = handle
		surfReady.Store(true)
		bus.Logf("info", "Windows 原生表面已首次绑定 hwnd=%d (%dx%d)", handle, width, height)
		return 0
	}

	mpvMu.Lock()
	h := mpvH
	mpvMu.Unlock()
	if h == nil {
		return -1
	}

	detachWinLocked(h)
	for _, kv := range [][2]string{
		{"wid", strconv.FormatInt(handle, 10)},
		{"force-window", "yes"},
		{"gpu-api", "d3d11"},
		{"gpu-context", "d3d11"},
	} {
		if rc := setWinOpt(h, kv[0], kv[1]); rc < 0 {
			bus.Logf("error", "mpv %s=%s 没设上(错误码 %d)", kv[0], kv[1], rc)
			return -1
		}
	}
	if rc := setWinSurfProp(h, "vo", "gpu-next"); rc < 0 {
		bus.Logf("warn", "mpv vo=gpu-next 失败(%d),回落 vo=gpu", rc)
		if rc2 := setWinSurfProp(h, "vo", "gpu"); rc2 < 0 {
			bus.Logf("error", "mpv vo=gpu 也失败(%d)", rc2)
			return -1
		}
	}
	surfWid = handle
	surfReady.Store(true)
	bus.Logf("info", "Windows 原生表面已绑定 hwnd=%d (%dx%d)", handle, width, height)
	return 0
}

func detachWinLocked(h unsafe.Pointer) {
	if surfWid == 0 {
		return
	}
	setWinSurfProp(h, "vo", "null")
	setWinOpt(h, "force-window", "no")
	setWinOpt(h, "wid", "0")
	// 同步屏障:读一次属性确保 mpv 核心已处理完 vo=null 并释放 SwapChain 引用。
	ck := C.CString("vo")
	if s := C.mpv_get_property_string(h, ck); s != nil {
		C.mpv_free(unsafe.Pointer(s))
	}
	C.free(unsafe.Pointer(ck))
	surfWid = 0
	bus.Logf("info", "Windows 原生表面已解绑")
}

func setWinOpt(h unsafe.Pointer, k, v string) int {
	ck, cv := C.CString(k), C.CString(v)
	defer C.free(unsafe.Pointer(ck))
	defer C.free(unsafe.Pointer(cv))
	return int(C.mpv_set_option_string(h, ck, cv))
}

func setWinSurfProp(h unsafe.Pointer, k, v string) int {
	ck, cv := C.CString(k), C.CString(v)
	defer C.free(unsafe.Pointer(ck))
	defer C.free(unsafe.Pointer(cv))
	return int(C.mpv_set_property_string(h, ck, cv))
}

// windowsSurfaceStatusFmt 供诊断日志使用。
func windowsSurfaceStatusFmt() string {
	return fmt.Sprintf("wid=%d ready=%v", surfWid, surfReady.Load())
}
