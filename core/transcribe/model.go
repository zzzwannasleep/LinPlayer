// Package transcribe 是本地开源 AI 听译（ASR）核心（桌面独占）。
//
// 核心原则（见 docs/AI-ASR-SPEC.md）：
//   - 纯本地开源，不做云端 ASR；
//   - 禁用 VAD，统一采用 30s 固定窗口 + 1.5s 重叠去重 + 绝对时间锚定；
//   - 淘汰老模型（tiny/base/medium/large-v3），仅保留 3 款现代主力模型；
//   - 模型权重（userdata/models/）CPU/GPU 共用，推理引擎（userdata/bin/asr/{cpu,gpu}/）目录隔离。
package transcribe

import (
	"archive/tar"
	"compress/bzip2"
	"context"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"linplayer/core/httpx"
	"linplayer/core/paths"
)

// EngineKind 本地推理引擎类型。
type EngineKind string

const (
	EngineWhisperCpp EngineKind = "whisper.cpp"
	EngineSherpaOnnx EngineKind = "sherpa-onnx"
)

// Model 模型规格键（存盘键）。
type Model string

// 3 款现代开源主力模型（旧 tiny/base/medium/large 已淘汰）。
const (
	SenseVoiceSmall Model = "sensevoice-small"
	KotobaWhisper   Model = "kotoba-whisper"
	WhisperTurbo    Model = "whisper-turbo"
)

var allModels = []Model{SenseVoiceSmall, KotobaWhisper, WhisperTurbo}

// Models 按 UI 展示顺序返回全部 3 款主力模型。
func Models() []Model { return append([]Model(nil), allModels...) }

// ModelOf 按 key 严格匹配模型；认不出必须报错，不静默回落。
func ModelOf(key string) (Model, error) {
	for _, m := range allModels {
		if string(m) == key {
			return m, nil
		}
	}
	return "", fmt.Errorf("未知的 ASR 模型: %s", key)
}

// NormalizeModelKey 用于配置读取时的向后兼容迁移：
// 旧配置残留的 tiny / base / medium / large / large-v3 或空值平滑回落到 whisper-turbo。
func NormalizeModelKey(key string) Model {
	k := strings.ToLower(strings.TrimSpace(key))
	if m, err := ModelOf(k); err == nil {
		return m
	}
	return WhisperTurbo
}

// Engine 返回该模型使用的本地推理引擎。
func (m Model) Engine() EngineKind {
	if m == SenseVoiceSmall {
		return EngineSherpaOnnx
	}
	return EngineWhisperCpp
}

// DisplayName 面向用户的展示名称。
func (m Model) DisplayName() string {
	switch m {
	case SenseVoiceSmall:
		return "SenseVoice-Small（日韩极速）"
	case KotobaWhisper:
		return "Kotoba-Whisper v2.2（日语专项）"
	case WhisperTurbo:
		return "Whisper-large-v3-turbo（通用多语种）"
	}
	return string(m)
}

// Description 面向用户的适用场景说明。
func (m Model) Description() string {
	switch m {
	case SenseVoiceSmall:
		return "日 / 韩 / 英 / 中 / 粤；非自回归架构，纯 CPU 即可极速跑通，低占用首选"
	case KotobaWhisper:
		return "日剧 / 动画专项；基于 ReazonSpeech 蒸馏，显著降低日语复读幻觉"
	case WhisperTurbo:
		return "英文 / 欧美剧 / 广泛 99 语种；兼顾速度与复杂口音、长难句高精度"
	}
	return ""
}

// FileName 单文件权重名（目录型模型返回子目录名）。
func (m Model) FileName() string {
	switch m {
	case SenseVoiceSmall:
		return "sense-voice-small-int8"
	case KotobaWhisper:
		return "kotoba-whisper-v2.2-ggml-q5_0.bin"
	case WhisperTurbo:
		return "ggml-large-v3-turbo-q5_0.bin"
	}
	return ""
}

// ApproxSize 权重大致体积（字节）。
func (m Model) ApproxSize() int64 {
	const mb = 1024 * 1024
	switch m {
	case SenseVoiceSmall:
		return 230 * mb
	case KotobaWhisper:
		return 513 * mb
	case WhisperTurbo:
		return 574 * mb
	}
	return 0
}

// SizeLabel 大致体积（UI 提示用）。
func (m Model) SizeLabel() string {
	const mb = 1024 * 1024
	n := m.ApproxSize()
	if n >= 1000*mb {
		return "约 " + strconv.FormatFloat(float64(n)/float64(1000*mb), 'g', 2, 64) + " GB"
	}
	return "约 " + strconv.FormatInt(n/mb, 10) + " MB"
}

const (
	senseVoiceOfficialURL    = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
	kotobaWhisperOfficialURL = "https://huggingface.co/0x3/kotoba-whisper-v2.2-ggml/resolve/main/kotoba-whisper-v2.2-ggml-q5_0.bin"
	whisperTurboOfficialURL  = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin"
)

// DownloadURL 返回模型官方或镜像下载地址。
//
// mirrorBase 支持两种形式：
//   - Hugging Face 镜像主机（如 https://hf-mirror.com）：自动替换 https://huggingface.co 前缀；
//   - 自定义直链基址（如 https://mirror.example.com/asr）：对 whisper 模型拼 /<FileName>。
func (m Model) DownloadURL(mirrorBase string) string {
	var official string
	switch m {
	case SenseVoiceSmall:
		official = senseVoiceOfficialURL
	case KotobaWhisper:
		official = kotobaWhisperOfficialURL
	case WhisperTurbo:
		official = whisperTurboOfficialURL
	default:
		return ""
	}
	mb := strings.TrimRight(strings.TrimSpace(mirrorBase), "/")
	if mb == "" {
		return official
	}
	if strings.HasPrefix(official, "https://huggingface.co/") {
		// 若用户填的是 HF 镜像域名（不含路径），替换域名并保留仓库路径
		if strings.Count(mb, "/") == 2 {
			return mb + strings.TrimPrefix(official, "https://huggingface.co")
		}
		return mb + "/" + m.FileName()
	}
	// GitHub 镜像：若用户填了反代前缀（如 https://ghfast.top/https://github.com/... 或纯主机）
	if strings.HasPrefix(official, "https://github.com/") && strings.Contains(mb, "github") {
		return mb + strings.TrimPrefix(official, "https://github.com")
	}
	return official
}

// ModelsDir 模型持久化目录（userdata/models/，CPU/GPU 共用，绝不放 cache/）。
func ModelsDir() string { return filepath.Join(paths.Root(), "models") }

// ModelFile 返回模型权重路径（whisper 为 .bin 文件，SenseVoice 为 model.int8.onnx 路径）。
func ModelFile(m Model) string {
	if m == SenseVoiceSmall {
		return filepath.Join(ModelsDir(), m.FileName(), "model.int8.onnx")
	}
	return filepath.Join(ModelsDir(), m.FileName())
}

// ModelTokensFile 返回 SenseVoice 的 tokens.txt 路径（其他模型返回空串）。
func ModelTokensFile(m Model) string {
	if m == SenseVoiceSmall {
		return filepath.Join(ModelsDir(), m.FileName(), "tokens.txt")
	}
	return ""
}

// ModelInfo 返回给设置页和 Bus 命令展示的模型完整元数据。
type ModelInfo struct {
	Key            string `json:"key"`
	DisplayName    string `json:"display_name"`
	Description    string `json:"description"`
	Engine         string `json:"engine"`
	FileName       string `json:"file_name"`
	ApproxSize     int64  `json:"approx_size"`
	SizeLabel      string `json:"size_label"`
	Downloaded     bool   `json:"downloaded"`
	DownloadedSize int64  `json:"downloaded_size"`
}

// ListModelInfos 返回全部 3 款主力模型的本地状态快照。
func ListModelInfos() []ModelInfo {
	out := make([]ModelInfo, 0, len(allModels))
	for _, m := range allModels {
		out = append(out, ModelInfo{
			Key:            string(m),
			DisplayName:    m.DisplayName(),
			Description:    m.Description(),
			Engine:         string(m.Engine()),
			FileName:       m.FileName(),
			ApproxSize:     m.ApproxSize(),
			SizeLabel:      m.SizeLabel(),
			Downloaded:     Downloaded(m),
			DownloadedSize: DownloadedSize(m),
		})
	}
	return out
}

// DownloadedSize 已下载模型的体积（字节），未下载返回 0。
func DownloadedSize(m Model) int64 {
	if m == SenseVoiceSmall {
		st1, err1 := os.Stat(ModelFile(m))
		st2, err2 := os.Stat(ModelTokensFile(m))
		if err1 != nil || err2 != nil {
			return 0
		}
		return st1.Size() + st2.Size()
	}
	st, err := os.Stat(ModelFile(m))
	if err != nil {
		return 0
	}
	return st.Size()
}

// Downloaded 已下载且非半截文件（> 1MB）。
func Downloaded(m Model) bool { return DownloadedSize(m) > 1024*1024 }

// Delete 删掉一个模型权重。
func Delete(m Model) error {
	if m == SenseVoiceSmall {
		dir := filepath.Join(ModelsDir(), m.FileName())
		if _, err := os.Stat(dir); err != nil {
			return nil
		}
		if err := os.RemoveAll(dir); err != nil {
			return fmt.Errorf("删除模型目录失败: %w", err)
		}
		return nil
	}
	f := ModelFile(m)
	if _, err := os.Stat(f); err != nil {
		return nil
	}
	if err := os.Remove(f); err != nil {
		return fmt.Errorf("删除模型失败: %w", err)
	}
	return nil
}

// LegacyModelInfo 旧版 Whisper 权重文件信息（tiny/base/medium/large-v3）。
type LegacyModelInfo struct {
	Name string `json:"name"`
	Path string `json:"path"`
	Size int64  `json:"size"`
}

func isLegacyWhisperFile(name string) bool {
	lower := strings.ToLower(name)
	if !strings.HasSuffix(lower, ".bin") {
		return false
	}
	// 保留新主力模型，绝不误删
	if strings.Contains(lower, "turbo") || strings.Contains(lower, "kotoba") {
		return false
	}
	for _, prefix := range []string{"ggml-tiny", "ggml-base", "ggml-medium", "ggml-large"} {
		if strings.HasPrefix(lower, prefix) {
			return true
		}
	}
	return false
}

// LegacyModelFiles 扫描 ModelsDir 中残留的老模型文件。
func LegacyModelFiles() []LegacyModelInfo {
	entries, err := os.ReadDir(ModelsDir())
	if err != nil {
		return nil
	}
	var out []LegacyModelInfo
	for _, e := range entries {
		if e.IsDir() || !isLegacyWhisperFile(e.Name()) {
			continue
		}
		info, err := e.Info()
		if err != nil {
			continue
		}
		out = append(out, LegacyModelInfo{
			Name: e.Name(),
			Path: filepath.Join(ModelsDir(), e.Name()),
			Size: info.Size(),
		})
	}
	return out
}

// PurgeLegacyModels 一键清理旧版 tiny/base/medium/large-v3 权重文件，返回删除数与释放字节数。
func PurgeLegacyModels() (int, int64, error) {
	files := LegacyModelFiles()
	var removed int
	var freed int64
	for _, f := range files {
		if err := os.Remove(f.Path); err != nil && !os.IsNotExist(err) {
			return removed, freed, fmt.Errorf("删除旧模型 %s 失败: %w", f.Name, err)
		}
		removed++
		freed += f.Size
	}
	return removed, freed, nil
}

// Download 下载模型并返回落盘主权重路径。
// 流式写临时文件 + Content-Length 校验 + 原子改名，中断不会留下半截损坏文件。
func Download(ctx context.Context, m Model, mirrorBase string, onProgress func(done, total int64)) (string, error) {
	u := m.DownloadURL(mirrorBase)
	if !strings.HasPrefix(strings.ToLower(u), "https://") {
		return "", fmt.Errorf("模型下载地址必须为 https: %s", u)
	}
	dir := ModelsDir()
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", fmt.Errorf("建模型目录失败: %w", err)
	}

	if m == SenseVoiceSmall {
		return downloadSenseVoice(ctx, u, dir, onProgress)
	}

	target := ModelFile(m)
	tmp := target + ".part"
	if err := downloadTo(ctx, u, tmp, onProgress); err != nil {
		_ = os.Remove(tmp)
		return "", err
	}
	_ = os.Remove(target)
	if err := os.Rename(tmp, target); err != nil {
		_ = os.Remove(tmp)
		return "", fmt.Errorf("改名失败: %w", err)
	}
	return target, nil
}

func downloadSenseVoice(ctx context.Context, u, modelsDir string, onProgress func(done, total int64)) (string, error) {
	archiveTmp := filepath.Join(modelsDir, "sense-voice-small-int8.tar.bz2.part")
	if err := downloadTo(ctx, u, archiveTmp, onProgress); err != nil {
		_ = os.Remove(archiveTmp)
		return "", err
	}
	defer os.Remove(archiveTmp)

	stageDir := filepath.Join(modelsDir, SenseVoiceSmall.FileName()+".part")
	_ = os.RemoveAll(stageDir)
	if err := os.MkdirAll(stageDir, 0o755); err != nil {
		return "", fmt.Errorf("建临时解压目录失败: %w", err)
	}
	if err := extractSenseVoiceTarBz2(archiveTmp, stageDir); err != nil {
		_ = os.RemoveAll(stageDir)
		return "", err
	}
	finalDir := filepath.Join(modelsDir, SenseVoiceSmall.FileName())
	_ = os.RemoveAll(finalDir)
	if err := os.Rename(stageDir, finalDir); err != nil {
		_ = os.RemoveAll(stageDir)
		return "", fmt.Errorf("落盘 SenseVoice 模型失败: %w", err)
	}
	return ModelFile(SenseVoiceSmall), nil
}

func extractSenseVoiceTarBz2(archivePath, dstDir string) error {
	f, err := os.Open(archivePath)
	if err != nil {
		return fmt.Errorf("打开模型归档失败: %w", err)
	}
	defer f.Close()

	tr := tar.NewReader(bzip2.NewReader(f))
	var gotModel, gotTokens bool
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return fmt.Errorf("解压 SenseVoice 模型失败: %w", err)
		}
		if hdr.Typeflag != tar.TypeReg {
			continue
		}
		base := filepath.Base(strings.ReplaceAll(hdr.Name, "\\", "/"))
		if base != "model.int8.onnx" && base != "tokens.txt" {
			continue
		}
		outPath := filepath.Join(dstDir, base)
		out, err := os.Create(outPath)
		if err != nil {
			return fmt.Errorf("写入 %s 失败: %w", base, err)
		}
		_, cerr := io.Copy(out, tr)
		closeErr := out.Close()
		if cerr != nil || closeErr != nil {
			if cerr == nil {
				cerr = closeErr
			}
			return fmt.Errorf("写入 %s 失败: %w", base, cerr)
		}
		if base == "model.int8.onnx" {
			gotModel = true
		} else if base == "tokens.txt" {
			gotTokens = true
		}
	}
	if !gotModel || !gotTokens {
		return fmt.Errorf("SenseVoice 归档缺少必要文件（model.int8.onnx=%v, tokens.txt=%v）", gotModel, gotTokens)
	}
	return nil
}

// downloadTo 流式下载到文件（带进度与 Content-Length 校验）。
func downloadTo(ctx context.Context, u, out string, onProgress func(done, total int64)) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return fmt.Errorf("下载请求失败: %w", err)
	}
	resp, err := httpx.Client().Do(req)
	if err != nil {
		return fmt.Errorf("下载请求失败: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("下载失败: HTTP %d", resp.StatusCode)
	}
	total := resp.ContentLength
	if total < 0 {
		total = 0
	}
	f, err := os.Create(out)
	if err != nil {
		return fmt.Errorf("建文件失败: %w", err)
	}
	defer f.Close()

	buf := make([]byte, 256*1024)
	var got int64
	for {
		if ctx.Err() != nil {
			return fmt.Errorf("下载已取消")
		}
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := f.Write(buf[:n]); werr != nil {
				return fmt.Errorf("写入失败: %w", werr)
			}
			got += int64(n)
			if onProgress != nil {
				onProgress(got, total)
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			return fmt.Errorf("下载中断: %w", rerr)
		}
	}
	if total > 0 && got != total {
		return fmt.Errorf("下载不完整: 收到 %d 字节，应当是 %d —— 网络中途断了，请重试", got, total)
	}
	return nil
}
