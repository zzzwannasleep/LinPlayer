package transcribe

// 外部二进制定位、硬件能力探测与 CPU/GPU 隔离安装（userdata/bin/asr/{cpu,gpu}/）。

import (
	"archive/tar"
	"archive/zip"
	"compress/bzip2"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"

	"linplayer/core/httpx"
	"linplayer/core/paths"
)

// Backend 推理后端策略。
type Backend string

const (
	BackendAuto Backend = "auto"
	BackendCPU  Backend = "cpu"
	BackendGPU  Backend = "gpu"
)

// NormalizeBackend 规范化后端字符串。
func NormalizeBackend(s string) Backend {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "cpu":
		return BackendCPU
	case "gpu":
		return BackendGPU
	default:
		return BackendAuto
	}
}

// Deps 外部可执行文件定位结果。
type Deps struct {
	Whisper         string
	Sherpa          string
	FFmpeg          string
	ResolvedBackend Backend
	Ready           bool
}

// EngineStatusInfo CPU / GPU 引擎安装状态汇总（供设置页与抽屉展示）。
type EngineStatusInfo struct {
	FFmpegReady     bool `json:"ffmpeg_ready"`
	WhisperCPUReady bool `json:"whisper_cpu_ready"`
	WhisperGPUReady bool `json:"whisper_gpu_ready"`
	SherpaCPUReady  bool `json:"sherpa_cpu_ready"`
	SherpaGPUReady  bool `json:"sherpa_gpu_ready"`
	CPUReady        bool `json:"cpu_ready"`
	GPUReady        bool `json:"gpu_ready"`
}

// HardwareInfo 本机硬件能力探测结果，用于在下载引擎时给出 CPU / GPU / 全下建议。
type HardwareInfo struct {
	HasVulkan       bool   `json:"has_vulkan"`
	HasCUDA         bool   `json:"has_cuda"`
	GPURenderActive bool   `json:"gpu_render_active"`
	RecommendedMode string `json:"recommended_mode"` // cpu | gpu | both
	Reason          string `json:"reason"`
}

// ProbeHardware 探测本机 GPU（Vulkan/CUDA）可用性与推荐下载方案。
// gpuRenderActive 表示用户当前是否开启了超分（Anime4K）或 GPU 补帧。
func ProbeHardware(gpuRenderActive bool) HardwareInfo {
	info := HardwareInfo{
		GPURenderActive: gpuRenderActive,
	}
	if runtime.GOOS == "windows" {
		sysDir := filepath.Join(os.Getenv("SystemRoot"), "System32")
		if strings.TrimSpace(os.Getenv("SystemRoot")) == "" {
			sysDir = `C:\Windows\System32`
		}
		info.HasVulkan = isFile(filepath.Join(sysDir, "vulkan-1.dll"))
		info.HasCUDA = isFile(filepath.Join(sysDir, "nvcuda.dll"))
	}

	switch {
	case !info.HasVulkan && !info.HasCUDA:
		info.RecommendedMode = "cpu"
		info.Reason = "未检测到 Vulkan/CUDA GPU 加速环境，推荐仅下载 CPU 引擎（零显存占用）"
	case gpuRenderActive:
		info.RecommendedMode = "cpu"
		info.Reason = "检测到当前已开启超分或补帧，推荐优先使用 CPU 引擎以避免与画面渲染抢占显存，也可选择「CPU + GPU 全下」按需切换"
	default:
		info.RecommendedMode = "both"
		if info.HasCUDA {
			info.Reason = "检测到本机支持 NVIDIA CUDA / Vulkan，可选择 GPU 引擎加速听写，或「CPU + GPU 全下」以便开启补帧/超分时一键切回 CPU"
		} else {
			info.Reason = "检测到本机支持 Vulkan GPU，可选择 GPU 引擎或「CPU + GPU 全下」按需切换"
		}
	}
	return info
}

// ResolveDeps 兼容旧调用，按默认 auto 策略定位 whisper-cli 与 ffmpeg。
func ResolveDeps(configuredWhisper, configuredFFmpeg string) Deps {
	return ResolveDepsFor(EngineWhisperCpp, BackendAuto, false, configuredWhisper, configuredFFmpeg)
}

// ResolveDepsFor 按模型引擎与后端策略定位可执行文件与 ffmpeg。
func ResolveDepsFor(engine EngineKind, backend Backend, gpuRenderActive bool, configuredBin, configuredFFmpeg string) Deps {
	bin, resolved := ResolveEngine(engine, backend, gpuRenderActive, configuredBin)
	ff := ResolveFFmpeg(configuredFFmpeg)
	d := Deps{
		FFmpeg:          ff,
		ResolvedBackend: resolved,
	}
	if engine == EngineSherpaOnnx {
		d.Sherpa = bin
		d.Ready = d.Sherpa != "" && d.FFmpeg != ""
	} else {
		d.Whisper = bin
		d.Ready = d.Whisper != "" && d.FFmpeg != ""
	}
	return d
}

// depsErrorFor 按模型引擎明确指出缺少哪个依赖。
func depsErrorFor(engine EngineKind, backend Backend, d Deps) error {
	wantBin := "whisper-cli"
	if engine == EngineSherpaOnnx {
		wantBin = "sherpa-onnx-offline"
	}
	hasBin := d.Whisper != ""
	if engine == EngineSherpaOnnx {
		hasBin = d.Sherpa != ""
	}
	switch {
	case !hasBin && d.FFmpeg == "":
		return fmt.Errorf("缺少 %s 和 ffmpeg，请先在「AI 字幕与听译」设置页下载听译引擎并安装 ffmpeg", wantBin)
	case !hasBin:
		if backend == BackendGPU {
			return fmt.Errorf("当前已强制 GPU 后端，但尚未下载 GPU 版 %s；请在「AI 字幕与听译」设置页下载 GPU 引擎或切换为 CPU 后端", wantBin)
		}
		return fmt.Errorf("找不到 %s，请在「AI 字幕与听译」设置页下载 CPU/GPU 听译引擎", wantBin)
	case d.FFmpeg == "":
		return fmt.Errorf("找不到 ffmpeg，请先安装 ffmpeg 并放进应用目录或 PATH")
	}
	return nil
}

// depsError 保留给测试与旧路径使用。
func depsError(d Deps) error {
	return depsErrorFor(EngineWhisperCpp, BackendAuto, d)
}

func exeName(stem string) string {
	if runtime.GOOS == "windows" {
		return stem + ".exe"
	}
	return stem
}

// binDir 旧通用 bin 目录（ffmpeg 等）。
func binDir() string { return filepath.Join(paths.Root(), "bin") }

// ASRBinRoot ASR 推理引擎根目录（userdata/bin/asr/）。
func ASRBinRoot() string { return filepath.Join(binDir(), "asr") }

// ASRCPUDir 纯 CPU 引擎目录（userdata/bin/asr/cpu/，零显存占用）。
func ASRCPUDir() string { return filepath.Join(ASRBinRoot(), "cpu") }

// ASRGPUDir GPU 加速引擎目录（userdata/bin/asr/gpu/，与 CPU 目录完全隔离）。
func ASRGPUDir() string { return filepath.Join(ASRBinRoot(), "gpu") }

func exeDir() string {
	p, err := os.Executable()
	if err != nil {
		return "."
	}
	return filepath.Dir(p)
}

func isFile(p string) bool {
	st, err := os.Stat(p)
	return err == nil && !st.IsDir()
}

var (
	runsOKMu   sync.Mutex
	runsOKMemo = map[string]bool{}
)

func runsOk(exe string) bool {
	runsOKMu.Lock()
	if v, ok := runsOKMemo[exe]; ok {
		runsOKMu.Unlock()
		return v
	}
	runsOKMu.Unlock()

	cmd := exec.Command(exe, "-version")
	hideWindow(cmd)
	ok := cmd.Run() == nil

	runsOKMu.Lock()
	runsOKMemo[exe] = ok
	runsOKMu.Unlock()
	return ok
}

func commonFFmpegLocations() []string {
	switch runtime.GOOS {
	case "windows":
		return []string{`C:\ffmpeg\bin\ffmpeg.exe`, `C:\Program Files\ffmpeg\bin\ffmpeg.exe`}
	case "darwin":
		return []string{"/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg"}
	}
	return []string{"/usr/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/snap/bin/ffmpeg"}
}

// ResolveFFmpeg 定位 ffmpeg，找不到返回空串。
func ResolveFFmpeg(configured string) string {
	name := exeName("ffmpeg")
	if configured != "" {
		if isFile(configured) {
			return configured
		}
		return ""
	}
	if cached := filepath.Join(binDir(), name); isFile(cached) {
		return cached
	}
	d := exeDir()
	for _, c := range []string{
		filepath.Join(d, name),
		filepath.Join(d, "ffmpeg", name),
		filepath.Join(d, "bin", name),
	} {
		if isFile(c) {
			return c
		}
	}
	if runsOk(name) {
		return name
	}
	for _, c := range commonFFmpegLocations() {
		if isFile(c) {
			return c
		}
	}
	return ""
}

func engineExeName(engine EngineKind) string {
	if engine == EngineSherpaOnnx {
		return exeName("sherpa-onnx-offline")
	}
	return exeName("whisper-cli")
}

func resolveInDir(dir string, engine EngineKind) string {
	p := filepath.Join(dir, engineExeName(engine))
	if isFile(p) {
		return p
	}
	return ""
}

// ResolveEngine 按引擎类型与后端策略（auto/cpu/gpu）解析可执行文件路径。
func ResolveEngine(engine EngineKind, backend Backend, gpuRenderActive bool, configured string) (string, Backend) {
	if configured != "" {
		if isFile(configured) {
			b := backend
			if b == BackendAuto {
				b = BackendCPU
			}
			return configured, b
		}
		return "", backend
	}

	b := NormalizeBackend(string(backend))
	switch b {
	case BackendGPU:
		if p := resolveInDir(ASRGPUDir(), engine); p != "" {
			return p, BackendGPU
		}
		// sherpa-onnx（SenseVoice-Small）目前仅提供 CPU 推理包，GPU 模式下允许回退到 CPU 版 sherpa-onnx
		if engine == EngineSherpaOnnx {
			if p := resolveInDir(ASRCPUDir(), engine); p != "" {
				return p, BackendCPU
			}
			if p := resolveLegacyOrSystemEngine(engine); p != "" {
				return p, BackendCPU
			}
		}
		return "", BackendGPU
	case BackendCPU:
		if p := resolveInDir(ASRCPUDir(), engine); p != "" {
			return p, BackendCPU
		}
		if p := resolveLegacyOrSystemEngine(engine); p != "" {
			return p, BackendCPU
		}
		return "", BackendCPU
	default: // BackendAuto
		if !gpuRenderActive {
			if p := resolveInDir(ASRGPUDir(), engine); p != "" {
				return p, BackendGPU
			}
		}
		if p := resolveInDir(ASRCPUDir(), engine); p != "" {
			return p, BackendCPU
		}
		if p := resolveInDir(ASRGPUDir(), engine); p != "" {
			return p, BackendGPU
		}
		if p := resolveLegacyOrSystemEngine(engine); p != "" {
			return p, BackendCPU
		}
		return "", BackendCPU
	}
}

func resolveLegacyOrSystemEngine(engine EngineKind) string {
	name := engineExeName(engine)
	if cached := filepath.Join(binDir(), name); isFile(cached) {
		return cached
	}
	d := exeDir()
	for _, c := range []string{
		filepath.Join(d, name),
		filepath.Join(d, "whisper", name),
		filepath.Join(d, "asr", name),
		filepath.Join(d, "bin", name),
		filepath.Join(d, "..", "Resources", "whisper", name),
	} {
		if isFile(c) {
			return c
		}
	}
	if runsOk(name) {
		return name
	}
	if engine == EngineWhisperCpp {
		for _, alt := range []string{"main", "whisper"} {
			if c := filepath.Join(d, exeName(alt)); isFile(c) {
				return c
			}
		}
	}
	return ""
}

// ResolveWhisper 兼容旧接口：按 auto 策略定位 whisper-cli。
func ResolveWhisper(configured string) string {
	p, _ := ResolveEngine(EngineWhisperCpp, BackendAuto, false, configured)
	return p
}

// CurrentEngineStatus 返回本地 CPU/GPU 引擎与 ffmpeg 的就绪状态。
func CurrentEngineStatus() EngineStatusInfo {
	wCPU := resolveInDir(ASRCPUDir(), EngineWhisperCpp) != "" || resolveLegacyOrSystemEngine(EngineWhisperCpp) != ""
	wGPU := resolveInDir(ASRGPUDir(), EngineWhisperCpp) != ""
	sCPU := resolveInDir(ASRCPUDir(), EngineSherpaOnnx) != "" || resolveLegacyOrSystemEngine(EngineSherpaOnnx) != ""
	sGPU := resolveInDir(ASRGPUDir(), EngineSherpaOnnx) != ""
	return EngineStatusInfo{
		FFmpegReady:     ResolveFFmpeg("") != "",
		WhisperCPUReady: wCPU,
		WhisperGPUReady: wGPU,
		SherpaCPUReady:  sCPU,
		SherpaGPUReady:  sGPU,
		CPUReady:        wCPU || sCPU,
		GPUReady:        wGPU || sGPU,
	}
}

type githubRelease struct {
	TagName string `json:"tag_name"`
	Assets  []struct {
		Name               string `json:"name"`
		BrowserDownloadURL string `json:"browser_download_url"`
	} `json:"assets"`
}

func fetchRecentGitHubReleases(ctx context.Context, repo string, limit int) ([]githubRelease, error) {
	if limit <= 0 {
		limit = 10
	}
	u := fmt.Sprintf("https://api.github.com/repos/%s/releases?per_page=%d", repo, limit)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("User-Agent", "LinPlayer-ASR/2.0")
	resp, err := httpx.Client().Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("GitHub API HTTP %d", resp.StatusCode)
	}
	var rels []githubRelease
	if err := json.NewDecoder(resp.Body).Decode(&rels); err != nil {
		return nil, err
	}
	return rels, nil
}

// DownloadEngine 按 mode（"cpu" / "gpu" / "both"）下载对应 ASR 推理引擎到隔离目录。
//
// Windows 下：
//   - CPU：下载 whisper.cpp Windows x64 CPU 版 + sherpa-onnx Windows x64 CPU 版 -> userdata/bin/asr/cpu/
//   - GPU：下载 whisper.cpp Windows x64 GPU 版（优先 Vulkan，其次 CUDA）-> userdata/bin/asr/gpu/
//   - both：依次下载 CPU 与 GPU 两套引擎，互不覆盖。
func DownloadEngine(ctx context.Context, mode string, onProgress func(stage string, done, total int64)) error {
	if runtime.GOOS != "windows" {
		return fmt.Errorf("当前仅支持 Windows 应用内自动下载 ASR 引擎，其他平台请自行编译并放入 %s", ASRBinRoot())
	}
	m := strings.ToLower(strings.TrimSpace(mode))
	switch m {
	case "cpu":
		return downloadCPUEngines(ctx, onProgress)
	case "gpu":
		return downloadGPUEngines(ctx, onProgress)
	case "both":
		if err := downloadCPUEngines(ctx, onProgress); err != nil {
			return err
		}
		return downloadGPUEngines(ctx, onProgress)
	default:
		return fmt.Errorf("不支持的引擎下载模式: %s（仅支持 cpu / gpu / both）", mode)
	}
}

func downloadCPUEngines(ctx context.Context, onProgress func(stage string, done, total int64)) error {
	dst := ASRCPUDir()
	if err := os.MkdirAll(dst, 0o755); err != nil {
		return fmt.Errorf("创建 CPU 引擎目录失败: %w", err)
	}

	// 1. whisper.cpp CPU
	wURL, err := resolveWhisperAssetURL(ctx, false)
	if err != nil {
		return fmt.Errorf("获取 whisper.cpp CPU 版下载地址失败: %w", err)
	}
	wZip := filepath.Join(dst, "whisper-cpu.zip.part")
	if err := downloadTo(ctx, wURL, wZip, func(done, total int64) {
		if onProgress != nil {
			onProgress("正在下载 whisper.cpp（CPU）", done, total)
		}
	}); err != nil {
		_ = os.Remove(wZip)
		return err
	}
	if err := extractBinariesFromZip(wZip, dst, []string{"whisper-cli.exe"}); err != nil {
		_ = os.Remove(wZip)
		return fmt.Errorf("解压 whisper.cpp CPU 版失败: %w", err)
	}
	_ = os.Remove(wZip)

	// 2. sherpa-onnx CPU（SenseVoice-Small 极速听写）
	sURL, err := resolveSherpaAssetURL(ctx, false)
	if err != nil {
		// 若 GitHub API 临时限流导致 sherpa 未取得，whisper.cpp CPU 已就绪，返回明确错误提示
		return fmt.Errorf("whisper.cpp（CPU）已就绪，但获取 sherpa-onnx（CPU）失败: %w", err)
	}
	sArc := filepath.Join(dst, "sherpa-cpu.tar.bz2.part")
	if err := downloadTo(ctx, sURL, sArc, func(done, total int64) {
		if onProgress != nil {
			onProgress("正在下载 sherpa-onnx（CPU）", done, total)
		}
	}); err != nil {
		_ = os.Remove(sArc)
		return err
	}
	if err := extractBinariesFromTarBz2(sArc, dst, []string{"sherpa-onnx-offline.exe"}); err != nil {
		_ = os.Remove(sArc)
		return fmt.Errorf("解压 sherpa-onnx CPU 版失败: %w", err)
	}
	_ = os.Remove(sArc)
	return nil
}

func downloadGPUEngines(ctx context.Context, onProgress func(stage string, done, total int64)) error {
	dst := ASRGPUDir()
	if err := os.MkdirAll(dst, 0o755); err != nil {
		return fmt.Errorf("创建 GPU 引擎目录失败: %w", err)
	}

	wURL, err := resolveWhisperAssetURL(ctx, true)
	if err != nil {
		return fmt.Errorf("获取 whisper.cpp GPU 版下载地址失败: %w", err)
	}
	wZip := filepath.Join(dst, "whisper-gpu.zip.part")
	if err := downloadTo(ctx, wURL, wZip, func(done, total int64) {
		if onProgress != nil {
			onProgress("正在下载 whisper.cpp（GPU）", done, total)
		}
	}); err != nil {
		_ = os.Remove(wZip)
		return err
	}
	if err := extractBinariesFromZip(wZip, dst, []string{"whisper-cli.exe"}); err != nil {
		_ = os.Remove(wZip)
		return fmt.Errorf("解压 whisper.cpp GPU 版失败: %w", err)
	}
	_ = os.Remove(wZip)

	// 顺带补齐 sherpa-onnx（SenseVoice-Small 默认引擎，仅 ~30MB），避免仅点「下载 GPU 引擎」后无法使用默认模型
	if resolveInDir(ASRCPUDir(), EngineSherpaOnnx) == "" {
		cpuDir := ASRCPUDir()
		if err := os.MkdirAll(cpuDir, 0o755); err == nil {
			if sURL, sErr := resolveSherpaAssetURL(ctx, false); sErr == nil {
				sArc := filepath.Join(cpuDir, "sherpa-cpu.tar.bz2.part")
				if dlErr := downloadTo(ctx, sURL, sArc, func(done, total int64) {
					if onProgress != nil {
						onProgress("正在补齐 SenseVoice 引擎（sherpa-onnx）", done, total)
					}
				}); dlErr == nil {
					_ = extractBinariesFromTarBz2(sArc, cpuDir, []string{"sherpa-onnx-offline.exe"})
				}
				_ = os.Remove(sArc)
			}
		}
	}
	return nil
}

func resolveWhisperAssetURL(ctx context.Context, gpu bool) (string, error) {
	rels, err := fetchRecentGitHubReleases(ctx, "ggml-org/whisper.cpp", 12)
	if err != nil {
		return "", err
	}
	// whisper.cpp 的部分版本 tag（如 v1.9.6）仅打源码 tag 不附带二进制，预编译包在 b* CI release 中
	for _, rel := range rels {
		if len(rel.Assets) == 0 {
			continue
		}
		if !gpu {
			for _, a := range rel.Assets {
				if strings.ToLower(a.Name) == "whisper-bin-x64.zip" {
					return a.BrowserDownloadURL, nil
				}
			}
			for _, a := range rel.Assets {
				lower := strings.ToLower(a.Name)
				if strings.HasSuffix(lower, ".zip") && strings.Contains(lower, "x64") &&
					!strings.Contains(lower, "cuda") && !strings.Contains(lower, "cublas") &&
					!strings.Contains(lower, "vulkan") && !strings.Contains(lower, "blas") {
					return a.BrowserDownloadURL, nil
				}
			}
			continue
		}

		// GPU 版优先 Vulkan（AMD/Intel/NVIDIA 通用），其次 CUDA 12，其次任意 CUDA/cuBLAS
		var cuda12URL, cudaAnyURL string
		for _, a := range rel.Assets {
			lower := strings.ToLower(a.Name)
			if !strings.HasSuffix(lower, ".zip") || !strings.Contains(lower, "x64") {
				continue
			}
			if strings.Contains(lower, "vulkan") {
				return a.BrowserDownloadURL, nil
			}
			if strings.Contains(lower, "cublas-12") || strings.Contains(lower, "cuda-12") {
				cuda12URL = a.BrowserDownloadURL
			} else if strings.Contains(lower, "cublas") || strings.Contains(lower, "cuda") {
				cudaAnyURL = a.BrowserDownloadURL
			}
		}
		if cuda12URL != "" {
			return cuda12URL, nil
		}
		if cudaAnyURL != "" {
			return cudaAnyURL, nil
		}
	}
	if gpu {
		return "", fmt.Errorf("未在 whisper.cpp 最近发行版中找到 Windows x64 GPU 构建")
	}
	return "", fmt.Errorf("未在 whisper.cpp 最近发行版中找到 Windows x64 CPU 构建")
}

func resolveSherpaAssetURL(ctx context.Context, gpu bool) (string, error) {
	rels, err := fetchRecentGitHubReleases(ctx, "k2-fsa/sherpa-onnx", 5)
	if err != nil {
		return "", err
	}
	for _, rel := range rels {
		if len(rel.Assets) == 0 {
			continue
		}
		bestScore := -1
		bestURL := ""
		for _, a := range rel.Assets {
			lower := strings.ToLower(a.Name)
			if !strings.HasSuffix(lower, ".tar.bz2") || !strings.Contains(lower, "win-x64") {
				continue
			}
			// 排除只有 .lib 头文件、Debug 或 JNI 的开发包（里面没有 sherpa-onnx-offline.exe）
			if strings.Contains(lower, "-lib.") || strings.Contains(lower, "debug") ||
				strings.Contains(lower, "jni") || strings.Contains(lower, "relwithdebinfo") {
				continue
			}
			isGPUAsset := strings.Contains(lower, "cuda") || strings.Contains(lower, "directml")
			if gpu != isGPUAsset {
				continue
			}
			score := 0
			if strings.Contains(lower, "shared") {
				score += 100
			}
			if strings.Contains(lower, "release") {
				score += 50
			}
			if strings.Contains(lower, "-mt-") {
				score += 20
			}
			if strings.Contains(lower, "no-tts") {
				score += 10
			}
			if score > bestScore {
				bestScore = score
				bestURL = a.BrowserDownloadURL
			}
		}
		if bestURL != "" {
			return bestURL, nil
		}
	}
	return "", fmt.Errorf("未在 sherpa-onnx 最近发行版中找到 Windows x64 可执行构建")
}

// extractBinariesFromZip 解出所有 .dll 以及指定的 .exe（或全部 .exe）到目标目录。
func extractBinariesFromZip(zipPath, dstDir string, requiredExes []string) error {
	zr, err := zip.OpenReader(zipPath)
	if err != nil {
		return err
	}
	defer zr.Close()

	need := map[string]bool{}
	for _, r := range requiredExes {
		need[strings.ToLower(r)] = false
	}
	for _, f := range zr.File {
		if f.FileInfo().IsDir() {
			continue
		}
		base := filepath.Base(strings.ReplaceAll(f.Name, "\\", "/"))
		lower := strings.ToLower(base)
		if !strings.HasSuffix(lower, ".dll") && !strings.HasSuffix(lower, ".exe") {
			continue
		}
		rc, err := f.Open()
		if err != nil {
			return err
		}
		outPath := filepath.Join(dstDir, base)
		if err := writeAtomicFromReader(rc, outPath); err != nil {
			rc.Close()
			return err
		}
		rc.Close()
		setExecutable(outPath)
		if _, ok := need[lower]; ok {
			need[lower] = true
		}
	}
	for name, ok := range need {
		if !ok {
			return fmt.Errorf("归档内未找到 %s", name)
		}
	}
	return nil
}

// extractBinariesFromTarBz2 解出 tar.bz2 中所需的 .exe 与全部 .dll 到目标目录。
func extractBinariesFromTarBz2(archivePath, dstDir string, requiredExes []string) error {
	f, err := os.Open(archivePath)
	if err != nil {
		return err
	}
	defer f.Close()

	need := map[string]bool{}
	for _, r := range requiredExes {
		need[strings.ToLower(r)] = false
	}
	tr := tar.NewReader(bzip2.NewReader(f))
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return err
		}
		if hdr.Typeflag != tar.TypeReg {
			continue
		}
		base := filepath.Base(strings.ReplaceAll(hdr.Name, "\\", "/"))
		lower := strings.ToLower(base)
		_, isReq := need[lower]
		if !isReq && !strings.HasSuffix(lower, ".dll") {
			continue
		}
		outPath := filepath.Join(dstDir, base)
		if err := writeAtomicFromReader(tr, outPath); err != nil {
			return err
		}
		setExecutable(outPath)
		if isReq {
			need[lower] = true
		}
	}
	for name, ok := range need {
		if !ok {
			return fmt.Errorf("归档内未找到 %s", name)
		}
	}
	return nil
}

func writeAtomicFromReader(r io.Reader, outPath string) error {
	tmp := outPath + ".part"
	dst, err := os.Create(tmp)
	if err != nil {
		return err
	}
	_, cerr := io.Copy(dst, r)
	closeErr := dst.Close()
	if cerr != nil || closeErr != nil {
		_ = os.Remove(tmp)
		if cerr == nil {
			cerr = closeErr
		}
		return cerr
	}
	_ = os.Remove(outPath)
	if err := os.Rename(tmp, outPath); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

// ffmpeg 静态构建下载地址。
const (
	ffmpegWinURL = "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip"
	ffmpegMacURL = "https://evermeet.cx/ffmpeg/getrelease/ffmpeg/zip"
)

// DownloadFFmpeg 下载并安装 ffmpeg 到应用 bin 目录，返回可执行文件路径。
func DownloadFFmpeg(ctx context.Context, onProgress func(done, total int64)) (string, error) {
	var u string
	switch runtime.GOOS {
	case "windows":
		u = ffmpegWinURL
	case "darwin":
		u = ffmpegMacURL
	default:
		return "", fmt.Errorf(
			"Linux 上请用发行版包管理器安装 ffmpeg（如 apt install ffmpeg），放进 PATH")
	}

	dir := binDir()
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", fmt.Errorf("建 bin 目录失败: %w", err)
	}
	tmp := filepath.Join(dir, "ffmpeg_dl.zip")
	if err := downloadTo(ctx, u, tmp, onProgress); err != nil {
		_ = os.Remove(tmp)
		return "", err
	}
	defer os.Remove(tmp)

	out := filepath.Join(dir, exeName("ffmpeg"))
	if err := extractFFmpegFromZip(tmp, out); err != nil {
		return "", err
	}
	setExecutable(out)
	return out, nil
}

func extractFFmpegFromZip(zipPath, out string) error {
	zr, err := zip.OpenReader(zipPath)
	if err != nil {
		return fmt.Errorf("解包失败: %w", err)
	}
	defer zr.Close()
	want := exeName("ffmpeg")
	for _, f := range zr.File {
		if filepath.Base(strings.ReplaceAll(f.Name, "\\", "/")) != want {
			continue
		}
		rc, err := f.Open()
		if err != nil {
			return fmt.Errorf("解包失败: %w", err)
		}
		err = writeAtomicFromReader(rc, out)
		rc.Close()
		if err != nil {
			return fmt.Errorf("写 ffmpeg 失败: %w", err)
		}
		return nil
	}
	return fmt.Errorf("包内未找到 %s", want)
}

func setExecutable(p string) {
	if runtime.GOOS != "windows" {
		_ = os.Chmod(p, 0o755)
	}
}
