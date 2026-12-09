package transcribe

// 整轨转写入口（兼容 plugin ext.transcribe，统一支持 whisper.cpp 与 sherpa-onnx，禁用 VAD）。

import (
	"bufio"
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"

	"linplayer/core/paths"
)

// Options 一次转写的全部输入。
type Options struct {
	// URL 带鉴权 token 的流地址。
	URL string
	// Headers 取流要带的请求头（Emby 的 token 头就走这里）。
	Headers map[string]string
	// Lang 源语言，空或 auto = 自动检测。
	Lang string
	// Model 用哪一款模型（必须是 ModelOf 认得的值）。
	Model Model
	// Backend 推理后端策略（auto / cpu / gpu）。
	Backend Backend
	// GPURenderActive 当前播放器是否开启超分/补帧（auto 模式下避免抢占显存）。
	GPURenderActive bool
	// Whisper / FFmpeg 可执行文件路径，空 = 交给 ResolveDepsFor 找。
	Whisper string
	FFmpeg  string
}

// Transcribe 转写整条流，返回 SRT 文本（不落盘，由调用方决定怎么用）。
//
// onProgress 收 0..1；可以为 nil。
func Transcribe(ctx context.Context, opt Options, onProgress func(float64)) (string, error) {
	if strings.TrimSpace(opt.URL) == "" {
		return "", fmt.Errorf("缺少媒体地址")
	}
	m, err := ModelOf(string(opt.Model))
	if err != nil {
		return "", err
	}
	if !Downloaded(m) {
		return "", fmt.Errorf("模型 %s 还没下载（%s）", m.DisplayName(), m.SizeLabel())
	}
	deps := ResolveDepsFor(m.Engine(), opt.Backend, opt.GPURenderActive, opt.Whisper, opt.FFmpeg)
	if err := depsErrorFor(m.Engine(), opt.Backend, deps); err != nil {
		return "", err
	}

	root := filepath.Join(paths.TempDir(), "transcribe")
	if err := os.MkdirAll(root, 0o755); err != nil {
		return "", fmt.Errorf("建临时目录失败: %w", err)
	}
	dir, err := os.MkdirTemp(root, "t")
	if err != nil {
		return "", fmt.Errorf("建临时目录失败: %w", err)
	}
	defer os.RemoveAll(dir)
	stem := filepath.Join(dir, "a")
	wav := stem + ".wav"
	srt := stem + ".srt"

	report(onProgress, 0)
	if err := extractAudio(ctx, deps.FFmpeg, opt, wav); err != nil {
		return "", err
	}
	report(onProgress, extractShare)

	if m.Engine() == EngineSherpaOnnx {
		cues, err := runSenseVoice(ctx, deps.Sherpa, ModelFile(m), ModelTokensFile(m), opt.Lang, wav)
		if err != nil {
			return "", err
		}
		report(onProgress, 1)
		return FormatCuesSRT(cues), nil
	}

	if err := runWhisper(ctx, deps.Whisper, ModelFile(m), opt.Lang, wav, stem, onProgress); err != nil {
		return "", err
	}
	out, err := os.ReadFile(srt)
	if err != nil {
		return "", fmt.Errorf("whisper 没产出字幕文件: %w", err)
	}
	report(onProgress, 1)
	return string(out), nil
}

const extractShare = 0.1

func report(f func(float64), v float64) {
	if f != nil {
		f(v)
	}
}

func headerBlock(h map[string]string) (string, error) {
	var b strings.Builder
	for k, v := range h {
		if strings.ContainsAny(k, "\r\n:") || strings.ContainsAny(v, "\r\n") {
			return "", fmt.Errorf("请求头 %q 含非法字符", k)
		}
		b.WriteString(k + ": " + v + "\r\n")
	}
	return b.String(), nil
}

func extractAudio(ctx context.Context, ffmpeg string, opt Options, out string) error {
	args := []string{"-y", "-loglevel", "error"}
	if len(opt.Headers) > 0 && strings.HasPrefix(strings.ToLower(opt.URL), "http") {
		blk, err := headerBlock(opt.Headers)
		if err != nil {
			return err
		}
		args = append(args, "-headers", blk)
	}
	args = append(args, "-i", opt.URL, "-vn", "-ar", "16000", "-ac", "1", "-f", "wav", out)

	cmd := exec.CommandContext(ctx, ffmpeg, args...)
	hideWindow(cmd)
	stderr, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("ffmpeg 抽音频失败: %v: %s", err, tail(string(stderr)))
	}
	if st, err := os.Stat(out); err != nil || st.Size() < 1024 {
		return fmt.Errorf("ffmpeg 没抽出音频（这一路可能没有音轨）")
	}
	return nil
}

// runWhisper 跑 whisper-cli 出 SRT（禁用 VAD，不使用 --vad 参数）。
func runWhisper(ctx context.Context, bin, model, lang, wav, stem string, onProgress func(float64)) error {
	l := strings.TrimSpace(lang)
	if l == "" {
		l = "auto"
	}
	maxLen := "52"
	switch strings.ToLower(l) {
	case "ja", "ko", "zh", "yue":
		// whisper.cpp -ml 按 UTF-8 字节数计数：60 字节 ≈ 20 个 CJK 字符
		maxLen = "60"
	}
	cmd := exec.CommandContext(ctx, bin,
		"-m", model, "-f", wav, "-l", l, "-ml", maxLen, "-sow", "-osrt", "-of", stem, "-pp")
	cmd.Dir = filepath.Dir(bin)
	hideWindow(cmd)
	pipe, err := cmd.StderrPipe()
	if err != nil {
		return fmt.Errorf("whisper 启动失败: %w", err)
	}
	if err := cmd.Start(); err != nil {
		return fmt.Errorf("whisper 启动失败: %w", err)
	}

	var last []string
	sc := bufio.NewScanner(pipe)
	for sc.Scan() {
		line := sc.Text()
		if p, ok := parseProgress(line); ok {
			report(onProgress, extractShare+(1-extractShare)*p)
			continue
		}
		last = append(last, line)
		if len(last) > 8 {
			last = last[1:]
		}
	}
	if err := cmd.Wait(); err != nil {
		return fmt.Errorf("whisper 转写失败: %v: %s", err, tail(strings.Join(last, "\n")))
	}
	return nil
}

func parseProgress(line string) (float64, bool) {
	i := strings.Index(line, "progress =")
	if i < 0 {
		return 0, false
	}
	s := strings.TrimSpace(strings.TrimSuffix(strings.TrimSpace(line[i+len("progress ="):]), "%"))
	n, err := strconv.Atoi(s)
	if err != nil || n < 0 || n > 100 {
		return 0, false
	}
	return float64(n) / 100, true
}

func tail(s string) string {
	s = strings.TrimSpace(s)
	if len(s) <= 400 {
		return s
	}
	return "..." + s[len(s)-400:]
}
