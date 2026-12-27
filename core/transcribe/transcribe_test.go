package transcribe

import (
	"context"
	"math"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"linplayer/core/paths"
)

func TestModelOf_OnlyThreeModernModels(t *testing.T) {
	// 旧模型与非法键必须报错
	for _, k := range []string{"", "tiny", "base", "medium", "large", "large-v3", "whisper-turbo ", "默认"} {
		if m, err := ModelOf(k); err == nil {
			t.Fatalf("%q 不应被接受，却返回了 %q", k, m)
		}
	}
	models := Models()
	if len(models) != 3 {
		t.Fatalf("应仅保留 3 款主力模型，实际=%v", models)
	}
	for _, want := range models {
		got, err := ModelOf(string(want))
		if err != nil || got != want {
			t.Fatalf("ModelOf(%q) = %q, %v", want, got, err)
		}
	}
	// 旧配置键平滑回落到 whisper-turbo
	for _, legacy := range []string{"", "tiny", "base", "medium", "large", "large-v3"} {
		if got := NormalizeModelKey(legacy); got != WhisperTurbo {
			t.Fatalf("NormalizeModelKey(%q) = %q, want %q", legacy, got, WhisperTurbo)
		}
	}
}

func TestModelMetadataAndMirrorURL(t *testing.T) {
	if SenseVoiceSmall.Engine() != EngineSherpaOnnx {
		t.Fatalf("SenseVoiceSmall 应走 sherpa-onnx")
	}
	if KotobaWhisper.Engine() != EngineWhisperCpp || WhisperTurbo.Engine() != EngineWhisperCpp {
		t.Fatalf("Kotoba/Turbo 应走 whisper.cpp")
	}
	if got := WhisperTurbo.DownloadURL("https://hf-mirror.com"); got != "https://hf-mirror.com/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin" {
		t.Fatalf("HF 镜像域名替换异常: %s", got)
	}
	if got := KotobaWhisper.DownloadURL("https://mirror.example.com/asr/"); got != "https://mirror.example.com/asr/kotoba-whisper-v2.2-ggml-q5_0.bin" {
		t.Fatalf("自定义目录镜像拼装异常: %s", got)
	}
}

func TestPurgeLegacyModels_KeepsModernModels(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if err := os.MkdirAll(ModelsDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	legacy := []string{"ggml-tiny.bin", "ggml-base.bin", "ggml-medium.bin", "ggml-large-v3.bin"}
	for _, name := range legacy {
		if err := os.WriteFile(filepath.Join(ModelsDir(), name), make([]byte, 1024), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	modern := []string{"ggml-large-v3-turbo-q5_0.bin", "kotoba-whisper-v2.2-ggml-q5_0.bin"}
	for _, name := range modern {
		if err := os.WriteFile(filepath.Join(ModelsDir(), name), make([]byte, 2048), 0o644); err != nil {
			t.Fatal(err)
		}
	}

	found := LegacyModelFiles()
	if len(found) != len(legacy) {
		t.Fatalf("扫描到的旧模型数=%d, 期望 %d", len(found), len(legacy))
	}
	removed, freed, err := PurgeLegacyModels()
	if err != nil {
		t.Fatal(err)
	}
	if removed != len(legacy) || freed != int64(len(legacy)*1024) {
		t.Fatalf("清理结果异常: removed=%d freed=%d", removed, freed)
	}
	for _, name := range modern {
		if _, err := os.Stat(filepath.Join(ModelsDir(), name)); err != nil {
			t.Fatalf("新模型 %s 被误删!", name)
		}
	}
}

func TestResolveEngine_CPUGPUIsolation(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if err := os.MkdirAll(ASRCPUDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(ASRGPUDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	cpuBin := filepath.Join(ASRCPUDir(), exeName("whisper-cli"))
	gpuBin := filepath.Join(ASRGPUDir(), exeName("whisper-cli"))
	if err := os.WriteFile(cpuBin, []byte("cpu"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(gpuBin, []byte("gpu"), 0o755); err != nil {
		t.Fatal(err)
	}

	p, b := ResolveEngine(EngineWhisperCpp, BackendCPU, false, "")
	if p != cpuBin || b != BackendCPU {
		t.Fatalf("强制 CPU 失败: path=%s backend=%s", p, b)
	}
	p, b = ResolveEngine(EngineWhisperCpp, BackendGPU, true, "")
	if p != gpuBin || b != BackendGPU {
		t.Fatalf("强制 GPU 失败: path=%s backend=%s", p, b)
	}
	// auto 模式开启补帧/超分时应优先 CPU 避开显存竞争
	p, b = ResolveEngine(EngineWhisperCpp, BackendAuto, true, "")
	if p != cpuBin || b != BackendCPU {
		t.Fatalf("auto+gpuRenderActive 应优先 CPU，实际: path=%s backend=%s", p, b)
	}
	// auto 模式未开重度渲染时优先 GPU
	p, b = ResolveEngine(EngineWhisperCpp, BackendAuto, false, "")
	if p != gpuBin || b != BackendGPU {
		t.Fatalf("auto 未开重度渲染应优先 GPU，实际: path=%s backend=%s", p, b)
	}
}

func TestBuildWindowAndMergeWindowCues(t *testing.T) {
	s0, e0 := BuildWindow(60, 0, 30, 1.5)
	if s0 != 60 || e0 != 90 {
		t.Fatalf("window 0 = [%.1f, %.1f], want [60, 90]", s0, e0)
	}
	s1, e1 := BuildWindow(60, 1, 30, 1.5)
	if math.Abs(s1-88.5) > 1e-6 || math.Abs(e1-120.0) > 1e-6 {
		t.Fatalf("window 1 = [%.1f, %.1f], want [88.5, 120.0]", s1, e1)
	}

	existing := []Cue{
		{Start: 62.0, End: 65.0, Text: "Hello everyone"},
		{Start: 88.6, End: 89.9, Text: "We need to go"},
	}
	incoming := []Cue{
		{Start: 88.7, End: 90.4, Text: "We need to go right now"}, // 重叠区更完整的一句
		{Start: 92.0, End: 95.0, Text: "Let's hurry"},
	}
	merged := MergeWindowCues(existing, incoming, 88.5, 90.0)
	if len(merged) != 3 {
		t.Fatalf("重叠去重后应为 3 句，实际 %d: %+v", len(merged), merged)
	}
	if merged[1].Text != "We need to go right now" {
		t.Fatalf("重叠区应保留更完整文本，实际: %q", merged[1].Text)
	}
}

func TestParseSenseVoiceOutputAndAnchor(t *testing.T) {
	raw := []byte("loading model...\n{\"text\":\"こんにちは。元気ですか？\",\"tokens\":[\"こん\",\"にち\",\"は。\",\"元気\",\"です\",\"か？\"],\"timestamps\":[0.2,0.5,0.9,2.0,2.4,2.8]}\n")
	cues := ParseSenseVoiceOutput(raw)
	if len(cues) != 2 {
		t.Fatalf("SenseVoice 应按句末标点切为 2 句，实际 %d: %+v", len(cues), cues)
	}
	anchored := AnchorCues(cues, 120.0, 30.0)
	if math.Abs(anchored[0].Start-120.2) > 1e-6 || math.Abs(anchored[1].Start-122.0) > 1e-6 {
		t.Fatalf("绝对时间锚定错误: %+v", anchored)
	}
}

func TestParseSenseVoiceOutput_LengthAndGapSplit(t *testing.T) {
	// 无句末标点：中间有逗号超长 + 有 0.6s 停顿（模拟换人）
	raw := []byte(`{"text":"Well I told him we should probably leave right now, before the heavy rain starts pouring down hey wait for me","tokens":["Well"," I"," told"," him"," we"," should"," probably"," leave"," right"," now,"," before"," the"," heavy"," rain"," starts"," pouring"," down"," hey"," wait"," for"," me"],"timestamps":[0.1,0.3,0.5,0.7,0.9,1.1,1.3,1.5,1.7,1.9,2.1,2.3,2.5,2.7,2.9,3.1,3.3,3.95,4.15,4.35,4.55]}`)
	cues := ParseSenseVoiceOutput(raw)
	if len(cues) < 3 {
		t.Fatalf("SenseVoice 长句+停顿应至少切分为 3 条，实际 %d: %+v", len(cues), cues)
	}
	if !strings.HasSuffix(cues[0].Text, "now,") {
		t.Fatalf("第一条应在逗号处切分，实际 %q", cues[0].Text)
	}
	if cues[len(cues)-1].Text != "hey wait for me" {
		t.Fatalf("0.65s 停顿后的换人句应独立切出，实际 %q", cues[len(cues)-1].Text)
	}
}

func TestTranscribe缺依赖要指名道姓(t *testing.T) {
	cases := []struct {
		name string
		d    Deps
		want string
	}{
		{"缺 whisper", Deps{FFmpeg: "ffmpeg"}, "whisper-cli"},
		{"缺 ffmpeg", Deps{Whisper: "whisper-cli"}, "ffmpeg"},
	}
	for _, c := range cases {
		err := depsError(c.d)
		if err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s: 期望报错含 %s，实际=%v", c.name, c.want, err)
		}
	}
	paths.SetRoot(t.TempDir())
	if err := os.MkdirAll(ModelsDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(ModelFile(WhisperTurbo), make([]byte, 2<<20), 0o644); err != nil {
		t.Fatal(err)
	}
	_, err := Transcribe(context.Background(), Options{
		URL: "http://127.0.0.1:1/a.mkv", Model: WhisperTurbo,
		Whisper: filepath.Join(t.TempDir(), "missing-whisper"),
		FFmpeg:  filepath.Join(t.TempDir(), "missing-ffmpeg"),
	}, nil)
	if err == nil || (!strings.Contains(err.Error(), "whisper-cli") && !strings.Contains(err.Error(), "ffmpeg")) {
		t.Errorf("依赖不全时 Transcribe 没说清缺哪个: %v", err)
	}
}

func TestDownload上游提前断流不许留下正式文件(t *testing.T) {
	paths.SetRoot(t.TempDir())
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Length", "1048576")
		w.WriteHeader(200)
		_, _ = w.Write(make([]byte, 4096))
	}))
	defer srv.Close()

	if err := os.MkdirAll(ModelsDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	part := ModelFile(WhisperTurbo) + ".part"
	err := downloadTo(context.Background(), srv.URL+"/x.bin", part, nil)
	if err == nil {
		t.Fatal("上游只给了一部分却当成下载成功了")
	}
	if Downloaded(WhisperTurbo) {
		t.Fatal("半截文件被当成已下载")
	}
}

func TestResolveAndDownloadASREngine_Live(t *testing.T) {
	if testing.Short() {
		t.Skip("short 模式跳过实时 GitHub 引擎下载实测")
	}
	ctx := context.Background()

	wCPU, err := resolveWhisperAssetURL(ctx, false)
	if err != nil {
		if os.Getenv("CI") != "" && strings.Contains(err.Error(), "HTTP 403") {
			t.Skipf("CI 环境遇到 GitHub API 匿名限流 (HTTP 403)，跳过实时下载实测: %v", err)
		}
		t.Fatalf("resolveWhisperAssetURL(cpu) 失败: %v", err)
	}
	wGPU, err := resolveWhisperAssetURL(ctx, true)
	if err != nil {
		if os.Getenv("CI") != "" && strings.Contains(err.Error(), "HTTP 403") {
			t.Skipf("CI 环境遇到 GitHub API 匿名限流 (HTTP 403)，跳过实时下载实测: %v", err)
		}
		t.Fatalf("resolveWhisperAssetURL(gpu) 失败: %v", err)
	}
	sCPU, err := resolveSherpaAssetURL(ctx, false)
	if err != nil {
		if os.Getenv("CI") != "" && strings.Contains(err.Error(), "HTTP 403") {
			t.Skipf("CI 环境遇到 GitHub API 匿名限流 (HTTP 403)，跳过实时下载实测: %v", err)
		}
		t.Fatalf("resolveSherpaAssetURL(cpu) 失败: %v", err)
	}
	if strings.Contains(strings.ToLower(sCPU), "-lib.") || strings.Contains(strings.ToLower(sCPU), "debug") {
		t.Fatalf("sherpa-onnx URL 不应命中 -lib 或 debug 包: %s", sCPU)
	}
	t.Logf("Resolved URLs:\n  whisper-cpu: %s\n  whisper-gpu: %s\n  sherpa-cpu:  %s", wCPU, wGPU, sCPU)

	// 实测真实下载并解压 CPU 双引擎（whisper.cpp CPU + sherpa-onnx CPU）到临时目录
	paths.SetRoot(t.TempDir())
	if err := DownloadEngine(ctx, "cpu", func(stage string, done, total int64) {}); err != nil {
		t.Fatalf("DownloadEngine(cpu) 实测失败: %v", err)
	}
	st := CurrentEngineStatus()
	if !st.WhisperCPUReady || !st.SherpaCPUReady {
		t.Fatalf("CPU 引擎解压后未就绪: %+v", st)
	}

	// 验证 GPU 引擎下载地址可正常连通（HTTP 200/206）
	req, _ := http.NewRequestWithContext(ctx, http.MethodHead, wGPU, nil)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GPU 引擎下载地址不可达: %v", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 400 {
		t.Fatalf("GPU 引擎 HEAD 返回异常状态: HTTP %d", resp.StatusCode)
	}
	t.Logf("[OK] CPU 双引擎真实下载解压 + GPU 引擎地址可达性实测通过 (GPU size=%d bytes)", resp.ContentLength)
}
