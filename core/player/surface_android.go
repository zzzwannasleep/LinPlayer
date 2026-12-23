//go:build android

// 视频通道 A —— 安卓的 SurfaceView 绑定(SPEC §7.2)。
//
// 安卓不走 GL 渲染那条:SurfaceView 是独立合成层,系统天然把 View 树画在它上面。
// UI 把 `android.view.Surface` 的 global ref 交过来,这里把它设成 mpv 的 wid。
//
// ☠ **交给 mpv 的是 jobject 不是 ANativeWindow\*。** mpv 的 `--wid` 在安卓上
// 就是这么定义的,它自己会去 `ANativeWindow_fromSurface`。给错类型的表现是
// libmpv 线程上 JNI 检查失败 → SIGABRT,而栈顶指着 `ANativeWindow_fromSurface`,
// 看起来像宿主的错。引用的生命周期由 JNI 薄层管(见 core/ffi/jni_android.go)。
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
	"bufio"
	"fmt"
	"os"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"unsafe"

	"linplayer/core/bus"
)

// androidTotalMemMB 读取 /proc/meminfo 中的系统总物理内存（MiB），失败返回 0。
func androidTotalMemMB() int64 {
	f, err := os.Open("/proc/meminfo")
	if err != nil {
		return 0
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := sc.Text()
		if strings.HasPrefix(line, "MemTotal:") {
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				if kb, err := strconv.ParseInt(fields[1], 10, 64); err == nil && kb > 0 {
					return kb / 1024
				}
			}
			break
		}
	}
	return 0
}

// isLowMemAndroid32 判定是否为低内存 32 位 Android TV/盒子（<= 2GB 或无法读取）。
func isLowMemAndroid32() bool {
	if runtime.GOARCH != "arm" {
		return false
	}
	mb := androidTotalMemMB()
	return mb == 0 || mb <= 2048
}

func init() {
	// 32 位 Android TV/盒子常见仅 1-2GB RAM：
	// 低内存设备收紧 Go 堆软上限至 56MiB + GCPercent=50，尽早归还内存避免起播期被 lmkd 强杀。
	if isLowMemAndroid32() {
		debug.SetGCPercent(50)
		debug.SetMemoryLimit(56 << 20)
	} else if runtime.GOARCH == "arm" {
		debug.SetMemoryLimit(128 << 20)
	}
}

// decodeThreads 封顶：低内存 32 位 TV 封顶 2，普通 32 位封顶 4，64 位封顶 8，
// 避免每条解码线程的参考帧缓冲在 1GB 电视上撑爆内存。
func decodeThreads() int {
	n := runtime.NumCPU()
	maxT := 8
	if isLowMemAndroid32() {
		maxT = 2
	} else if runtime.GOARCH == "arm" {
		maxT = 4
	}
	if n > maxT {
		n = maxT
	}
	if n < 1 {
		n = 1
	}
	return n
}

var (
	surfMu    sync.Mutex
	surfWid   int64 // 当前绑着的 Surface(jobject 的地址),0 = 没绑
	surfReady atomic.Bool
)

// videoOutReady:安卓的「视频输出就绪」= surface 已绑上。
// 语义和桌面那条(render context 就绪)是同一件事 —— 起播之前视频输出必须存在,
// 否则 vo 初始化失败且 mpv 不重试,表现是全程黑屏而没有任何回调会喊。
func videoOutReady() bool { return surfReady.Load() }

// SetSurface 绑 / 解绑 SurfaceView。
//
// ☠ 解绑必须**阻塞到 mpv 真的不再往里画**:surfaceDestroyed 返回后 Surface 立即失效,
// 还在画就是 use-after-free。屏障是「先把 vo 拆掉,再读一次属性」——
// mpv_get_property_string 是同步往返,它返回时核心已经处理完前面那条 vo=null。
// 光设 vo=null 就让调用方去释放是**没有屏障**的,那正是旧栈漏掉的那一条(TODO N5)。
//
// ☠☠ **`vo` 和 `android-surface-size` 要用 property 接口改,不能用 option 接口。**
// mpv 初始化**之后**,`mpv_set_option_string` 会被转成 `options/<name>` ——
// 那只改存着的选项值,**不会拆掉 / 重建已经跑着的 vo**。于是:
//   第一部片正常(vo 还没建,loadfile 时才读选项)→ 退出重进第二部 →
//   旧 vo 还抓着那个已经没了的 Surface → **有声音没画面**,而一条错不报。
// 写法照 mpv-android 那套(它是这个库在安卓上的参考实现):
// 解绑 = `vo=null`(property) + `force-window=no` + `wid=0`;
// 绑定 = `wid=<jobject>` + `force-window=yes` + `vo=gpu`(property)。
// `force-window` 不切的话,vo 拆掉之后没东西把输出链重新拉起来。
func SetSurface(kind int32, handle int64, width, height int32) int32 {
	if kind != 0 && kind != 1 {
		bus.Logf("warn", "lp_set_surface:安卓只认 kind=1(android.view.Surface),收到 %d", kind)
		return -1
	}
	if rc := ensureMpv(); rc != 0 {
		return rc
	}
	mpvMu.Lock()
	h := mpvH
	mpvMu.Unlock()
	if h == nil {
		return -1
	}

	surfMu.Lock()
	defer surfMu.Unlock()

	if kind == 0 {
		surfReady.Store(false)
		detachLocked(h)
		return 0
	}

	// 同一个 Surface 只是尺寸变了:**不重设 wid**。重设会让 vo 整个重建,
	// 表现是转屏时黑一帧;mpv 靠 android-surface-size 就能跟上。
	if handle == surfWid {
		setSurfProp(h, "android-surface-size", fmt.Sprintf("%dx%d", width, height))
		return 0
	}
	detachLocked(h)

	// wid 只能走 option:它不是运行期属性,vo 建立时才读它。
	if rc := setOpt(h, "wid", strconv.FormatInt(handle, 10)); rc < 0 {
		bus.Logf("error", "mpv wid 没设上(错误码 %d)—— 这次不会有画面", rc)
		return -1
	}
	setOpt(h, "force-window", "yes")
	setSurfProp(h, "android-surface-size", fmt.Sprintf("%dx%d", width, height))
	if rc := setSurfProp(h, "vo", "gpu"); rc < 0 {
		bus.Logf("error", "mpv vo=gpu 没设上(错误码 %d)", rc)
		return -1
	}
	surfWid = handle
	surfReady.Store(true)
	bus.Logf("info", "surface 已绑定 %dx%d", width, height)
	return 0
}

// detachLocked 拆掉当前 surface。调用方必须持有 surfMu。
// **返回之后 mpv 保证不再往那个 Surface 里画** —— 调用方(JNI 薄层)据此释放引用。
func detachLocked(h unsafe.Pointer) {
	if surfWid == 0 {
		return
	}
	setSurfProp(h, "vo", "null")
	setOpt(h, "force-window", "no")
	setOpt(h, "wid", "0")
	// ★ 同步屏障:读一次属性,等核心把上面两条处理完。
	//   mpv_get_property_string 是同步往返,它返回时前面的选项已经生效。
	ck := C.CString("vo")
	if s := C.mpv_get_property_string(h, ck); s != nil {
		C.mpv_free(unsafe.Pointer(s))
	}
	C.free(unsafe.Pointer(ck))
	surfWid = 0
	bus.Logf("info", "surface 已解绑")
}

func setOpt(h unsafe.Pointer, k, v string) int {
	ck, cv := C.CString(k), C.CString(v)
	defer C.free(unsafe.Pointer(ck))
	defer C.free(unsafe.Pointer(cv))
	return int(C.mpv_set_option_string(h, ck, cv))
}

// setSurfProp 改**运行期属性**—— 和 setOpt 不是一回事,区别见 SetSurface 头上那段。
func setSurfProp(h unsafe.Pointer, k, v string) int {
	ck, cv := C.CString(k), C.CString(v)
	defer C.free(unsafe.Pointer(ck))
	defer C.free(unsafe.Pointer(cv))
	return int(C.mpv_set_property_string(h, ck, cv))
}

// platformOptions 是安卓专属的 mpv 起手选项,追加在 baseOptions 之后(后写的赢)。
//
// vo/gpu-context:桌面那条 vo=libmpv 是给 render API 用的,安卓走 wid。
// 软解调优:这份 libmpv 有 MediaCodec 硬解(hwdec=auto 会选它),但 MediaCodec
// 顶不住的片子会回落软解,那时不调的表现是 1080p 以上卡顿(TODO N2 丢过一次)。
// sub-fonts-dir:不给的话 libass 找不到字体,**文本字幕整个不显示**(桌面早有、安卓漏过)。
func platformOptions() [][2]string {
	opts := [][2]string{
		{"vo", "gpu"},
		{"gpu-context", "android"},
		{"opengl-es", "yes"},
		// 安卓自编 libmpv（FFmpeg/mbedTLS）无法直接读取 Android Conscrypt/KeyStore 散列 CA 目录，
		// 且旧版 Android 7–9 电视内置根证书普遍过期；直连 HTTPS 流与转码流必须关闭 mpv 侧 TLS 校验
		// （与 mpv-android 默认行为一致，会话鉴权已由 Go 核心层完成）。
		{"tls-verify", "no"},
		// 显式优先使用 AudioTrack / OpenSLES，绕过部分 Android 8/9 TV 盒子上不稳定的 AAudio 驱动崩溃
		{"ao", "audiotrack,opensles"},
		{"sub-fonts-dir", "/system/fonts"},
		// 自编 libmpv 的 libass 带 fontconfig,安卓上没有 fonts.conf;不关的话它按 fontconfig 找字体,
		// 找不到就不显示。只用 sub-fonts-dir,和原来那颗没 fontconfig 的 0.36 一致
		{"sub-font-provider", "none"},
		{"vd-lavc-threads", strconv.Itoa(decodeThreads())},
		{"vd-lavc-skiploopfilter", "nonref"},
		{"vd-lavc-fast", "yes"},
		{"hdr-compute-peak", "no"},
	}
	// 32 位 Android TV 限制解复用缓存上限（mpv 默认 150MiB+50MiB=200MiB，低内存盒子加载一会儿即 OOM）
	if isLowMemAndroid32() {
		opts = append(opts,
			[2]string{"demuxer-max-bytes", "12MiB"},
			[2]string{"demuxer-max-back-bytes", "4MiB"},
			// 轻量 GPU 缩放，降低 1GB 电视共享显存与 libplacebo FBO 占用
			[2]string{"scale", "bilinear"},
			[2]string{"dscale", "bilinear"},
			[2]string{"cscale", "bilinear"},
			[2]string{"dither-depth", "no"},
			[2]string{"correct-downscaling", "no"},
		)
	} else if runtime.GOARCH == "arm" {
		opts = append(opts,
			[2]string{"demuxer-max-bytes", "32MiB"},
			[2]string{"demuxer-max-back-bytes", "16MiB"},
		)
	}
	// 安卓/TV 起播默认使用更稳妥的 auto-safe，避免低端 32 位盒子在激进 hwdec=auto 下崩溃
	if os.Getenv("LP_HWDEC") == "" {
		opts = append(opts, [2]string{"hwdec", "auto-safe"})
	}
	// 默认字体得是个真存在的族名,见 subfont.go。挑不出来就不设 —— 设成空串比 mpv 默认还糟
	if f := systemSubFont("/system/fonts"); f != "" {
		opts = append(opts, [2]string{"sub-font", f})
	}
	return opts
}
