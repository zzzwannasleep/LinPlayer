package shaders

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"linplayer/core/httpx"
	"linplayer/core/system"
)

// 上游固定 commit（确保 SHA256 与行为完全可复现）。
const (
	ArnetUpstreamCommit = "c7d2d8dbb5364c550e5bfb738860fc9bcc0ea424"
	ArnetUpstreamBase   = "https://raw.githubusercontent.com/TianZerL/ACNetGLSL/" + ArnetUpstreamCommit + "/glsl/arnet/"
)

// ErrArnetNotReady 表示用户尝试选用或恢复的 ARNet 档位尚未下载并预编译就绪。
var ErrArnetNotReady = errors.New("ARNet 档位尚未下载并预编译就绪")

// ArnetSpec 定义一个 ARNet 超分辨率档位的完整元信息。
type ArnetSpec struct {
	ID           string `json:"id"`
	Name         string `json:"name"`
	Subtitle     string `json:"subtitle"`
	Category     string `json:"category"` // "default" | "advanced"
	UpstreamFile string `json:"upstream_file"`
	URL          string `json:"url"`
	ComputeLabel string `json:"compute_label"`
	Bytes        int64  `json:"bytes"`
	SHA256       string `json:"sha256"`
	AllowMedium  bool   `json:"allow_medium"`
}

// ArnetReadyMark 落盘于 <level>.ready.json 的就绪标记。
type ArnetReadyMark struct {
	Level      string `json:"level"`
	RawSHA256  string `json:"raw_sha256"`
	Compiled   bool   `json:"compiled"`
	VO         string `json:"vo,omitempty"`
	CompiledAt string `json:"compiled_at"`
}

var arnetCatalog = []ArnetSpec{
	// 默认 4 档（hdn 轻度降噪，泛用推荐）
	{
		ID:           "arnet_b8",
		Name:         "ARNet Lite · 轻量超分",
		Subtitle:     "9.8K 参数 · 1× 算力 · 手机/TV/核显适用",
		Category:     "default",
		UpstreamFile: "arnet_f8b8_hdn.glsl",
		URL:          ArnetUpstreamBase + "arnet_f8b8_hdn.glsl",
		ComputeLabel: "1×",
		Bytes:        171068,
		SHA256:       "b88b47c7b554e0106c3531f5cce491bc14161735d45463de2ace896243eeac8a",
		AllowMedium:  true,
	},
	{
		ID:           "arnet_b16",
		Name:         "ARNet Standard · 均衡超分",
		Subtitle:     "19.3K 参数 · 2× 算力 · 主流核显/入门独显",
		Category:     "default",
		UpstreamFile: "arnet_f8b16_hdn.glsl",
		URL:          ArnetUpstreamBase + "arnet_f8b16_hdn.glsl",
		ComputeLabel: "2×",
		Bytes:        333285,
		SHA256:       "8659f37ff5877f0e7d084301997850b03bad472c7a615fe0f0e21967e7dd7012",
		AllowMedium:  false,
	},
	{
		ID:           "arnet_b32",
		Name:         "ARNet High · 高清超分",
		Subtitle:     "38.1K 参数 · 4× 算力 · 主流独显推荐",
		Category:     "default",
		UpstreamFile: "arnet_f8b32_hdn.glsl",
		URL:          ArnetUpstreamBase + "arnet_f8b32_hdn.glsl",
		ComputeLabel: "4×",
		Bytes:        658347,
		SHA256:       "e6125775f878f70a038c57e7ac63a85f4bf28c157d355db57514fcc46903fd6a",
		AllowMedium:  false,
	},
	{
		ID:           "arnet_b64",
		Name:         "ARNet Ultra · 极致超分",
		Subtitle:     "75.7K 参数 · 8× 算力 · 中高端独显",
		Category:     "default",
		UpstreamFile: "arnet_f8b64_hdn.glsl",
		URL:          ArnetUpstreamBase + "arnet_f8b64_hdn.glsl",
		ComputeLabel: "8×",
		Bytes:        1308422,
		SHA256:       "b042892a291f518d223597e674b9c062db1f6df2034bd39d13875eb06596d0c0",
		AllowMedium:  false,
	},
	// 高级设置：老番线条修复（box_hdn 变体，默认折叠）
	{
		ID:           "arnet_b8_box",
		Name:         "老番线条修复 · 轻量",
		Subtitle:     "Box 退化线条还原 + 轻降噪 · 1× 算力",
		Category:     "advanced",
		UpstreamFile: "arnet_f8b8_box_hdn.glsl",
		URL:          ArnetUpstreamBase + "arnet_f8b8_box_hdn.glsl",
		ComputeLabel: "1×",
		Bytes:        171021,
		SHA256:       "8f672e8aca3e1a1065631f26c6409f51cf94c033b1f4d10b1a4bbb28fcece08c",
		AllowMedium:  true,
	},
	{
		ID:           "arnet_b16_box",
		Name:         "老番线条修复 · 均衡",
		Subtitle:     "Box 退化线条还原 + 轻降噪 · 2× 算力",
		Category:     "advanced",
		UpstreamFile: "arnet_f8b16_box_hdn.glsl",
		URL:          ArnetUpstreamBase + "arnet_f8b16_box_hdn.glsl",
		ComputeLabel: "2×",
		Bytes:        333425,
		SHA256:       "2c530e8132335b1a1da6f9f9a9942085af5e6f5d02234d90181f88139a982ac5",
		AllowMedium:  false,
	},
	{
		ID:           "arnet_b32_box",
		Name:         "老番线条修复 · 高清",
		Subtitle:     "Box 退化线条还原 + 轻降噪 · 4× 算力",
		Category:     "advanced",
		UpstreamFile: "arnet_f8b32_box_hdn.glsl",
		URL:          ArnetUpstreamBase + "arnet_f8b32_box_hdn.glsl",
		ComputeLabel: "4×",
		Bytes:        659009,
		SHA256:       "d554085759f56272e510a570b379c2a85677bad4675f2ae1ec01661b7b519de5",
		AllowMedium:  false,
	},
	{
		ID:           "arnet_b64_box",
		Name:         "老番线条修复 · 极致",
		Subtitle:     "Box 退化线条还原 + 轻降噪 · 8× 算力",
		Category:     "advanced",
		UpstreamFile: "arnet_f8b64_box_hdn.glsl",
		URL:          ArnetUpstreamBase + "arnet_f8b64_box_hdn.glsl",
		ComputeLabel: "8×",
		Bytes:        1309166,
		SHA256:       "98f860aa54780af70a5891e896ed9bcfd140c5843136db600da3d8436fcd7b83",
		AllowMedium:  false,
	},
}

// 测试可覆写的下载依赖。
var (
	arnetHeaderTimeout        = 15 * time.Second
	arnetDownloadCandidatesFn = system.GitHubDownloadCandidates
	arnetApplyProxyFn         = system.ApplyGitHubProxy
	arnetShouldFallbackFn     = system.ShouldFallbackGitHubProxy
	arnetHTTPClientFn         = httpx.Client
)

// AllArnetSpecs 返回全部 8 个 ARNet 档位（不按平台算力裁剪）。
func AllArnetSpecs() []ArnetSpec {
	out := make([]ArnetSpec, len(arnetCatalog))
	copy(out, arnetCatalog)
	return out
}

// ArnetSpecsForTier 返回指定算力档位下开放的 ARNet 档位清单。
// TierMedium（移动端）仅开放 arnet_b8 与 arnet_b8_box；TierHigh（PC 端）开放全部 8 档。
func ArnetSpecsForTier(t Tier) []ArnetSpec {
	if t == TierHigh {
		return AllArnetSpecs()
	}
	out := make([]ArnetSpec, 0, 2)
	for _, s := range arnetCatalog {
		if s.AllowMedium {
			out = append(out, s)
		}
	}
	return out
}

// ArnetSpecs 返回当前平台算力档下开放的 ARNet 档位清单。
func ArnetSpecs() []ArnetSpec {
	return ArnetSpecsForTier(CurrentTier())
}

// ArnetSpecOf 按 ID 查找 ARNet 档位（覆盖全部 8 档）。
func ArnetSpecOf(id string) (ArnetSpec, bool) {
	for _, s := range arnetCatalog {
		if s.ID == id {
			return s, true
		}
	}
	return ArnetSpec{}, false
}

// IsArnetLevel 判断给定档位 ID 是否属于 ARNet 系列。
func IsArnetLevel(id string) bool {
	_, ok := ArnetSpecOf(id)
	return ok
}

// ResolveArnetForTier 按平台算力档解析目标 ARNet 档位（含跨端同步降级）。
// 在 TierMedium（移动端）：
//   - 高级档（category == "advanced" 或 _box 后缀）自动降级到 arnet_b8_box
//   - 默认高档自动降级到 arnet_b8
func ResolveArnetForTier(id string, tier Tier) (ArnetSpec, bool) {
	spec, ok := ArnetSpecOf(id)
	if !ok {
		return ArnetSpec{}, false
	}
	if tier == TierMedium && !spec.AllowMedium {
		if spec.Category == "advanced" || strings.HasSuffix(spec.ID, "_box") {
			return ArnetSpecOf("arnet_b8_box")
		}
		return ArnetSpecOf("arnet_b8")
	}
	return spec, true
}

// ArnetShaderPath 返回改写后落盘的 ARNet .glsl 绝对路径。
func ArnetShaderPath(dir, id string) string {
	return filepath.Join(dir, id+".glsl")
}

// ArnetReadyMarkPath 返回 ARNet 档位的就绪标记文件路径（<id>.ready.json）。
func ArnetReadyMarkPath(dir, id string) string {
	return filepath.Join(dir, id+".ready.json")
}

// IsArnetReady 判断指定 ARNet 档位是否已下载、校验、改写并预编译就绪。
func IsArnetReady(dir, id string) bool {
	spec, ok := ArnetSpecOf(id)
	if !ok {
		return false
	}
	st, err := os.Stat(ArnetShaderPath(dir, spec.ID))
	if err != nil || st.IsDir() || st.Size() == 0 {
		return false
	}
	b, err := os.ReadFile(ArnetReadyMarkPath(dir, spec.ID))
	if err != nil {
		return false
	}
	var mark ArnetReadyMark
	if err := json.Unmarshal(b, &mark); err != nil {
		return false
	}
	return mark.Level == spec.ID &&
		mark.Compiled &&
		strings.EqualFold(mark.RawSHA256, spec.SHA256)
}

// WriteArnetReadyMark 原子写入 <id>.ready.json 就绪标记。
func WriteArnetReadyMark(dir, id, vo string) error {
	spec, ok := ArnetSpecOf(id)
	if !ok {
		return fmt.Errorf("未知的 ARNet 档位: %s", id)
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return fmt.Errorf("创建 ARNet 目录失败: %w", err)
	}
	mark := ArnetReadyMark{
		Level:      spec.ID,
		RawSHA256:  spec.SHA256,
		Compiled:   true,
		VO:         vo,
		CompiledAt: time.Now().UTC().Format(time.RFC3339),
	}
	data, err := json.MarshalIndent(mark, "", "  ")
	if err != nil {
		return err
	}
	target := ArnetReadyMarkPath(dir, spec.ID)
	tmp := target + ".tmp"
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		return fmt.Errorf("写入就绪标记失败: %w", err)
	}
	if err := os.Rename(tmp, target); err != nil {
		_ = os.Remove(tmp)
		return fmt.Errorf("原子替换就绪标记失败: %w", err)
	}
	return nil
}

// RemoveArnet 删除指定 ARNet 档位的着色器文件、就绪标记与残留临时文件。
func RemoveArnet(dir, id string) error {
	if _, ok := ArnetSpecOf(id); !ok {
		return fmt.Errorf("未知的 ARNet 档位: %s", id)
	}
	var firstErr error
	for _, p := range []string{
		ArnetShaderPath(dir, id),
		ArnetReadyMarkPath(dir, id),
		ArnetShaderPath(dir, id) + ".part",
		ArnetReadyMarkPath(dir, id) + ".tmp",
	} {
		if err := os.Remove(p); err != nil && !os.IsNotExist(err) && firstErr == nil {
			firstErr = err
		}
	}
	return firstErr
}

// RewriteArnetGate 将上游 ARNet 的窗口放大比例门槛：
//
//	//!WHEN OUTPUT.w LUMA.w / 1.2 > OUTPUT.h LUMA.h / 1.2 > *
//
// 统一改写为源分辨率显存安全守卫：
//
//	//!WHEN LUMA.w 2048 < LUMA.h 1200 < *
//
// 效果：≤1080p 片源在任意窗口尺寸下均执行 2× 亮度超采；4K 片源自动跳过防爆显存。
func RewriteArnetGate(raw []byte) []byte {
	const safeGate = "//!WHEN LUMA.w 2048 < LUMA.h 1200 < *"
	lines := strings.Split(string(raw), "\n")
	changed := false
	for i, l := range lines {
		hasCR := strings.HasSuffix(l, "\r")
		trimmed := strings.TrimSpace(l)
		if strings.HasPrefix(trimmed, "//!WHEN") &&
			strings.Contains(trimmed, "OUTPUT.") &&
			strings.Contains(trimmed, "LUMA.") {
			if hasCR {
				lines[i] = safeGate + "\r"
			} else {
				lines[i] = safeGate
			}
			changed = true
		}
	}
	if !changed {
		return raw
	}
	return []byte(strings.Join(lines, "\n"))
}

// DownloadArnet 从 GitHub（自动复用设置页镜像代理与内置 fallback）下载指定 ARNet 着色器，
// 校验原始 SHA256，校验通过后用 RewriteArnetGate 改写并原子落盘到 <dir>/<id>.glsl。
func DownloadArnet(ctx context.Context, dir, id string, onProgress func(done, total int64)) (string, error) {
	spec, ok := ArnetSpecOf(id)
	if !ok {
		return "", fmt.Errorf("未知的 ARNet 档位: %s", id)
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", fmt.Errorf("创建 ARNet 目录失败: %w", err)
	}

	finalPath := ArnetShaderPath(dir, spec.ID)
	partPath := finalPath + ".part"
	_ = os.Remove(partPath)

	cands := arnetDownloadCandidatesFn(spec.URL)
	if len(cands) == 0 {
		cands = []string{""}
	}

	var (
		lastErr    error
		lastStatus int
	)
	for i, cand := range cands {
		if ctx.Err() != nil {
			return "", fmt.Errorf("下载已取消: %w", ctx.Err())
		}
		targetURL := arnetApplyProxyFn(cand, spec.URL)
		raw, status, err := fetchArnetOnce(ctx, targetURL, spec.Bytes, onProgress)
		if err != nil {
			if ctx.Err() != nil {
				return "", fmt.Errorf("下载已取消: %w", ctx.Err())
			}
			lastErr = err
			lastStatus = status
			if arnetShouldFallbackFn(cand, status, err) && i+1 < len(cands) {
				continue
			}
			break
		}

		// 校验原始字节 SHA256
		sum := sha256.Sum256(raw)
		gotHex := hex.EncodeToString(sum[:])
		if !strings.EqualFold(gotHex, spec.SHA256) {
			_ = os.Remove(partPath)
			lastErr = fmt.Errorf("SHA256 校验失败: 期望 %s, 实得 %s", spec.SHA256, gotHex)
			lastStatus = 0
			// 若是镜像返回了 HTML 错页等损坏内容，允许继续尝试下一候选
			if i+1 < len(cands) {
				continue
			}
			break
		}

		// 校验通过后执行显存守卫改写并原子落盘
		rewritten := RewriteArnetGate(raw)
		if err := os.WriteFile(partPath, rewritten, 0o644); err != nil {
			_ = os.Remove(partPath)
			return "", fmt.Errorf("写入临时着色器失败: %w", err)
		}
		if err := os.Rename(partPath, finalPath); err != nil {
			_ = os.Remove(partPath)
			return "", fmt.Errorf("落盘着色器失败: %w", err)
		}
		return finalPath, nil
	}

	_ = os.Remove(partPath)
	if lastStatus > 0 {
		return "", fmt.Errorf("下载 %s 失败: HTTP %d", spec.ID, lastStatus)
	}
	if lastErr != nil {
		return "", fmt.Errorf("下载 %s 失败: %w", spec.ID, lastErr)
	}
	return "", fmt.Errorf("下载 %s 失败", spec.ID)
}

func fetchArnetOnce(ctx context.Context, targetURL string, expectedBytes int64, onProgress func(done, total int64)) ([]byte, int, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, targetURL, nil)
	if err != nil {
		return nil, 0, err
	}
	resp, err := doArnetHeaderTimeout(ctx, req, arnetHeaderTimeout)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, resp.StatusCode, fmt.Errorf("HTTP %d", resp.StatusCode)
	}

	total := resp.ContentLength
	if total <= 0 {
		total = expectedBytes
	}

	var buf bytes.Buffer
	if total > 0 && total < 16*1024*1024 {
		buf.Grow(int(total))
	}

	chunk := make([]byte, 32*1024)
	var done int64
	for {
		n, rerr := resp.Body.Read(chunk)
		if n > 0 {
			buf.Write(chunk[:n])
			done += int64(n)
			if onProgress != nil {
				onProgress(done, total)
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			return nil, resp.StatusCode, rerr
		}
	}
	return buf.Bytes(), resp.StatusCode, nil
}

type arnetCancelOnClose struct {
	io.ReadCloser
	cancel context.CancelFunc
	once   sync.Once
}

func (c *arnetCancelOnClose) Close() error {
	err := c.ReadCloser.Close()
	c.once.Do(c.cancel)
	return err
}

func doArnetHeaderTimeout(parent context.Context, req *http.Request, timeout time.Duration) (*http.Response, error) {
	if timeout <= 0 {
		return arnetHTTPClientFn().Do(req.WithContext(parent))
	}
	ctx, cancel := context.WithCancel(parent)
	var mu sync.Mutex
	done := false
	timer := time.AfterFunc(timeout, func() {
		mu.Lock()
		if !done {
			cancel()
		}
		mu.Unlock()
	})
	resp, err := arnetHTTPClientFn().Do(req.WithContext(ctx))
	mu.Lock()
	done = true
	timer.Stop()
	mu.Unlock()
	if err != nil {
		cancel()
		return nil, err
	}
	resp.Body = &arnetCancelOnClose{ReadCloser: resp.Body, cancel: cancel}
	return resp, nil
}
