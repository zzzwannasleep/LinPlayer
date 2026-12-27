package shaders

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestArnetCatalog完整性(t *testing.T) {
	all := AllArnetSpecs()
	if len(all) != 8 {
		t.Fatalf("ARNet 应有 8 个档位, 实得 %d", len(all))
	}
	seenID := map[string]bool{}
	seenFile := map[string]bool{}
	seenHash := map[string]bool{}
	defaultCount, advCount, medCount := 0, 0, 0
	for _, s := range all {
		if s.ID == "" || s.Name == "" || s.Subtitle == "" || s.UpstreamFile == "" || s.ComputeLabel == "" {
			t.Errorf("档位字段不完整: %+v", s)
		}
		if s.Bytes <= 0 {
			t.Errorf("档位 %s 字节数非法: %d", s.ID, s.Bytes)
		}
		if len(s.SHA256) != 64 {
			t.Errorf("档位 %s SHA256 长度应为 64, 实得 %d", s.ID, len(s.SHA256))
		}
		if !strings.HasPrefix(s.URL, ArnetUpstreamBase) || !strings.HasSuffix(s.URL, s.UpstreamFile) {
			t.Errorf("档位 %s URL 不规范: %s", s.ID, s.URL)
		}
		if seenID[s.ID] || seenFile[s.UpstreamFile] || seenHash[s.SHA256] {
			t.Errorf("档位 %s 存在重复 ID/文件名/SHA256", s.ID)
		}
		seenID[s.ID] = true
		seenFile[s.UpstreamFile] = true
		seenHash[s.SHA256] = true

		switch s.Category {
		case "default":
			defaultCount++
		case "advanced":
			advCount++
		default:
			t.Errorf("档位 %s 未知分类: %q", s.ID, s.Category)
		}
		if s.AllowMedium {
			medCount++
		}
		if !IsArnetLevel(s.ID) {
			t.Errorf("IsArnetLevel(%q) 应为 true", s.ID)
		}
	}
	if defaultCount != 4 || advCount != 4 || medCount != 2 {
		t.Fatalf("分类计数异常: default=%d advanced=%d allowMedium=%d", defaultCount, advCount, medCount)
	}
	if IsArnetLevel("ak_a") || IsArnetLevel("off") {
		t.Error("非 ARNet 档位不应判为 true")
	}
}

func TestArnetTier分层与跨端降级(t *testing.T) {
	high := ArnetSpecsForTier(TierHigh)
	if len(high) != 8 {
		t.Fatalf("TierHigh 应开放 8 档, 实得 %d", len(high))
	}
	med := ArnetSpecsForTier(TierMedium)
	if len(med) != 2 || med[0].ID != "arnet_b8" || med[1].ID != "arnet_b8_box" {
		t.Fatalf("TierMedium 应仅开放 arnet_b8 与 arnet_b8_box, 实得 %+v", med)
	}

	cases := []struct {
		in   string
		tier Tier
		want string
	}{
		{"arnet_b8", TierMedium, "arnet_b8"},
		{"arnet_b16", TierMedium, "arnet_b8"},
		{"arnet_b32", TierMedium, "arnet_b8"},
		{"arnet_b64", TierMedium, "arnet_b8"},
		{"arnet_b8_box", TierMedium, "arnet_b8_box"},
		{"arnet_b16_box", TierMedium, "arnet_b8_box"},
		{"arnet_b32_box", TierMedium, "arnet_b8_box"},
		{"arnet_b64_box", TierMedium, "arnet_b8_box"},
		{"arnet_b64", TierHigh, "arnet_b64"},
		{"arnet_b32_box", TierHigh, "arnet_b32_box"},
	}
	for _, tc := range cases {
		got, ok := ResolveArnetForTier(tc.in, tc.tier)
		if !ok || got.ID != tc.want {
			t.Errorf("ResolveArnetForTier(%q, %s) = (%q, %v), want %q", tc.in, tc.tier, got.ID, ok, tc.want)
		}
	}
	if _, ok := ResolveArnetForTier("unknown", TierMedium); ok {
		t.Error("未知档位应返回 false")
	}
}

func TestRewriteArnetGate(t *testing.T) {
	src := strings.Join([]string{
		"//!DESC ARNet pass 1",
		"//!HOOK LUMA",
		"//!BIND HOOKED",
		"//!WHEN OUTPUT.w LUMA.w / 1.2 > OUTPUT.h LUMA.h / 1.2 > *",
		"vec4 hook() { return vec4(0.0); }",
		"//!DESC ARNet pass 2",
		"//!HOOK LUMA",
		"//!WHEN OUTPUT.w LUMA.w / 1.2 > OUTPUT.h LUMA.h / 1.2 > *",
		"vec4 hook() { return vec4(1.0); }",
	}, "\n")

	out := string(RewriteArnetGate([]byte(src)))
	if strings.Contains(out, "OUTPUT.w LUMA.w") {
		t.Fatalf("仍有未改写的 OUTPUT //!WHEN 门槛:\n%s", out)
	}
	if got := strings.Count(out, "//!WHEN LUMA.w 2048 < LUMA.h 1200 < *"); got != 2 {
		t.Fatalf("应改写 2 处 //!WHEN 守卫, 实得 %d:\n%s", got, out)
	}
}

func TestDownloadArnet镜像Fallback与SHA256校验(t *testing.T) {
	payload := []byte("//!HOOK LUMA\n//!WHEN OUTPUT.w LUMA.w / 1.2 > OUTPUT.h LUMA.h / 1.2 > *\nvec4 hook(){return vec4(0);}\n")
	sum := sha256.Sum256(payload)
	wantHash := hex.EncodeToString(sum[:])

	// 临时替换 arnetCatalog[0] 的 SHA256 与 Bytes，测试结束后恢复
	origSpec := arnetCatalog[0]
	arnetCatalog[0].SHA256 = wantHash
	arnetCatalog[0].Bytes = int64(len(payload))
	defer func() { arnetCatalog[0] = origSpec }()

	// 3 个候选服务器：1) 返回 502；2) 返回 200 但内容损坏（SHA256 失败）；3) 返回正确载荷
	srvFail := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusBadGateway)
	}))
	defer srvFail.Close()

	srvCorrupt := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("<html>bad mirror error page</html>"))
	}))
	defer srvCorrupt.Close()

	srvGood := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(payload)
	}))
	defer srvGood.Close()

	origCands := arnetDownloadCandidatesFn
	origApply := arnetApplyProxyFn
	origClient := arnetHTTPClientFn
	defer func() {
		arnetDownloadCandidatesFn = origCands
		arnetApplyProxyFn = origApply
		arnetHTTPClientFn = origClient
	}()

	arnetDownloadCandidatesFn = func(targetURL string) []string {
		return []string{srvFail.URL, srvCorrupt.URL, srvGood.URL}
	}
	arnetApplyProxyFn = func(proxyBase, rawURL string) string {
		return proxyBase + "/arnet_f8b8_hdn.glsl"
	}
	arnetHTTPClientFn = func() *http.Client { return srvGood.Client() }

	dir := t.TempDir()
	var lastDone int64
	gotPath, err := DownloadArnet(context.Background(), dir, "arnet_b8", func(done, total int64) {
		lastDone = done
	})
	if err != nil {
		t.Fatalf("DownloadArnet 应通过 fallback 成功, 实得错误: %v", err)
	}
	if gotPath != ArnetShaderPath(dir, "arnet_b8") {
		t.Fatalf("落盘路径不对: %s", gotPath)
	}
	if lastDone != int64(len(payload)) {
		t.Fatalf("进度回调字节数不对: got=%d want=%d", lastDone, len(payload))
	}
	written, err := os.ReadFile(gotPath)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(written), "//!WHEN LUMA.w 2048 < LUMA.h 1200 < *") {
		t.Fatalf("落盘文件未应用显存守卫改写:\n%s", string(written))
	}
	if _, err := os.Stat(gotPath + ".part"); !os.IsNotExist(err) {
		t.Error("成功后不应残留 .part 临时文件")
	}

	// 验证全部候选都校验失败时报错且清理 .part
	arnetDownloadCandidatesFn = func(targetURL string) []string {
		return []string{srvCorrupt.URL}
	}
	dir2 := t.TempDir()
	if _, err := DownloadArnet(context.Background(), dir2, "arnet_b8", nil); err == nil {
		t.Fatal("SHA256 不匹配时必须报错")
	}
	if _, err := os.Stat(ArnetShaderPath(dir2, "arnet_b8") + ".part"); !os.IsNotExist(err) {
		t.Error("失败后必须清理 .part 临时文件")
	}
}

func TestArnetReadyAndResolvePaths(t *testing.T) {
	shaderSrc := t.TempDir()
	arnetDir := t.TempDir()

	// 未就绪时 ResolvePaths 返回 ErrArnetNotReady
	if _, err := ResolvePaths(shaderSrc, arnetDir, "arnet_b8"); !errors.Is(err, ErrArnetNotReady) {
		t.Fatalf("未就绪时应返回 ErrArnetNotReady, 实得: %v", err)
	}
	if IsArnetReady(arnetDir, "arnet_b8") {
		t.Fatal("未写文件时不该判为 ready")
	}

	// 写入 .glsl 和 ready 标记后就绪
	if err := os.WriteFile(ArnetShaderPath(arnetDir, "arnet_b8"), []byte("// ok\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := WriteArnetReadyMark(arnetDir, "arnet_b8", "gpu-next"); err != nil {
		t.Fatal(err)
	}
	if !IsArnetReady(arnetDir, "arnet_b8") {
		t.Fatal("写入文件与标记后应判为 ready")
	}
	paths, err := ResolvePaths(shaderSrc, arnetDir, "arnet_b8")
	if err != nil || len(paths) != 1 || paths[0] != ArnetShaderPath(arnetDir, "arnet_b8") {
		t.Fatalf("ResolvePaths(arnet_b8) = (%v, %v)", paths, err)
	}
	if !filepath.IsAbs(paths[0]) {
		t.Errorf("返回路径必须是绝对路径: %s", paths[0])
	}

	// RemoveArnet 后不再就绪
	if err := RemoveArnet(arnetDir, "arnet_b8"); err != nil {
		t.Fatal(err)
	}
	if IsArnetReady(arnetDir, "arnet_b8") {
		t.Fatal("RemoveArnet 后不应再判为 ready")
	}
}
