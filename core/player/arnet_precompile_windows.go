//go:build windows

package player

// Windows 端 ARNet 离屏预编译：
// 创建 1×1 不可见 Win32 隐藏窗口，启动独立临时 mpv_handle（绝不触碰全局 mpvH），
// 复用与正式播放完全一致的 baseOptions + windowsSurfaceOptions(hiddenHWND) 选项，
// 提前触发 libplacebo 将目标 .glsl 编译写入 paths.ShaderCacheDir()，并即时捕获驱动/着色器错误。

/*
#cgo windows LDFLAGS: -luser32
#include <windows.h>
#include <stdlib.h>
#include <stdint.h>

extern void*    mpv_create(void);
extern int      mpv_initialize(void*);
extern int      mpv_set_option_string(void*, const char*, const char*);
extern int      mpv_command(void*, const char**);
extern void*    mpv_wait_event(void*, double);
extern void     mpv_terminate_destroy(void*);
extern int      mpv_request_log_messages(void*, const char*);

typedef struct lp_arnet_event {
    int event_id;
    int error;
    uint64_t reply_userdata;
    void *data;
} lp_arnet_event;

typedef struct lp_arnet_log {
    const char *prefix;
    const char *level;
    const char *text;
    int log_level;
} lp_arnet_log;

typedef struct lp_arnet_end_file {
    int reason;
    int error;
} lp_arnet_end_file;

static int lp_arnet_ev_id(void *ev) {
    return ev ? ((lp_arnet_event*)ev)->event_id : 0;
}

static const char* lp_arnet_log_text(void *ev) {
    if (!ev || ((lp_arnet_event*)ev)->event_id != 2 || !((lp_arnet_event*)ev)->data) return 0;
    return ((lp_arnet_log*)((lp_arnet_event*)ev)->data)->text;
}

static int lp_arnet_end_file_error(void *ev) {
    if (!ev || ((lp_arnet_event*)ev)->event_id != 7 || !((lp_arnet_event*)ev)->data) return 0;
    return ((lp_arnet_end_file*)((lp_arnet_event*)ev)->data)->error;
}

static const wchar_t kArnetHiddenClass[] = L"LinPlayerArnetPrecompileHidden";

static int64_t lp_arnet_create_hidden_window(void) {
    HINSTANCE inst = GetModuleHandleW(NULL);
    WNDCLASSEXW wc;
    ZeroMemory(&wc, sizeof(wc));
    wc.cbSize = sizeof(wc);
    wc.lpfnWndProc = DefWindowProcW;
    wc.hInstance = inst;
    wc.lpszClassName = kArnetHiddenClass;
    if (!RegisterClassExW(&wc)) {
        DWORD err = GetLastError();
        if (err != ERROR_CLASS_ALREADY_EXISTS) {
            return 0;
        }
    }
    HWND hwnd = CreateWindowExW(
        WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE,
        kArnetHiddenClass,
        L"",
        WS_POPUP,
        -32000, -32000, 1, 1,
        NULL, NULL, inst, NULL
    );
    return (int64_t)(intptr_t)hwnd;
}

static void lp_arnet_pump_msgs(int64_t rawHwnd) {
    HWND hwnd = (HWND)(intptr_t)rawHwnd;
    if (!hwnd) return;
    MSG msg;
    while (PeekMessageW(&msg, hwnd, 0, 0, PM_REMOVE)) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
}

static void lp_arnet_destroy_hidden_window(int64_t rawHwnd) {
    HWND hwnd = (HWND)(intptr_t)rawHwnd;
    if (hwnd) {
        DestroyWindow(hwnd);
    }
}
*/
import "C"

import (
	"context"
	"fmt"
	"os"
	"runtime"
	"strings"
	"time"
	"unsafe"

	"linplayer/core/bus"
	"linplayer/core/paths"
)

const (
	arnetPrecompileSource  = "av://lavfi:color=c=black:s=1280x720:d=0.1"
	arnetPrecompileTimeout = 90 * time.Second
)

func precompileArnetVO() string { return "gpu-next" }

// precompileArnetShader 在独立的隐藏 HWND + 临时 mpv_handle 上跑一遍 720p 虚拟源，
// 强制触发目标 ARNet .glsl 编译并落盘到 paths.ShaderCacheDir()。
func precompileArnetShader(ctx context.Context, shaderPath string) error {
	if shaderPath == "" {
		return fmt.Errorf("着色器路径为空")
	}
	if err := os.MkdirAll(paths.ShaderCacheDir(), 0o755); err != nil {
		return fmt.Errorf("创建着色器缓存目录失败: %w", err)
	}

	// Win32 HWND 具有线程亲和性：创建、消息泵与销毁必须在同一 OS 线程完成。
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	hwnd := int64(C.lp_arnet_create_hidden_window())
	if hwnd == 0 {
		return fmt.Errorf("创建离屏预编译隐藏窗口失败")
	}
	defer C.lp_arnet_destroy_hidden_window(C.int64_t(hwnd))

	h := C.mpv_create()
	if h == nil {
		return fmt.Errorf("mpv_create 失败")
	}
	// 必须先销毁 mpv（释放 D3D11 SwapChain），再在 defer 中销毁 HWND。
	defer C.mpv_terminate_destroy(h)

	setOpt := func(k, v string) {
		ck, cv := C.CString(k), C.CString(v)
		C.mpv_set_option_string(h, ck, cv)
		C.free(unsafe.Pointer(ck))
		C.free(unsafe.Pointer(cv))
	}

	// 1. 复用正式播放的 baseOptions + windowsSurfaceOptions，确保 gpu-shader-cache 哈希 100% 命中。
	for _, kv := range baseOptions("no", paths.ShaderCacheDir(), "") {
		setOpt(kv[0], kv[1])
	}
	for _, kv := range windowsSurfaceOptions(hwnd) {
		setOpt(kv[0], kv[1])
	}
	// 2. 覆盖为极速静音离屏预编译参数。
	for _, kv := range [][2]string{
		{"ao", "null"},
		{"audio", "no"},
		{"hwdec", "no"},
		{"keep-open", "no"},
		{"frames", "2"},
		{"vf", "format=yuv420p"},
		{"glsl-shaders", shaderPath},
		{"msg-level", "all=error"},
		{"osc", "no"},
		{"load-scripts", "no"},
		{"idle", "yes"},
	} {
		setOpt(kv[0], kv[1])
	}

	if rc := int(C.mpv_initialize(h)); rc < 0 {
		return fmt.Errorf("离屏 mpv_initialize 失败: %d", rc)
	}
	cl := C.CString("error")
	C.mpv_request_log_messages(h, cl)
	C.free(unsafe.Pointer(cl))

	// 清空初始化队列中的残留事件
	for int(C.lp_arnet_ev_id(C.mpv_wait_event(h, 0))) != 0 {
	}

	args := []*C.char{C.CString("loadfile"), C.CString(arnetPrecompileSource), nil}
	rc := int(C.mpv_command(h, (**C.char)(unsafe.Pointer(&args[0]))))
	C.free(unsafe.Pointer(args[0]))
	C.free(unsafe.Pointer(args[1]))
	if rc < 0 {
		return fmt.Errorf("离屏预编译 loadfile 失败: %d", rc)
	}

	started := false
	var compileErr string
	var lastErr string
	deadline := time.Now().Add(arnetPrecompileTimeout)

	for {
		if ctx.Err() != nil {
			return fmt.Errorf("着色器预编译已取消")
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("着色器预编译超过 %d 秒未完成", int(arnetPrecompileTimeout.Seconds()))
		}
		C.lp_arnet_pump_msgs(C.int64_t(hwnd))
		ev := C.mpv_wait_event(h, 0.2)
		evID := int(C.lp_arnet_ev_id(ev))

		if evID == evLogMessage {
			if raw := C.lp_arnet_log_text(ev); raw != nil {
				text := strings.TrimSpace(C.GoString(raw))
				if text != "" {
					lastErr = text
					if isShaderCompileError(text) {
						if compileErr == "" || (!isDiagnosticLine(compileErr) && isDiagnosticLine(text)) {
							compileErr = text
						}
						bus.Logf("warn", "ARNet 预编译日志报错: %s", firstLine(text))
					}
				}
			}
		}

		switch evID {
		case evStartFile:
			started = true
		case evEndFile:
			endErr := int(C.lp_arnet_end_file_error(ev))
			if compileErr != "" {
				return fmt.Errorf("着色器编译失败: %s", firstLine(compileErr))
			}
			if endErr < 0 {
				if lastErr != "" {
					return fmt.Errorf("着色器预编译异常退出(%d): %s", endErr, firstLine(lastErr))
				}
				return fmt.Errorf("着色器预编译异常退出(%d)", endErr)
			}
			if started || lastErr != "" {
				return nil
			}
		}
	}
}
