// Package player 是 libmpv 控制层(SPEC §7)。
//
// ★ 这是 SPEC §4.1「ffi/ 之外不许有 C. / unsafe.Pointer」的**唯一例外** ——
//
//	它必须 cgo 调 libmpv。所有 mpv 知识都收在这个包里:
//	外挂字幕必须等 FILE_LOADED 且只能在事件线程挂载;keep-open 下 END_FILE 永远不发,
//	判播完必须读 eof-reached;ASS 字号要用 sub-scale 不是 sub-font-size;
//	seek 闩不能拿粘性值和目标比;双显卡要靠导出符号钉独显……
//	这些知识写一遍就够了。放到 UI 层 = 写三遍 = 错三遍(SPEC §7.1)。
package player

// 视频通道 B —— 真 libmpv 实现(SPEC §7.2)。
//
// 从 S1.2 的 Rust 桩翻过来的,契约一字不差:UI 侧只拿得到 `fbo / w / h / flip_y`,
// 拿不到任何 mpv 类型。
//
// ## 为什么参数数组是在 C 里拼的
//
// `mpv_render_param` 数组里放的是「指向本地结构体的指针」。如果在 Go 侧拼,
// 传进 C 的就是「含 Go 指针的 Go 内存」—— cgo 的指针检查会直接 panic。
// 所以拼数组的活全在下面的 C 辅助函数里做,Go 侧只传标量。
//
// ## libmpv 怎么链的
//
// `#cgo LDFLAGS: -lmpv` 配仓库自带的 `mpv.lib`。
// **它是 MSVC 格式的导入库,而我们的 C 编译器是 zig cc(lld)—— 实测能直接吃**
// (2026-08-31)。运行时需要 `libmpv-2.dll` 在 DLL 搜索路径上。

// Linux(非安卓)不链 libmpv:mpv_dlopen_linux.c 运行时按 .so.2/.so.1/.so 找。

/*
#cgo windows android LDFLAGS: -L${SRCDIR}/../../third_party/libmpv -lmpv
#cgo linux,!android LDFLAGS: -ldl -lpthread
#include <stdlib.h>
#include <stdint.h>

// ---- libmpv 的公开 API(仓库里只有 client.h,render 那组自己声明)----
typedef struct lp_render_param { int type; void *data; } lp_render_param;

typedef struct lp_gl_init_params {
    void *(*get_proc_address)(void *ctx, const char *name);
    void *get_proc_address_ctx;
    // 新版 mpv 已移除这个字段。多给一个永远安全,少给一个在老版上就是越界读。
    const char *extra_exts;
} lp_gl_init_params;

typedef struct lp_gl_fbo { int fbo; int w; int h; int internal_format; } lp_gl_fbo;

extern void*    mpv_create(void);
extern int      mpv_initialize(void*);
extern int      mpv_set_option_string(void*, const char*, const char*);
extern int      mpv_set_property_string(void*, const char*, const char*);
extern int      mpv_command(void*, const char**);
extern char*    mpv_get_property_string(void*, const char*);
extern void     mpv_free(void*);
extern void*    mpv_wait_event(void*, double);
extern void     mpv_terminate_destroy(void*);
#if defined(__linux__) && !defined(__ANDROID__)
#include <dlfcn.h>
static void lp_mpv_wakeup(void *h) {
    static const char *names[] = {"libmpv.so.2", "libmpv.so.1", "libmpv.so"};
    for (size_t i = 0; i < sizeof names / sizeof names[0]; i++) {
        void *lib = dlopen(names[i], RTLD_LAZY | RTLD_NOLOAD);
        if (lib) {
            void (*f)(void*) = (void (*)(void*))dlsym(lib, "mpv_wakeup");
            dlclose(lib);
            if (f) { f(h); return; }
        }
    }
}
#else
extern void     mpv_wakeup(void*);
static void lp_mpv_wakeup(void *h) {
    mpv_wakeup(h);
}
#endif
extern int      mpv_render_context_create(void**, void*, lp_render_param*);
extern int      mpv_render_context_render(void*, lp_render_param*);
extern int      mpv_render_context_get_info(void*, lp_render_param);
extern long long mpv_get_time_us(void*);
extern long long mpv_get_time_ns(void*);
extern uint64_t mpv_render_context_update(void*);
extern void     mpv_render_context_report_swap(void*);
extern void     mpv_render_context_free(void*);

// MPV_RENDER_PARAM_*
enum { P_INVALID=0, P_API_TYPE=1, P_GL_INIT=2, P_GL_FBO=3, P_FLIP_Y=4,
       P_ADVANCED_CONTROL=10, P_NEXT_FRAME_INFO=11, P_BLOCK_FOR_TARGET_TIME=12 };

// mpv_render_frame_info(render.h)。target_time 和 mpv_get_time_us 同一个时钟基。
typedef struct lp_frame_info { unsigned long long flags; long long target_time; } lp_frame_info;
enum { FRAME_PRESENT=1, FRAME_REDRAW=2, FRAME_REPEAT=4 };

static int lp_rc_create(void **out, void *mpv, void *gpa, void *gpa_ctx) {
    lp_gl_init_params gl;
    gl.get_proc_address = (void*(*)(void*, const char*))gpa;
    gl.get_proc_address_ctx = gpa_ctx;
    gl.extra_exts = 0;
    // ADVANCED_CONTROL=1 是 report_swap 有意义的前提
    int adv = 1;
    lp_render_param ps[4];
    ps[0].type = P_API_TYPE;          ps[0].data = (void*)"opengl";
    ps[1].type = P_GL_INIT;           ps[1].data = &gl;
    ps[2].type = P_ADVANCED_CONTROL;  ps[2].data = &adv;
    ps[3].type = P_INVALID;           ps[3].data = 0;
    return mpv_render_context_create(out, mpv, ps);
}

// lp_gl_strings 用宿主给的 get_proc_address 问一次「这个 GL 是谁」。
//
// 必须在 GL 上下文 current 的线程上调(GLInit 就是)。取不到就留空指针 ——
// EGL 允许 eglGetProcAddress 不返回核心函数,那不是错误。
static void lp_gl_strings(void *gpa, void *gpa_ctx,
                          const char **ver, const char **rend, const char **glsl) {
    typedef void* (*gpa_fn)(void*, const char*);
    typedef const unsigned char* (*get_string_fn)(unsigned int);
    *ver = *rend = *glsl = 0;
    if (!gpa) return;
    get_string_fn gs = (get_string_fn)((gpa_fn)gpa)(gpa_ctx, "glGetString");
    if (!gs) return;
    *rend = (const char*)gs(0x1F01);  // GL_RENDERER
    *ver  = (const char*)gs(0x1F02);  // GL_VERSION
    *glsl = (const char*)gs(0x8B8C);  // GL_SHADING_LANGUAGE_VERSION
}

// mpv_event / mpv_event_log_message 照 client.h 原样声明。
//
// ★ 原来这里只读第一个 int(event_id)并注释「不碰后面的,读了就是在赌」。
//   现在必须读 data —— 但**不是靠猜偏移**:把 client.h 里这两个结构体
//   原样抄下来,偏移由编译器算。它们是公开且稳定的 ABI(不是那个随版本变的 union)。
typedef struct lp_mpv_event {
    int event_id;
    int error;
    uint64_t reply_userdata;
    void *data;
} lp_mpv_event;

typedef struct lp_log_msg {
    const char *prefix;
    const char *level;
    const char *text;
    int log_level;
} lp_log_msg;

typedef struct lp_end_file {
    int reason;
    int error;
} lp_end_file;

extern int mpv_request_log_messages(void*, const char*);

static int lp_event_id(void *ev) { return ev ? ((lp_mpv_event*)ev)->event_id : 0; }

static int lp_event_end_file_reason(void *ev) {
    if (!ev) return -1;
    void *d = ((lp_mpv_event*)ev)->data;
    return d ? ((lp_end_file*)d)->reason : -1;
}

static int lp_event_end_file_error(void *ev) {
    if (!ev) return 0;
    void *d = ((lp_mpv_event*)ev)->data;
    return d ? ((lp_end_file*)d)->error : 0;
}

// lp_event_log_text 取一条 MPV_EVENT_LOG_MESSAGE 的正文。非日志事件返回 0。
static const char* lp_event_log_text(void *ev) {
    if (!ev) return 0;
    void *d = ((lp_mpv_event*)ev)->data;
    return d ? ((lp_log_msg*)d)->text : 0;
}

// lp_event_log_prefix 取日志的模块名(`vapoursynth`、`lpinterp`…)。正文里**不带**它。
static const char* lp_event_log_prefix(void *ev) {
    if (!ev) return 0;
    void *d = ((lp_mpv_event*)ev)->data;
    return d ? ((lp_log_msg*)d)->prefix : 0;
}

// get_info 的形参是**按值**传的 mpv_render_param,和 create/render 的数组不一样。
static int lp_rc_next_frame(void *rc, lp_frame_info *out) {
    lp_render_param p; p.type = P_NEXT_FRAME_INFO; p.data = out;
    return mpv_render_context_get_info(rc, p);
}

static int lp_rc_render(void *rc, unsigned int fbo, int w, int h, int flip, int block) {
    lp_gl_fbo f; f.fbo = (int)fbo; f.w = w; f.h = h;
    f.internal_format = 0;  // 0 = 让 mpv 自己问 GL 要;宿主的 FBO 格式由宿主定
    int fy = flip, bl = block;
    lp_render_param ps[4];
    ps[0].type = P_GL_FBO;                 ps[0].data = &f;
    ps[1].type = P_FLIP_Y;                 ps[1].data = &fy;
    ps[2].type = P_BLOCK_FOR_TARGET_TIME;  ps[2].data = &bl;
    ps[3].type = P_INVALID;                ps[3].data = 0;
    return mpv_render_context_render(rc, ps);
}
*/
import "C"

import (
	"errors"
	"fmt"
	"math"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unsafe"

	"linplayer/core/bus"
	"linplayer/core/paths"
)

// 一个进程只能有一条 GL 通道(SPEC §7.2 约束 4),所以是全局单例而不是句柄。
var (
	mpvMu       sync.Mutex
	mpvCallMu   sync.RWMutex // 保护 mpvH 的在途 CGO 调用（读锁使用，写锁置空并销毁）
	mpvWG       sync.WaitGroup
	mpvH        unsafe.Pointer // mpv_handle*
	rctx        unsafe.Pointer // mpv_render_context*
	rctxSet     atomic.Bool    // 起播要等它(SPEC §7.2 约束 6)

	renderCalls  atomic.Int64
	swapCalls    atomic.Int64
	advanceCalls atomic.Int64
	drainStop    atomic.Bool
	drainStopCh  atomic.Pointer[chan struct{}]
)

// baseOptions 是 mpv 起手的选项表。
//
// ★★ **抽成纯函数是为了能被测试钉住**,不是为了好看。N1(CVE-2026-8461 的
// magicyuv 防护)已经因为一次重构静默丢过一回 —— 丢了之后编译绿、单测绿、
// 运行时也不报错,只是那条防护没了。文档提醒防不住重构,只有测试能。
// 见 player_options_test.go。
func baseOptions(hwdec, shaderCacheDir, confDir string) [][2]string {
	opts := [][2]string{}
	if confDir != "" {
		/* ☠☠ **不给 config-dir,用户那份 mpv.conf 就是一张废纸。** libmpv 默认
		   `config=no`:设置页写完文件、返回成功,而 mpv 从头到尾没读过它 ——
		   一个装成功能的入口。
		   ★ 排在最前面是**故意**的:mpv 解析配置文件时带 PRESERVE_CMDLINE,
		     我们在 init 之前设的选项赢(probeConfDirPrecedence 实测钉住)。
		     顺序在这里不改变结果,但读代码的人得知道谁盖谁。 */
		opts = append(opts, [2]string{"config", "yes"}, [2]string{"config-dir", confDir},
			/* ☠ **默认键位必须关掉。** 壳现在会把自己没用掉的键 keypress 给 mpv
			   (见 PlayerPage.ForwardToMpv,那是 input.conf 生效的唯一通路),
			   一开默认键位,`q` 当场把播放器退了、`s` 悄悄截一张图 —— 而这些键
			   在此之前**一个都到不了 mpv**,所以关掉不是减功能,是维持原样。
			   用户自己在 input.conf 里写的那几条照常生效。 */
			[2]string{"input-default-bindings", "no"})
	}
	opts = append(opts,
		[2]string{"vo", "libmpv"},
		[2]string{"hwdec", hwdec},
		[2]string{"terminal", "no"},
		// 关闭内置 youtube-dl/yt-dlp hook：所有播放地址均由核心层解析直传，
		// 开启时任意上游 HTTP 404/403 都会触发 ytdl 子进程拉起失败并掩盖真实错误。
		[2]string{"ytdl", "no"},
		[2]string{"keep-open", "yes"},
		// 播放期间禁止触发系统屏保/息屏(配合宿主层 SetThreadExecutionState 双保险,解决笔记本播放中自动待机)
		[2]string{"stop-screensaver", "yes"},
		// N1:CVE-2026-8461。迁移必带清单的第一条,在这里就带上,别等以后补
		[2]string{"vd", "-magicyuv"},
		/* ☠ **`index` 这个默认值对图形字幕等于没开。** mkv 的 cue 索引通常只给
		   视频轨,字幕轨没有条目 —— 于是 `index` 档判定「没索引」,预读就不做。
		   而 PGS 这类字幕包稀疏、每包持续好几秒:seek 落在一句字幕的中间时,
		   那一包在 seek 点之前,永远不会被解出来。表现正是「时不时不出现」,
		   而下一句照常出来,所以看着像随机。代价是每次 seek 多读一小段。 */
		[2]string{"demuxer-mkv-subtitle-preroll", "yes"},
		/* ☠ 预读**回溯多远**才是决定性的那个数,而它的默认值是 1 秒。
		   PGS 一句字幕常驻 4~8 秒:seek 落在第 5 秒时,那一包在 4 秒前,
		   1 秒的回溯够不着 —— 于是「开了预读还是时不时不出现」。
		   给 8 秒;代价是每次 seek 多解一小段字幕包,图形字幕本来就稀疏。 */
		[2]string{"demuxer-mkv-subtitle-preroll-secs", "8"},
	)
	if shaderCacheDir != "" {
		// libmpv 没有配置目录,这两项不显式给就**不缓存**:每次起播重编整条
		// Anime4K CNN 链,表现是开着超分时第一秒卡一下(mpv 发行版卫生那条)。
		opts = append(opts,
			[2]string{"gpu-shader-cache", "yes"},
			[2]string{"gpu-shader-cache-dir", shaderCacheDir})
	}
	return opts
}

// checkOptionNames 拿一个**临时** mpv 句柄把选项逐条试一遍,返回 libmpv 不认的那些。
//
// ★ 它只被测试调用,却必须住在非测试文件里 —— Go 不允许 `_test.go` 里 `import "C"`。
// 判据来源:实测 libmpv(client api 2.5)对不存在的选项名返回 -5(option not found),
// 对 `vd` / `gpu-shader-cache-dir` / `gpu-shader-cache` 都返回 0。
func checkOptionNames(opts [][2]string) []string {
	h := C.mpv_create()
	if h == nil {
		return []string{"mpv_create 失败"}
	}
	defer C.mpv_terminate_destroy(h)
	var bad []string
	for _, kv := range opts {
		ck, cv := C.CString(kv[0]), C.CString(kv[1])
		r := C.mpv_set_option_string(h, ck, cv)
		C.free(unsafe.Pointer(ck))
		C.free(unsafe.Pointer(cv))
		if r < 0 {
			bad = append(bad, fmt.Sprintf("%s=%s(错误码 %d)", kv[0], kv[1], int(r)))
		}
	}
	return bad
}

// probeConfDirPrecedence 实测:用户的 mpv.conf 会不会顶掉我们在 init 之前设的选项。
//
// ★★ 这不是好奇心。开了 config-dir 之后,一份写着 `vo=gpu` 的 mpv.conf 如果能盖掉
// `vo=libmpv`,桌面端就是**全程黑屏且一条错都不报**。所以「谁盖谁」必须是实测事实,
// 不是从文档推的。和 checkOptionNames 一样住在非测试文件里:`_test.go` 不能 import "C"。
//
// ours 为空 = 我们不设这一项(用来反向确认探针**真的**读到了配置文件)。
// 返回 init 之后 key 的实际取值(取不到返回空串)。
func probeConfDirPrecedence(confDir, key, ours string) string {
	h := C.mpv_create()
	if h == nil {
		return ""
	}
	defer C.mpv_terminate_destroy(h)
	set := func(k, v string) {
		ck, cv := C.CString(k), C.CString(v)
		C.mpv_set_option_string(h, ck, cv)
		C.free(unsafe.Pointer(ck))
		C.free(unsafe.Pointer(cv))
	}
	set("terminal", "no")
	set("config", "yes")
	set("config-dir", confDir)
	set("vo", "null")
	if ours != "" {
		set(key, ours)
	}
	if rc := C.mpv_initialize(h); rc < 0 {
		return ""
	}
	ck := C.CString(key)
	defer C.free(unsafe.Pointer(ck))
	got := C.mpv_get_property_string(h, ck)
	if got == nil {
		return ""
	}
	defer C.mpv_free(unsafe.Pointer(got))
	return C.GoString(got)
}

// ensureMpv 起 mpv 但**不起播**。
//
// ★ 起播必须排在 lp_gl_init 之后(SPEC §7.2 约束 6):`vo=libmpv` 在 render context
// 存在之前初始化是致命失败且 mpv 不重试,宿主只看到「全程黑屏 + wants_redraw 恒 0」。
// 挡住这件事是**核心层的责任**,见 waitRenderCtx。
func ensureMpv() int32 {
	mpvMu.Lock()
	defer mpvMu.Unlock()
	if mpvH != nil {
		return 0
	}
	h := C.mpv_create()
	if h == nil {
		return -1
	}
	hw := os.Getenv("LP_HWDEC")
	if hw == "" {
		hw = "auto"
	}
	// 着色器缓存目录得先存在,mpv 不会替我们建。建不出来就不给这个路径 ——
	// 给一个建不出来的路径,mpv 每帧都会去试,反而更糟。
	sc := paths.ShaderCacheDir()
	if err := os.MkdirAll(sc, 0o755); err != nil {
		bus.Logf("warn", "着色器缓存目录建不出来,本次运行不缓存: %v", err)
		sc = ""
	}
	// 平台专属选项追加在后面(后写的赢)。桌面返回 nil,所以 baseOptions 的
	// 输出一字不变;安卓在这里换 vo 并带上软解调优与字幕字体目录。
	opts := append(baseOptions(hw, sc, ensureConfDir()), platformOptions()...)
	// 日志走 LP_MPV_LOG 门控:log-file 会把 mpv+ffmpeg 钉在 debug 级
	if lp := os.Getenv("LP_MPV_LOG"); lp != "" {
		opts = append(opts, [2]string{"log-file", lp}, [2]string{"msg-level", "all=v"})
	}
	for _, kv := range opts {
		ck, cv := C.CString(kv[0]), C.CString(kv[1])
		r := C.mpv_set_option_string(h, ck, cv)
		C.free(unsafe.Pointer(ck))
		C.free(unsafe.Pointer(cv))
		/* ★★ 返回码**必须看**。这是 N13 记下的「静默失效的机制源头」:
		   选项名写错、或者 libmpv 升级把它改名了,mpv 只是返回 -5 就完事,
		   代码路径一切正常、编译绿、单测绿 —— 而那条 CVE 防护已经没了。
		   N1 就是这么丢过一次的。 */
		if r < 0 {
			bus.Logf("error", "mpv 选项没设上:%s=%s(错误码 %d)—— 这一项的功能现在是关的", kv[0], kv[1], int(r))
		}
	}
	if C.mpv_initialize(h) < 0 {
		C.mpv_terminate_destroy(h)
		return -1
	}
	/* ★ 订阅 error 级日志。**这是「shader 编译失败」唯一的出口** ——
	   mpv 不会把它写进任何属性,也不会让 set 失败:选项照收、画面照渲染,
	   只是渲染出来的是一片纯色。2026-09-02 真机撞到:开 ak_sharp 之后整屏变蓝。 */
	ck := C.CString("error")
	C.mpv_request_log_messages(h, ck)
	C.free(unsafe.Pointer(ck))

	drainStop.Store(false)
	stopCh := make(chan struct{})
	drainStopCh.Store(&stopCh)

	mpvCallMu.Lock()
	mpvH = h
	mpvCallMu.Unlock()

	mpvWG.Add(2)
	go drainEvents(h)
	go pumpStatus()
	return 0
}

// drainEvents 是 mpv 的事件线程。光渲染不取事件,mpv 的队列会一直堆着。
//
// ★ 这条线程和 GL 线程必须是两条(SPEC §7.2 约束 1)。
// 它自己也要有 panic 边界:这条线程死了 = 播放状态永远不再更新而画面还在动,最难查。
func drainEvents(h unsafe.Pointer) {
	defer mpvWG.Done()
	defer func() {
		if r := recover(); r != nil {
			bus.Logf("error", "mpv 事件线程 panic: %v", r)
		}
	}()
	for !drainStop.Load() {
		ev := C.mpv_wait_event(h, 0.1)
		if drainStop.Load() {
			break
		}
		if ev == nil {
			continue
		}
		switch int(C.lp_event_id(ev)) {
		case evFileLoaded:
			onFileLoaded()
		case evLogMessage:
			if t := C.lp_event_log_text(ev); t != nil {
				txt := C.GoString(t)
				noteMpvLog(txt)
				/* 补帧按模块名认:正文里多半不带「vapoursynth」这个词
				   (比如 `Script evaluation failed`),只看正文会漏掉脚本报错 */
				pfx := ""
				if p := C.lp_event_log_prefix(ev); p != nil {
					pfx = C.GoString(p)
				}
				noteInterpLog(pfx, txt)
				noteLastError(txt)
				/* ★ 订阅的是 error 级,所以每一条都值得往外走。
				   原来只有 shader 编译错误被留下,别的**一个字都不出来** ——
				   而「起播失败」在界面上只是一直黑屏,mpv 明明报了原因却没人看得到。
				   这和「核心层日志一开始一个字都没往外走」是同一个坑。 */
				bus.Logf("warn", "mpv: %s", strings.TrimSpace(txt))
			}
		case evEndFile:
			// keep-open=yes 只抑制正常播完（MPV_END_FILE_REASON_EOF=0）；
			// 当起播/打开/解码出错（MPV_END_FILE_REASON_ERROR=4）时，libmpv 仍会发 END_FILE
			// 且 eof-reached 保持 false。不转发给 UI 就会永远黑屏转圈不报错。
			reason := int(C.lp_event_end_file_reason(ev))
			errCode := int(C.lp_event_end_file_error(ev))
			if reason == 4 {
				hwdecGuardDisarm()
				msg := LastMpvError()
				bus.Logf("error", "mpv 起播/播放失败 reason=%d error=%d: %s", reason, errCode, msg)
				bus.Emit("player.error", map[string]any{
					"reason":  reason,
					"error":   errCode,
					"message": msg,
				}, "")
			} else {
				bus.Logf("info", "mpv END_FILE reason=%d error=%d", reason, errCode)
			}
		}
	}
}

// mpv 事件 id(client.h)。
//
// ☠☠ **evFileLoaded 曾经写成 6,而 6 是 START_FILE,8 才是 FILE_LOADED。**
// 后果:onFileLoaded 里的 sub-add 在文件还没打开时就发出去,mpv 回 -12,
// 那条错只进日志 —— 外挂字幕「挂了等于没挂」,一句报错都没有。
// 这正是仓库里 mpv-loadfile-async-subadd 那条经验写过的坑,换栈时又踩了一遍。
//
// ★ 实测顺序(ctypes 直打 libmpv):6 → 8 → 17 → 21。别照记忆写。
const (
	evLogMessage      = 2
	evStartFile       = 6
	evEndFile         = 7
	evFileLoaded      = 8
	evPlaybackRestart = 21
)

// pumpStatus 4 Hz 推 player.status —— 高频状态事件,队列里会被原地合并(SPEC §5.11)。
//
// ☠☠ **闸必须是 `videoOutReady()`,不能直接读 `rctxSet`。**
// `rctxSet` 是**桌面通道 B** 的 render context 标志,只有 `GLInit` 会置位;
// 安卓走通道 A(SurfaceView / wid),那条路上 `GLInit` 一次都不调 ——
// 于是这里恒 continue,`player.status` 在安卓上**一条都发不出去**。
// 表现:mpv 正常出画出声,而 UI 因为「位置一直是 0」永远撤不掉起播黑幕,
// 用户看到的是「有声音、没画面、一直正在缓冲」,退场动画里却能瞥见几帧画面
// (黑幕跟着页面淡出,底下的 SurfaceView 就露出来了)。一条错都不报。
// `videoOutReady()` 是平台抽象(surface_android.go / surface_other.go 各一份),
// 起播闸(见 PlayFile)用的就是它 —— 两处必须是同一个判据。
//
// ★ `paused` / `buffering` 是 UI 直接读的字段。不发的表现是暂停按钮状态永远反着,
// 以及起播兜底那句 `if (!buffering)` 永远不成立。
func pumpStatus() {
	defer mpvWG.Done()
	defer func() {
		if r := recover(); r != nil {
			bus.Logf("error", "mpv 状态线程 panic: %v", r)
		}
	}()
	t := time.NewTicker(250 * time.Millisecond)
	defer t.Stop()
	var stopCh <-chan struct{}
	if p := drainStopCh.Load(); p != nil {
		stopCh = *p
	}
	for !drainStop.Load() {
		if stopCh != nil {
			select {
			case <-t.C:
			case <-stopCh:
				return
			}
		} else {
			<-t.C
		}
		if drainStop.Load() {
			return
		}
		if !videoOutReady() {
			continue
		}
		f := statusFields(prop, propF, renderCalls.Load())
		if pos, ok := f["position"].(float64); ok {
			paused, _ := f["paused"].(bool)
			buffering, _ := f["buffering"].(bool)
			eof, _ := f["eof"].(bool)
			hwdecGuardObserveProgress(pos, paused, buffering, eof)
		}
		// item_id 让插件那边认得出「换集了」(SPEC 9.1 的 player.episodeChange)。
		// 没在播时是空串 —— 空串和「有条目但 id 取不到」要分得开,所以不发 nil
		if t := Current(); t != nil {
			f["item_id"] = t.ItemID
		} else {
			f["item_id"] = ""
		}
		if spans := cachedSpans(); len(spans) > 0 {
			f["cached"] = spans
		}
		f["cached_kind"] = cachedKind()
		bus.Emit("player.status", f, "player.status")
	}
}

// statusFields 把 mpv 的属性折成 UI 那边读的那张表。
//
// 抽成纯函数只为一件事:**属性名拼错在真机上是看不出来的**。
// `pause` 写成 `paused` 的表现是暂停按钮状态恒反,
// `paused-for-cache` 写错的表现是起播那句 4 秒兜底永远不放行 ——
// 两个都不报错,而单测能当场逮住。
func statusFields(get func(string) string, getF func(string) float64, fps int64) map[string]any {
	pos := getF("time-pos")
	bufTime := getF("demuxer-cache-time")
	if bufDur := getF("demuxer-cache-duration"); bufDur > 0 && pos+bufDur > bufTime {
		bufTime = pos + bufDur
	}
	return map[string]any{
		"position":    pos,
		"duration":    getF("duration"),
		"paused":      get("pause") == "yes",
		"buffering":   get("paused-for-cache") == "yes",
		"eof":         get("eof-reached") == "yes",
		"buffered":    bufTime,
		"cache_speed": getF("cache-speed"),
		"volume":      getF("volume"),
		"mute":        get("mute") == "yes",
		"dropped":     getF("frame-drop-count"),
		"hwdec":       get("hwdec-current"),
		"renderFps":   fps,
	}
}

func prop(name string) string {
	mpvCallMu.RLock()
	defer mpvCallMu.RUnlock()
	h := mpvH
	if h == nil {
		return ""
	}
	cn := C.CString(name)
	defer C.free(unsafe.Pointer(cn))
	p := C.mpv_get_property_string(h, cn)
	if p == nil {
		return ""
	}
	s := C.GoString(p)
	C.mpv_free(unsafe.Pointer(p))
	return s
}

// propF 读一个数值属性。
//
// ☠☠ **NaN / ±Inf 一律折成 0。**
// mpv 在文件还没装好、或者流不可 seek 的时候会把 duration / time-pos 报成
// `nan` —— 而 `encoding/json` 序列化 NaN 会**直接报错**,于是
// `player.status` 那条事件整条发不出去(日志里只有一行
// 「事件 player.status 序列化失败: json: unsupported value: NaN」,
// 而 UI 那边只是「状态不更新」,没有任何别的迹象)。
// 2026-09-03 真机自检里每秒刷一条这个错,而所有功能看起来都正常。
//
// ★ 折成 0 而不是 -1:调用方(进度条、时长、倍速)对 0 的处理本来就是
//
//	「还不知道,先不画」,而 -1 会被当成一个合法的负数位置。
func propF(name string) float64 {
	var f float64
	_, _ = sscanFloat(prop(name), &f)
	if math.IsNaN(f) || math.IsInf(f, 0) {
		return 0
	}
	return f
}

// ---------------------------------------------------------------- 通道 B 的 5 个

// GLInit 绑定 GL 上下文,建 mpv render context(SPEC §5.1 第 3 组)。
func GLInit(getProcAddress unsafe.Pointer, ctx unsafe.Pointer) int32 {
	if getProcAddress == nil {
		return -3
	}
	if r := ensureMpv(); r != 0 {
		bus.Logf("error", "mpv 起不来")
		return -99
	}
	mpvMu.Lock()
	defer mpvMu.Unlock()
	if rctx != nil {
		return 0 // 幂等
	}
	var out unsafe.Pointer
	mpvCallMu.RLock()
	h := mpvH
	var rcCreate C.int = -1
	if h != nil {
		rcCreate = C.lp_rc_create(&out, h, getProcAddress, ctx)
	}
	mpvCallMu.RUnlock()
	if rcCreate < 0 {
		bus.Logf("error", "mpv_render_context_create 失败")
		return -99
	}
	rctx = out
	rctxSet.Store(true)
	bus.Logf("info", "视频通道 B 已就绪(render context 已建立)")
	logGLIdentity(getProcAddress, ctx)
	return 0
}

// logGLIdentity 把 GL 的自我介绍打进日志。
//
// ☠ 着色器方言跟渲染后端走:同一份 .glsl 在 libplacebo 上跑得好好的,
// 换到 ANGLE 的 GLES 上可能编不过、或者编过了但那一趟 pass 根本没法 dispatch
// (计算着色器就是这样),而返回码、属性、挂载数**全是绿的**。
// 之前每次「超分没效果」都得靠猜是哪一层,现在这一行直接给答案 ——
// 顺带也是「有没有跑在独显上」的判据(GL_RENDERER 里就是显卡名)。
func logGLIdentity(gpa, ctx unsafe.Pointer) {
	var ver, rend, glsl *C.char
	C.lp_gl_strings(gpa, ctx, &ver, &rend, &glsl)
	if ver == nil && rend == nil {
		bus.Logf("warn", "问不到 GL 自己是谁(get_proc_address 不给 glGetString)—— "+
			"着色器出问题时这一层就查不了")
		return
	}
	bus.Logf("info", "GL 后端:%s | 显卡:%s | 着色器语言:%s",
		C.GoString(ver), C.GoString(rend), C.GoString(glsl))
}

/*
GLWantsRedraw 有没有新帧。**宿主已经不拿它决定画不画了** —— 见 GLRender 上面那段:

	跳过 render 的那一个合成帧,宿主的 FBO 里是黑的。留着它只为分统计口径。
*/
func GLWantsRedraw() int32 {
	mpvMu.Lock()
	rc := rctx
	mpvMu.Unlock()
	if rc == nil {
		return 0
	}
	if C.mpv_render_context_update(rc)&1 != 0 {
		return 1
	}
	return 0
}

/*
lead:这一帧被推上屏的时刻,比 mpv 给的呈现时刻早多少毫秒。

	它就是**画面比声音早多少** —— block_for_target_time=1 时 mpv 在 render 里等到点
	才放行,所以恒为 0;设成 0 之后我们拿到帧就画,早多少完全取决于 mpv 提前多久交货。
	2026-09-05 实测:提前约一帧(24fps 片子 ≈ +36ms),而且**改不掉** ——
	`video-latency-hacks=yes` 试过,render 仍然堵 38.4ms,mpv 照样提前一帧交。

	☠ 单位是**纳秒**,和 mpv_get_time_ns 同基,不是 render.h 注释里写的 mpv_get_time_us。
	  按微秒算会得到 99 万毫秒,然后被护栏静默丢光 —— 这里对不上量纲就吼一声,不许静默。
*/
var (
	leadMu  sync.Mutex
	leadN   int64
	leadSum float64
	leadBad atomic.Int64
)

func noteLead(rc unsafe.Pointer) {
	mpvCallMu.RLock()
	h := mpvH
	if h == nil {
		mpvCallMu.RUnlock()
		return
	}
	var fi C.lp_frame_info
	if C.lp_rc_next_frame(rc, &fi) < 0 || fi.target_time == 0 ||
		uint64(fi.flags)&C.FRAME_REDRAW != 0 {
		mpvCallMu.RUnlock()
		return // 重画帧没有呈现时刻,不是节奏的一部分
	}
	nowNs := int64(C.mpv_get_time_ns(h))
	mpvCallMu.RUnlock()
	ms := float64(int64(fi.target_time)-nowNs) / 1e6
	if ms > 2000 || ms < -2000 {
		if leadBad.Add(1)%600 == 1 {
			bus.Logf("warn", "[提前量] target_time 和本地时钟差 %.0fms —— libmpv 多半换了单位", ms)
		}
		return
	}
	leadMu.Lock()
	leadN++
	leadSum += ms
	leadMu.Unlock()
}

// Lead 画面比 mpv 给的呈现时刻平均早多少毫秒,和样本数。
// ★ 门禁要看样本数:样本为 0 时均值是 0,而 0 恰好满足「偏差很小」。
func Lead() (mean float64, n int64) {
	leadMu.Lock()
	defer leadMu.Unlock()
	if leadN < 2 {
		return 0, leadN
	}
	return leadSum / float64(leadN), leadN
}

// GLRender 渲一帧到宿主给的 FBO。
func GLRender(fbo uint32, w, h, flipY int32) int32 {
	mpvMu.Lock()
	rc := rctx
	mpvMu.Unlock()
	if rc == nil {
		return -1
	}
	/* block_for_target_time=0:**等待已经挪到 GLWantsRedraw 里了**,这里不许再等。

	   2026-09-04 也把它设成过 0,当天被打回(「暂停了画面还是在抽搐」)——
	   区别在于那次只是把等待删掉,帧改成按解码完成时刻上屏;这次是把等待
	   搬到了合成线程之外,授时判据仍然是 mpv 给的 target_time。见 GLWantsRedraw。

	   在这里等的代价是量过的:24fps 的片子,合成线程 90% 的时间堵在这一行里。 */
	block := C.int(1)
	if os.Getenv("LP_BLOCK_FOR_TARGET_TIME") == "0" {
		block = 0
	}
	/* 先问一句「这一次会不会推进一帧」。**不是拿来决定画不画的**(那条路已经废了),
	   只是分统计口径:重画也算进出帧节奏的话,量出来的是合成帧率不是出帧节奏。 */
	advance := C.mpv_render_context_update(rc)&1 != 0
	if advance {
		noteLead(rc) // 必须在 render 之前问 —— render 一跑,这一帧就不是「下一帧」了
	}
	t0 := time.Now()
	r := C.lp_rc_render(rc, C.uint(fbo), C.int(w), C.int(h), C.int(flipY), block)
	noteRenderCost(float64(time.Since(t0).Microseconds()) / 1000)
	renderCalls.Add(1)
	if advance {
		advanceCalls.Add(1)
		noteCadence()
	}
	if r < 0 {
		return -99
	}
	return 0
}

// glSwapped 报告「上一帧真的上屏了」。
// S1.2 实测漏调它在本机复现不出掉帧,但它是 mpv 规定的上报口且代价为零,继续调。
// GLSwapped 报告上一帧已上屏。
func GLSwapped() {
	mpvMu.Lock()
	rc := rctx
	mpvMu.Unlock()
	if rc == nil {
		return
	}
	C.mpv_render_context_report_swap(rc)
	swapCalls.Add(1)
}

// GLUninit 解绑并销毁 render context。必须在销毁 GL 上下文之前调,且阻塞返回。
func GLUninit() {
	mpvMu.Lock()
	rc := rctx
	rctx = nil
	rctxSet.Store(false)
	mpvMu.Unlock()
	if rc != nil {
		C.mpv_render_context_free(rc) // 本身就阻塞到 mpv 不再碰这个 GL 上下文
	}
}

// ---------------------------------------------------------------- 播放命令

// waitRenderCtx 是 SPEC §7.2 约束 6 的落实:**核心层把起播挡到 render context 就绪之后**,
// 不指望每个端自觉。超时就明确报错,而不是发出去一条注定黑屏的 loadfile。
func waitRenderCtx(d time.Duration) bool {
	deadline := time.Now().Add(d)
	for time.Now().Before(deadline) {
		if videoOutReady() {
			return true
		}
		time.Sleep(20 * time.Millisecond)
	}
	return false
}

// command 发一条 mpv 命令。可变参数,自己管 C 字符串的生命周期。
func command(args ...string) error {
	mpvCallMu.RLock()
	defer mpvCallMu.RUnlock()
	h := mpvH
	if h == nil {
		return errors.New("mpv 未就绪")
	}
	cargs := make([]*C.char, 0, len(args)+1)
	for _, a := range args {
		ca := C.CString(a)
		defer C.free(unsafe.Pointer(ca))
		cargs = append(cargs, ca)
	}
	cargs = append(cargs, nil)
	if C.mpv_command(h, (**C.char)(unsafe.Pointer(&cargs[0]))) < 0 {
		return fmt.Errorf("mpv 命令失败: %v", args)
	}
	return nil
}

// setProp 设一个 mpv 属性。
//
// ★ 失败只记日志不返回错误:这些属性有的在没在播时设不上(mpv 会拒),
// 那是正常的,不该让调用方以为整件事失败了。
func setProp(name, value string) {
	mpvCallMu.RLock()
	defer mpvCallMu.RUnlock()
	h := mpvH
	if h == nil {
		return
	}
	cn, cv := C.CString(name), C.CString(value)
	defer C.free(unsafe.Pointer(cn))
	defer C.free(unsafe.Pointer(cv))
	if C.mpv_set_property_string(h, cn, cv) < 0 {
		bus.Logf("debug", "mpv 属性设不上 %s=%s(没在播时是正常的)", name, value)
	}
}

// Prop 读一个 mpv 属性(字符串)。给命令层用。
func Prop(name string) string { return prop(name) }

func playFile(path string) error {
	// 上一部片的报错不能算在这一部头上 —— 那会让排查指向一个早就过去的问题
	ClearMpvError()
	if r := ensureMpv(); r != 0 {
		return errors.New(mpvDownMsg)
	}
	if !waitRenderCtx(5 * time.Second) {
		return errors.New("视频通道未就绪:UI 还没调 lp_gl_init。起播必须排在它之后(SPEC §7.2 约束 6)")
	}
	/* 把落库的字幕样式压回刚起来的 mpv。**放在这里不放 ensureMpv 里**:
	   ensureMpv 全程持着 mpvMu,而 setProp 自己也要拿这把锁 —— 在里面调是死锁。 */
	applySubStyle()
	// 弹幕显示设置同理:它决定的是每一帧怎么排,而每次起播都是新的一轮布局
	loadDanmakuStyle()
	mpvCallMu.RLock()
	defer mpvCallMu.RUnlock()
	h := mpvH
	if h == nil {
		return errors.New("mpv 未就绪")
	}
	c1, c2 := C.CString("loadfile"), C.CString(path)
	defer C.free(unsafe.Pointer(c1))
	defer C.free(unsafe.Pointer(c2))
	argv := []*C.char{c1, c2, nil}
	if C.mpv_command(h, (**C.char)(unsafe.Pointer(&argv[0]))) < 0 {
		return errors.New("loadfile 失败")
	}
	return nil
}

// Close 关停 mpv。必须排在 GLUninit 之后。
func Close() {
	hwdecGuardDisarm()

	// 1. 先停后台线程信号，并立即唤醒阻塞中的 mpv_wait_event 与状态轮询 ticker
	drainStop.Store(true)
	if p := drainStopCh.Swap(nil); p != nil {
		close(*p)
	}
	mpvCallMu.RLock()
	if mpvH != nil {
		C.lp_mpv_wakeup(mpvH)
	}
	mpvCallMu.RUnlock()

	// 2. 等 drainEvents 与 pumpStatus 彻底退出后再销毁 mpvH，避免后台线程 UAF
	mpvWG.Wait()

	// 3. 持写锁置空 mpvH 并销毁，确保所有在途 CGO 调用全部返回
	mpvMu.Lock()
	mpvCallMu.Lock()
	h := mpvH
	mpvH = nil
	if h != nil {
		C.mpv_terminate_destroy(h)
	}
	mpvCallMu.Unlock()
	mpvMu.Unlock()
}

// SetSurface 是视频通道 A(SPEC §7.2)。实现按平台分:
// 安卓在 surface_android.go(真绑 mpv 的 wid),其余平台在 surface_other.go(桩)。

/*
★★ 出帧节奏。**「画面抽不抽搐」唯一量得出来的东西。**

	用户 2026-09-04 报「正常播放的画面都会抽搐」,而这件事:
	  · 截图看不出来 —— 抽搐是帧和帧之间的关系,截图只有一帧;
	  · mpv 的 avsync 也看不出来 —— 实测把 block_for_target_time 关掉,
	    它照样一路 0.0ms(音频时钟没受影响,受影响的是**画面上屏的时刻**)。
	    第一版判据就写在 avsync 上,反向注入之后是绿的 —— 一条假绿的门禁。

	真正变的是**相邻两次上屏之间隔了多久**:
	  · block=1:mpv 阻塞到该帧的呈现时刻才返回,间隔贴着帧间隔走;
	  · block=0:解码完就交,间隔随解码耗时上下跳 —— 那就是抽搐。

	所以量**间隔的标准差**(抖动)。★ 不是量平均帧率:抽搐的时候平均帧率是对的。
*/
var (
	cadMu    sync.Mutex
	cadLast  int64 // 上一次 render 的时刻(ns)
	cadN     int64
	cadSum   float64 // 毫秒
	cadSumSq float64
)

func noteCadence() {
	now := time.Now().UnixNano()
	cadMu.Lock()
	if cadLast > 0 {
		d := float64(now-cadLast) / 1e6
		// ★ 丢掉大空档:暂停、切页、窗口最小化都会留下几百毫秒的洞,
		//   把它们算进去的话标准差被这几个洞主导,真正的抖动反而看不见了。
		if d > 0 && d < 200 {
			cadN++
			cadSum += d
			cadSumSq += d * d
		}
	}
	cadLast = now
	cadMu.Unlock()
}

/*
renderCost:lp_rc_render **这一次调用本身**耗了多久(毫秒)。

	量这个是因为 block_for_target_time=1 的语义就是「阻塞到该帧的呈现时刻」——
	而这个调用跑在宿主的合成/UI 线程上。它堵多久,整个界面就有多久画不了新东西。
	2026-09-04 那次「合成线程被堵 83ms」是猜的,从来没量过,于是拿这个猜测去动了
	mpv 的默认值,把正常播放弄坏了。这次先有数再动手。
*/
var (
	rcMu   sync.Mutex
	rcN    int64
	rcSum  float64
	rcMax  float64
	rcSlow int64 // 超过 16ms = 至少错过一个 60Hz 合成帧
)

func noteRenderCost(ms float64) {
	rcMu.Lock()
	rcN++
	rcSum += ms
	if ms > rcMax {
		rcMax = ms
	}
	if ms > 16 {
		rcSlow++
	}
	rcMu.Unlock()
}

// RenderCost 累计耗时 / 最大 / 超过 16ms 的次数 / 样本数。给的是**累计量**:
// 要某一段的均值,读两次做差。
func RenderCost() (sum, max float64, slow, n int64) {
	rcMu.Lock()
	defer rcMu.Unlock()
	return rcSum, rcMax, rcSlow, rcN
}

// AdvanceCalls 其中有多少次真的推进了一帧。和 renderCalls 一比 = 一帧画面被重复画了几遍。
func AdvanceCalls() int64 { return advanceCalls.Load() }

// ResetCadence 换片 / 起播时清零。
func ResetCadence() {
	cadMu.Lock()
	cadLast, cadN, cadSum, cadSumSq = 0, 0, 0, 0
	cadMu.Unlock()
}

// Cadence 出帧节奏:平均间隔、抖动(标准差)、样本数,单位毫秒。
func Cadence() (mean, jitter float64, n int64) {
	cadMu.Lock()
	defer cadMu.Unlock()
	if cadN < 2 {
		return 0, 0, cadN
	}
	mean = cadSum / float64(cadN)
	v := cadSumSq/float64(cadN) - mean*mean
	if v < 0 {
		v = 0
	}
	return mean, math.Sqrt(v), cadN
}
