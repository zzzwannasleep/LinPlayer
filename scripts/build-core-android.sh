#!/usr/bin/env bash
# 交叉编译核心层 lpcore 给 Android(每个 ABI 一份 liblpcore.so)。
#
#   bash scripts/build-core-android.sh [abi ...]      # 默认只有 arm64-v8a(x86_64 要显式传)
#
# 前置:
#   · source scripts/env.sh(Go 工具链)
#   · bash scripts/fetch-libmpv-android.sh(libmpv.so —— cgo 要拿它来链)
#   · Android NDK(ANDROID_NDK_HOME 或 %LOCALAPPDATA%/Android/Sdk/ndk/<版本>)
#
# 产物:apps/android/shared/src/main/jniLibs/<abi>/liblpcore.so
#
# ★ 安卓侧**不用 zig**(env.sh 里那个是给 Windows/Linux 的),走 NDK 自带的 clang ——
#   NDK 的 clang 包装脚本已经把 sysroot、目标三元组、API level 都钉好了,
#   拿 zig 去凑等于自己重写一遍那些参数,错了的表现是链接期找不到 __android_log_print 这类符号。
#
# ★ strip:不 strip 的 .so 带着全部调试信息,APK 会从 21MB 涨到 105MB(栽过)。
#   `-ldflags "-s -w"` 去掉 Go 侧的符号表与 DWARF,再用 llvm-strip 扫一遍 C 侧留下的。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=/dev/null
source "$ROOT/scripts/env.sh"
# shellcheck source=/dev/null
source "$ROOT/scripts/toolchain.env"

MIN_API="${LP_ANDROID_MIN_API:-24}"
JNILIBS_ROOT="${LP_ANDROID_JNILIBS_ROOT:-$ROOT/apps/android/shared/src/main/jniLibs}"
ABIS=("$@")
# ★ 默认只编 arm64-v8a【用户定 2026-09-06】。x86_64 只有模拟器用得上,
#   32 位留给 TV。要别的 ABI 就当参数传进来,映射表都还在。
[ ${#ABIS[@]} -eq 0 ] && ABIS=(arm64-v8a)

# ---- 找 NDK ----------------------------------------------------------------
find_ndk() {
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${LOCALAPPDATA:-}/Android/Sdk}}"
  # 优先钉死 scripts/toolchain.env 声明的统一 NDK 版本（LP_ANDROID_NDK 可手动覆盖）：
  # 装了多个 NDK 时「用哪个」不能靠运气 —— 靠运气的表现是换台机器编出来的 .so
  # 链的是另一个 libc++,而两边都编得过。未安装目标版本时才回退环境变量/最高版本。
  local pref="${LP_ANDROID_NDK:-${LP_ANDROID_NDK_VERSION:-28.2.13676358}}"
  local tag="${LP_ANDROID_NDK_TAG:-}"
  if [ -n "$sdk" ] && [ -d "$sdk/ndk/$pref" ]; then
    echo "$sdk/ndk/$pref"
    return
  fi
  # GitHub 的 ubuntu runner 设的是 ANDROID_NDK_ROOT / ANDROID_NDK,不是 ANDROID_NDK_HOME
  local v
  for v in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}" "${ANDROID_NDK:-}"; do
    if [ -n "$v" ] && [ -d "$v" ]; then
      if [ "$(basename "$v")" != "$pref" ]; then
        echo "⚠ 未找到统一 NDK $pref${tag:+ ($tag)}（检查路径: $sdk/ndk/$pref），回退使用环境变量 NDK: $v" >&2
      fi
      echo "$v"
      return
    fi
  done
  v="$(ls -1 "$sdk/ndk" 2>/dev/null | sort -V | tail -1 || true)"
  if [ -n "$v" ] && [ -d "$sdk/ndk/$v" ]; then
    echo "⚠ 未找到统一 NDK $pref${tag:+ ($tag)}（检查路径: $sdk/ndk/$pref），回退使用最高版本 NDK: $sdk/ndk/$v" >&2
    echo "$sdk/ndk/$v"
  fi
}
NDK="$(find_ndk)"
[ -n "$NDK" ] && [ -d "$NDK" ] || { echo "!! 找不到 Android NDK。设 ANDROID_NDK_HOME"; exit 1; }

case "$(uname -s)" in
  Linux*)  HOST_TAG=linux-x86_64 ;;
  Darwin*) HOST_TAG=darwin-x86_64 ;;
  *)       HOST_TAG=windows-x86_64 ;;
esac
TOOLBIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
[ -d "$TOOLBIN" ] || { echo "!! NDK 里没有 $TOOLBIN"; exit 1; }
echo "NDK: $NDK(API $MIN_API)"

# ---- 编译期凭据与版本号(和 build-core.sh 同口径)-----------------------------
SEAL="$( cd "$ROOT/core" && go run ./cmd/sealsecrets )"
# ★★ 打印**注入了哪几个**(只打变量名,不打值)。
#   没这一行的时候,「排行榜空白」到底是 CI 漏配、sealsecrets 封错,
#   还是运行时解不开,**三者在日志里长得一模一样**(都是一片安静)。
#   这行把第一种当场排掉。值绝不能打 —— CI 日志是公开的。
echo "编译期凭据: $(sed -E 's/=[^ ]*//g; s/-X //g' <<< "$SEAL" | tr ' ' '\n' | sed 's/.*\.//' | paste -sd' ' -)"
BASE_VER="$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$ROOT/apps/windows-slint/Cargo.toml" | head -n 1)"
LP_VER="${LP_VERSION:-${BASE_VER:-2.0.0}-dev}"
VER_FLAG="-X linplayer/core/system.Version=$LP_VER"
echo "版本: $LP_VER"

# 必须导出的符号:八个 C ABI 入口 + 七个 JNI 桥 + 十个 libass JNI 入口。
# libass 这些符号是 **Exo 内核特效字幕的全部入口**,
# 漏掉任何一个的表现是「装得上、能播、就是没有字幕」,而 APK 照样出得来。
LP_REQUIRED_SYMS="lp_abi_version lp_init lp_call lp_cancel lp_next_event lp_free lp_shutdown lp_set_surface
Java_xyz_linplayer_app_core_Native_abiVersion
Java_xyz_linplayer_app_core_Native_init
Java_xyz_linplayer_app_core_Native_call
Java_xyz_linplayer_app_core_Native_cancel
Java_xyz_linplayer_app_core_Native_nextEvent
Java_xyz_linplayer_app_core_Native_shutdown
Java_xyz_linplayer_app_core_Native_setSurface
Java_xyz_linplayer_app_core_Native_assOpen
Java_xyz_linplayer_app_core_Native_assOpenFile
Java_xyz_linplayer_app_core_Native_assChunk
Java_xyz_linplayer_app_core_Native_assSetSize
Java_xyz_linplayer_app_core_Native_assSetStyle
Java_xyz_linplayer_app_core_Native_assChanged
Java_xyz_linplayer_app_core_Native_assRender
Java_xyz_linplayer_app_core_Native_assClose
Java_xyz_linplayer_app_core_Native_assVersion
Java_xyz_linplayer_app_core_Native_assAddFont"

for abi in "${ABIS[@]}"; do
  case "$abi" in
    arm64-v8a)   GOARCH=arm64; TRIPLE=aarch64-linux-android ;;
    armeabi-v7a) GOARCH=arm;   TRIPLE=armv7a-linux-androideabi; export GOARM=7 ;;
    x86_64)      GOARCH=amd64; TRIPLE=x86_64-linux-android ;;
    x86)         GOARCH=386;   TRIPLE=i686-linux-android ;;
    *) echo "!! 不认识的 ABI: $abi"; exit 1 ;;
  esac

  MPVDIR="$ROOT/third_party/libmpv/android/$abi"
  [ -f "$MPVDIR/libmpv.so" ] || {
    echo "!! 缺 $MPVDIR/libmpv.so —— 先跑 bash scripts/fetch-libmpv-android.sh $abi"; exit 1; }

  OUT="$JNILIBS_ROOT/$abi"
  mkdir -p "$OUT"

  echo "== 编 $abi($GOARCH)=="
  # -landroid:ANativeWindow_* 在这里(视频通道 A,SPEC §7.2)
  # -Wl,-rpath 之类不写:安卓的动态链接器只认 APK 里的 lib/<abi>/,rpath 是噪音
  (
    cd "$ROOT/core"
    export CGO_ENABLED=1 GOOS=android GOARCH="$GOARCH"
    export CC="$TOOLBIN/$TRIPLE$MIN_API-clang"
    export CXX="$TOOLBIN/$TRIPLE$MIN_API-clang++"
    # Windows Git Bash 下 NDK clang 不认 MSYS /d/... 路径，转为 D:/...
    HOST_ROOT="$ROOT"
    HOST_MPVDIR="$MPVDIR"
    if command -v cygpath >/dev/null 2>&1; then
      HOST_ROOT="$(cygpath -m "$ROOT")"
      HOST_MPVDIR="$(cygpath -m "$MPVDIR")"
    fi
    export CGO_CFLAGS="-I$HOST_ROOT/third_party/libmpv"
    # -lavcodec:av_jni_set_java_vm 在 ffmpeg 自己的库里(自编 libmpv 的 ffmpeg 是动态库);
    # 单体 libmpv(x86_64 模拟器用的那份,ffmpeg 静态链在里面)没有 libavcodec.so,符号由 libmpv 自己导出
    AVCODEC="-lavcodec"; [ -f "$MPVDIR/libavcodec.so" ] || AVCODEC=""
    # arm64-v8a 强制 16KB ELF LOAD 页对齐（Android 15+ 16KB 设备要求）
    PAGE_ALIGN=""
    [ "$abi" = "arm64-v8a" ] && PAGE_ALIGN="-Wl,-z,max-page-size=16384"
    export CGO_LDFLAGS="-L$HOST_MPVDIR $AVCODEC -landroid -llog $PAGE_ALIGN"
    BUILD_TAGS=()
    if [ "${LP_NO_MIHOMO:-0}" = "1" ]; then
      BUILD_TAGS=(-tags no_mihomo)
      echo "  (未编入 Mihomo 内核: -tags no_mihomo)"
    fi
    go build -buildmode=c-shared "${BUILD_TAGS[@]}" -ldflags "-s -w $SEAL $VER_FLAG" -o "$OUT/liblpcore.so" ./ffi
  )

  # libmpv 和它依赖的 ffmpeg / libc++_shared 全要进 APK;先清掉旧的,免得上一版的 so 混进包里
  find "$OUT" -maxdepth 1 -name '*.so' ! -name 'liblpcore.so' -delete
  cp -f "$MPVDIR"/*.so "$OUT"/
  # 全部 .so 统一 strip（libmpv-android 预编译包里的 ffmpeg / libc++_shared 带着 ~80MB DWARF 调试段）
  "$TOOLBIN/llvm-strip" --strip-unneeded "$OUT"/*.so

  # 判据:ELF 机器类型对得上 + 16KB 页对齐(arm64-v8a) + 必要导出符号都在。
  # 少了任何一个,APK 照样打得出来,装上去才 UnsatisfiedLinkError 或 16KB 设备启动崩溃。
  "$TOOLBIN/llvm-readelf" -h "$OUT/liblpcore.so" | grep -E '^\s+Machine:'

  # 16KB ELF 页对齐门禁（Android 15+ 16KB 设备要求 arm64-v8a 所有 PT_LOAD 段 Align >= 0x4000）
  if [ "$abi" = "arm64-v8a" ]; then
    load_aligns="$("$TOOLBIN/llvm-readelf" -l "$OUT/liblpcore.so" | tr -d '\r' | awk '$1 == "LOAD" { print $NF }')"
    if [ -z "$load_aligns" ]; then
      echo "  !! 16KB 页对齐门禁失败: $OUT/liblpcore.so 未解析到任何 PT_LOAD 段"
      exit 1
    fi
    align_ok=1
    for align in $load_aligns; do
      if ! [[ "$align" =~ ^(0x[0-9a-fA-F]+|[0-9]+)$ ]] || (( align < 0x4000 )); then
        echo "  !! 16KB 页对齐门禁失败: $OUT/liblpcore.so 存在 PT_LOAD Align=$align (< 0x4000)"
        align_ok=0
      fi
    done
    if [ "$align_ok" != 1 ]; then
      "$TOOLBIN/llvm-readelf" -l "$OUT/liblpcore.so" | tr -d '\r' | grep -E 'Type|LOAD' || true
      exit 1
    fi
    echo "  16KB 页对齐检查通过: liblpcore.so PT_LOAD Align = $(echo "$load_aligns" | paste -sd' ' -)"
  fi

  # 打印关键 .so 的 .comment 工具链版本，方便 CI 日志一眼核对 NDK / clang 一致性
  echo "  -- 工具链版本 (.comment) --"
  for so_name in liblpcore.so libmpv.so libc++_shared.so; do
    if [ -f "$OUT/$so_name" ]; then
      comment_info="$("$TOOLBIN/llvm-readelf" -p .comment "$OUT/$so_name" 2>/dev/null | tr -d '\r' | grep -E 'clang version|Linker:' | sed -E 's/^\[[^]]*\][[:space:]]*//' | sort -u || true)"
      if [ -n "$comment_info" ]; then
        while IFS= read -r line; do
          echo "    $so_name: $line"
        done <<< "$comment_info"
      else
        echo "    $so_name: (无 .comment clang/Linker 记录)"
      fi
    fi
  done
  # ★ JNI 桥也要查。只查 lp_* 的话,漏编 JNI 的那个 ABI 装上去才炸:
  #   UnsatisfiedLinkError: No implementation found for ... Native.abiVersion()
  #   —— 而 .so 是加载成功的,所以「库没打进去」那条思路会把人带偏。真栽过一次。
  # ☠ 符号表**先落到变量**再匹配,不要 `llvm-nm | grep -q`:
  #   `set -o pipefail` 下 grep -q 命中即退出,llvm-nm 写管道吃 SIGPIPE(141),
  #   整条管道判失败 —— **命中反而报「缺符号」**。中招的只有排在符号表前面的
  #   那个(lp_abi_version),靠后的匹配时 llvm-nm 已写完,所以看起来像「只缺一个」。
  #   管道缓冲的大小和输出量跟宿主有关:Linux CI 上红,Windows 上永远复现不了。
  syms="$("$TOOLBIN/llvm-nm" -D --defined-only "$OUT/liblpcore.so")"
  miss=0
  for s in $LP_REQUIRED_SYMS; do
    grep -q " T $s$" <<< "$syms" || { echo "  !! 缺符号 $s"; miss=1; }
  done
  if [ "$miss" != 0 ]; then
    echo "  -- 实际导出的 lp_/Java_ 符号 --"
    grep -E " (T|t|W) (lp_|Java_)" <<< "$syms" || true
    exit 1
  fi
  echo "  -> $OUT/liblpcore.so($(stat -c %s "$OUT/liblpcore.so") 字节)+ $(ls "$MPVDIR"/*.so | wc -l) 个 libmpv 相关 so"
done

echo "完成。"
