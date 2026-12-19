package system

// 一条龙更新测试：独立目录、强制 SHA256SUMS.txt、快照复用、generation 竞态、
// Range 断点续传、磁盘空间预检、stageZip 安全闸门、apply-update.ps1 实跑（正常/超时/回滚）。

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"linplayer/core/paths"
)

func sha256Hex(b []byte) string {
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

func makeZip(t *testing.T, names ...string) string {
	t.Helper()
	p := filepath.Join(t.TempDir(), "u.zip")
	f, err := os.Create(p)
	if err != nil {
		t.Fatal(err)
	}
	w := zip.NewWriter(f)
	for _, n := range names {
		e, err := w.Create(n)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := e.Write([]byte("x")); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	_ = f.Close()
	return p
}

func TestStageZip挡住越界路径与安全威胁(t *testing.T) {
	cases := []struct {
		name  string
		entry string
	}{
		{"父目录穿越", "../坏东西.txt"},
		{"Windows盘符相对路径", "C:evil.txt"},
		{"Windows盘符绝对路径", `C:\evil.txt`},
		{"UNC路径", `\\server\share\evil.txt`},
		{"userdata目录注入", "LinPlayer/userdata/config.json"},
		{"顶级userdata大小写变体", "UserData/history.json"},
		{"前导斜杠", "/etc/passwd"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			z := makeZip(t, "LinPlayer/LinPlayer.exe", tc.entry)
			dest := filepath.Join(t.TempDir(), "staged")
			if _, err := stageZip(z, dest, "LinPlayer.exe"); err == nil {
				t.Fatalf("%s (%s) 被放过了", tc.name, tc.entry)
			}
			if _, err := os.Stat(dest); !os.IsNotExist(err) {
				t.Fatalf("%s 拒绝后未清理 staged 目录", tc.name)
			}
		})
	}
}

func TestStageZip拦截Symlink(t *testing.T) {
	p := filepath.Join(t.TempDir(), "sym.zip")
	f, err := os.Create(p)
	if err != nil {
		t.Fatal(err)
	}
	w := zip.NewWriter(f)
	hdr := &zip.FileHeader{Name: "LinPlayer/link"}
	hdr.SetMode(os.ModeSymlink | 0o777)
	e, err := w.CreateHeader(hdr)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = e.Write([]byte("/etc/passwd"))
	_ = w.Close()
	_ = f.Close()

	dest := filepath.Join(t.TempDir(), "staged")
	if _, err := stageZip(p, dest, "LinPlayer.exe"); err == nil || !strings.Contains(err.Error(), "symlink") {
		t.Fatalf("symlink 应被拒绝，实得 %v", err)
	}
	if _, err := os.Stat(dest); !os.IsNotExist(err) {
		t.Fatal("symlink 拒绝后未清理 staged 目录")
	}
}

func TestStageZip拦截ZipBomb(t *testing.T) {
	origMax := maxSingleFileBytes
	maxSingleFileBytes = 1024 // 测试内下调上限，避免分配 512MB
	defer func() { maxSingleFileBytes = origMax }()

	p := filepath.Join(t.TempDir(), "bomb.zip")
	f, err := os.Create(p)
	if err != nil {
		t.Fatal(err)
	}
	w := zip.NewWriter(f)
	e, err := w.Create("LinPlayer/LinPlayer.exe")
	if err != nil {
		t.Fatal(err)
	}
	// 写入超过上限的实际字节（压缩流写入，LimitReader 按真实解压字节拦截）
	if _, err := e.Write(bytes.Repeat([]byte("A"), 4096)); err != nil {
		t.Fatal(err)
	}
	_ = w.Close()
	_ = f.Close()

	dest := filepath.Join(t.TempDir(), "staged")
	if _, err := stageZip(p, dest, "LinPlayer.exe"); err == nil || !strings.Contains(err.Error(), "上限") {
		t.Fatalf("Zip Bomb 应被拒绝，实得 %v", err)
	}
	if _, err := os.Stat(dest); !os.IsNotExist(err) {
		t.Fatal("Zip Bomb 拒绝后未清理 staged 目录")
	}
}

func TestStageZip钻进单层顶层目录(t *testing.T) {
	z := makeZip(t, "LinPlayer/LinPlayer.exe", "LinPlayer/lpcore.dll", "LinPlayer/Theme/a.axaml")
	dest := filepath.Join(t.TempDir(), "staged")
	root, err := stageZip(z, dest, "LinPlayer.exe")
	if err != nil {
		t.Fatal(err)
	}
	if root == dest {
		t.Fatal("没钻进 LinPlayer/ 那一层")
	}
	if _, err := os.Stat(filepath.Join(root, "lpcore.dll")); err != nil {
		t.Fatalf("负载根不对,里面没有 lpcore.dll: %v", err)
	}
}

func TestStageZip缺可执行文件就不覆盖(t *testing.T) {
	z := makeZip(t, "LinPlayer/README.txt")
	dest := filepath.Join(t.TempDir(), "staged")
	if _, err := stageZip(z, dest, "LinPlayer.exe"); err == nil {
		t.Fatal("包里没有主程序也放行了")
	}
	if _, err := os.Stat(dest); !os.IsNotExist(err) {
		t.Fatal("缺主程序拒绝后未清理 staged 目录")
	}
}

func TestApply脚本绝不清空安装目录(t *testing.T) {
	p := applyPlan{
		Pid: 4242, Staged: `C:\tmp\staged\LinPlayer`,
		Dir: `C:\程序\LinPlayer`, Exe: `C:\程序\LinPlayer\LinPlayer.exe`,
		Log:       `C:\程序\LinPlayer\userdata\logs\update.log`,
		Backup:    `C:\程序\LinPlayer\userdata\update\backup`,
		ErrorFile: `C:\程序\LinPlayer\userdata\update\last-update-error.json`,
		TargetTag: "v2.0.0-build105",
	}
	for _, goos := range []string{"windows", "linux"} {
		_, body := applyScript(goos, p)
		if !strings.Contains(body, "4242") {
			t.Fatalf("[%s] 脚本没等本进程退出", goos)
		}
		if !strings.Contains(body, p.Exe) {
			t.Fatalf("[%s] 覆盖完不重启", goos)
		}
		if strings.Contains(body, "/MIR") || strings.Contains(body, "/PURGE") || strings.Contains(body, "--delete") {
			t.Fatalf("[%s] 禁止使用镜像/清除模式:\n%s", goos, body)
		}
		if goos == "windows" && !strings.Contains(body, "/XD 'userdata'") {
			t.Fatalf("Windows 脚本必须显式包含 /XD 'userdata':\n%s", body)
		}
		for _, del := range []string{"Remove-Item -LiteralPath " + psq(p.Dir), "rm -rf " + shq(p.Dir)} {
			if strings.Contains(body, del) {
				t.Fatalf("[%s] 脚本在删安装目录:\n%s", goos, body)
			}
		}
	}
}

func TestWriteScript的ps1必须带BOM(t *testing.T) {
	dir := t.TempDir()
	p, err := writeScript(dir, "apply-update.ps1", "Write-Output '中文路径'\r\n")
	if err != nil {
		t.Fatal(err)
	}
	b, err := os.ReadFile(p)
	if err != nil {
		t.Fatal(err)
	}
	if len(b) < 3 || b[0] != 0xEF || b[1] != 0xBB || b[2] != 0xBF {
		t.Fatalf("ps1 没写 BOM,头三个字节是 % X", b[:min(3, len(b))])
	}
	p2, err := writeScript(dir, "apply-update.sh", "#!/bin/sh\n")
	if err != nil {
		t.Fatal(err)
	}
	b2, _ := os.ReadFile(p2)
	if len(b2) > 0 && b2[0] == 0xEF {
		t.Fatal("给 sh 脚本也加了 BOM")
	}
}

func TestPickAsset安卓认的是APK(t *testing.T) {
	names := []string{"SHA256SUMS.txt", "LinPlayer-Windows-Native-v1.2.0.zip", "app-arm64-v8a-release.apk"}
	i := pickAsset(names, [][]string{{".apk", "arm64", "!-tv-"}, {".apk"}})
	if i < 0 || names[i] != "app-arm64-v8a-release.apk" {
		t.Fatalf("安卓挑到了 %d(%v)", i, names)
	}
	both := []string{"app-arm64-v8a-release.apk", "app-tv-armeabi-v7a-release.apk"}
	if i := pickAsset(both, assetKeywordSetsFor("android", "arm", "")); i != 1 {
		t.Fatalf("TV(32 位)挑到了 %d:%v", i, both)
	}
	if i := pickAsset(both, assetKeywordSetsFor("android", "arm64", "")); i != 0 {
		t.Fatalf("手机挑到了 %d:%v", i, both)
	}
	if i := pickAsset(both[:1], assetKeywordSetsFor("android", "arm", "tv")); i != -1 {
		t.Fatalf("没有 TV 包时 32 位挑到了手机包(%d)", i)
	}
	if pickAsset([]string{"SHA256SUMS.txt"}, [][]string{{".apk"}}) != -1 {
		t.Fatal("挑不到时没返回 -1")
	}
}

func Test独立UpdateDir不受ClearCache影响(t *testing.T) {
	paths.SetRoot(t.TempDir())
	if err := paths.EnsureDirs(); err != nil {
		t.Fatal(err)
	}
	updPkg := filepath.Join(paths.UpdateDir(), "LinPlayer-Windows-Native-v2.0.0.zip")
	updScript := filepath.Join(paths.UpdateDir(), "apply-update.ps1")
	cacheFile := filepath.Join(paths.ImageCache(), "cover.jpg")
	for _, p := range []string{updPkg, updScript, cacheFile} {
		if err := os.WriteFile(p, []byte("keep"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	if err := paths.ClearCache(); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(cacheFile); !os.IsNotExist(err) {
		t.Fatal("缓存文件未被清空")
	}
	for _, keep := range []string{updPkg, updScript} {
		if _, err := os.Stat(keep); err != nil {
			t.Fatalf("ClearCache 误删了 UpdateDir 里的文件 %s: %v", keep, err)
		}
	}
}

func TestParseSHA256Sums_兼容点斜杠与星号(t *testing.T) {
	sum := strings.Repeat("a", 64)
	content := fmt.Sprintf("# comment\n%s  ./LinPlayer-Windows-Native-v2.0.0.zip\n%s *LinPlayer-Mobile-arm64-v8a-v2.0.0.apk\n",
		sum, strings.Repeat("b", 64))
	got, err := parseSHA256Sums(content, "LinPlayer-Windows-Native-v2.0.0.zip")
	if err != nil || got != sum {
		t.Fatalf("./ 前缀解析失败: got=%q err=%v", got, err)
	}
	got2, err := parseSHA256Sums(content, "LinPlayer-Mobile-arm64-v8a-v2.0.0.apk")
	if err != nil || got2 != strings.Repeat("b", 64) {
		t.Fatalf("* 前缀解析失败: got=%q err=%v", got2, err)
	}
	if _, err := parseSHA256Sums(content, "missing.zip"); err == nil || updateErrCode(err) != "checksum_missing" {
		t.Fatalf("缺失条目应返回 checksum_missing，实得 %v", err)
	}
}

// ---------------------------------------------------------------- 整条下载链路

func fakeReleaseWithChecksum(t *testing.T, body []byte, size int64, includeChecksum bool, checksumText string, apiHits *atomic.Int32) *httptest.Server {
	t.Helper()
	var base string
	winName := "LinPlayer-Windows-Native-v99.0.0.zip"
	if checksumText == "" {
		checksumText = fmt.Sprintf("%s  ./%s\n", sha256Hex(body), winName)
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/asset", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write(body)
	})
	mux.HandleFunc("/SHA256SUMS.txt", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(checksumText))
	})
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if apiHits != nil {
			apiHits.Add(1)
		}
		assets := []map[string]any{
			{"name": winName, "browser_download_url": base + "/asset", "size": size},
		}
		if includeChecksum {
			assets = append(assets, map[string]any{
				"name": "SHA256SUMS.txt", "browser_download_url": base + "/SHA256SUMS.txt", "size": len(checksumText),
			})
		}
		rel := map[string]any{
			"tag_name": "v99.0.0", "name": "v99", "body": "新版本",
			"html_url": "https://example.invalid/rel",
			"assets":   assets,
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(rel)
	})
	srv := httptest.NewServer(mux)
	base = srv.URL
	t.Cleanup(srv.Close)
	return srv
}

func waitPhase(t *testing.T) map[string]any {
	t.Helper()
	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		r := call(t, 9002, "system.updateProgress", nil)
		if !r.OK {
			t.Fatalf("问进度失败: %s", r.Msg)
		}
		ph, _ := r.Data["phase"].(string)
		if ph != "downloading" && ph != "verifying" && ph != "staging" {
			return r.Data
		}
		time.Sleep(30 * time.Millisecond)
	}
	t.Fatal("下载一直停在进行中")
	return nil
}

func TestDownloadUpdate下完了校验通过变成就绪且复用快照(t *testing.T) {
	resetUpdateTestState(t)
	paths.SetRoot(t.TempDir())
	upd = &updState{phase: "idle"}
	payload := bytes.Repeat([]byte("LP"), 5000)
	var apiHits atomic.Int32
	srv := fakeReleaseWithChecksum(t, payload, int64(len(payload)), true, "", &apiHits)
	githubAPI = srv.URL

	// 先 checkUpdate，再 downloadUpdate，应只打 1 次 GitHub API！
	if r := call(t, 9000, "system.checkUpdate", map[string]any{"force": true}); !r.OK {
		t.Fatalf("checkUpdate 失败: %s", r.Msg)
	}
	if r := call(t, 9001, "system.downloadUpdate", map[string]any{"tag": "v99.0.0"}); !r.OK {
		t.Fatalf("开下载失败: %s", r.Msg)
	}
	if apiHits.Load() != 1 {
		t.Fatalf("downloadUpdate 未复用 checkUpdate 快照，API 请求次数=%d (期望 1)", apiHits.Load())
	}

	d := waitPhase(t)
	if d["phase"] != "ready" {
		t.Fatalf("下完了却不是 ready:%v", d)
	}
	if pct := int(d["percent"].(float64)); pct != 100 {
		t.Fatalf("percent 应为 100，实得 %d", pct)
	}
	f, _ := d["file"].(string)
	if filepath.Dir(f) != paths.UpdateDir() {
		t.Fatalf("更新包未落入独立 UpdateDir: got %q, want dir %q", f, paths.UpdateDir())
	}
	if filepath.Base(f) != "LinPlayer-Windows-Native-v99.0.0.zip" {
		t.Fatalf("落盘名字不对: %q", filepath.Base(f))
	}
	// .sha256 标记必须存在
	if _, err := os.Stat(f + ".sha256"); err != nil {
		t.Fatalf("缺少校验标记文件: %v", err)
	}
	// 不得残留 .part
	if _, err := os.Stat(f + ".part"); !os.IsNotExist(err) {
		t.Fatal("临时 .part 未清理")
	}
}

func TestDownloadUpdate强制SHA256拦截缺失与篡改与坏缓存(t *testing.T) {
	resetUpdateTestState(t)

	// 1) 缺少 SHA256SUMS.txt 阻断下载
	paths.SetRoot(t.TempDir())
	upd = &updState{phase: "idle"}
	payload := bytes.Repeat([]byte("A"), 1024)
	srvNoSum := fakeReleaseWithChecksum(t, payload, int64(len(payload)), false, "", nil)
	githubAPI = srvNoSum.URL
	if r := call(t, 9101, "system.downloadUpdate", nil); r.OK {
		t.Fatal("缺少 SHA256SUMS.txt 应当阻断下载")
	}

	// 2) 篡改 1 字节 -> checksum_mismatch 且删除 .part
	InvalidateUpdateCache()
	paths.SetRoot(t.TempDir())
	upd = &updState{phase: "idle"}
	badSum := fmt.Sprintf("%s  ./LinPlayer-Windows-Native-v99.0.0.zip\n", strings.Repeat("0", 64))
	srvBad := fakeReleaseWithChecksum(t, payload, int64(len(payload)), true, badSum, nil)
	githubAPI = srvBad.URL
	if r := call(t, 9102, "system.downloadUpdate", nil); !r.OK {
		t.Fatalf("开下载失败: %s", r.Msg)
	}
	d := waitPhase(t)
	if d["phase"] != "failed" || d["error_code"] != "checksum_mismatch" {
		t.Fatalf("篡改包应返回 failed/checksum_mismatch，实得 %v", d)
	}
	partPath := filepath.Join(paths.UpdateDir(), "LinPlayer-Windows-Native-v99.0.0.zip.part")
	if _, err := os.Stat(partPath); !os.IsNotExist(err) {
		t.Fatal("校验失败后未删除 .part 临时文件")
	}

	// 3) 磁盘已有同名同大小但 hash 错的缓存包 -> 必须重下并最终变成正确内容
	InvalidateUpdateCache()
	paths.SetRoot(t.TempDir())
	if err := os.MkdirAll(paths.UpdateDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	dst := filepath.Join(paths.UpdateDir(), "LinPlayer-Windows-Native-v99.0.0.zip")
	corrupt := bytes.Repeat([]byte("X"), len(payload))
	if err := os.WriteFile(dst, corrupt, 0o644); err != nil {
		t.Fatal(err)
	}
	upd = &updState{phase: "idle"}
	srvOK := fakeReleaseWithChecksum(t, payload, int64(len(payload)), true, "", nil)
	githubAPI = srvOK.URL
	if r := call(t, 9103, "system.downloadUpdate", nil); !r.OK {
		t.Fatalf("开下载失败: %s", r.Msg)
	}
	d = waitPhase(t)
	if d["phase"] != "ready" {
		t.Fatalf("坏缓存重下后应 ready，实得 %v", d)
	}
	gotBytes, err := os.ReadFile(dst)
	if err != nil || !bytes.Equal(gotBytes, payload) {
		t.Fatal("未替换掉大小相同但 hash 错误的坏缓存包")
	}
}

func TestDownloadUpdate下不全就得判失败(t *testing.T) {
	resetUpdateTestState(t)
	paths.SetRoot(t.TempDir())
	upd = &updState{phase: "idle"}
	srv := fakeReleaseWithChecksum(t, []byte("只有这么点"), 999999, true, "", nil)
	githubAPI = srv.URL

	if r := call(t, 9003, "system.downloadUpdate", nil); !r.OK {
		t.Fatalf("开下载失败: %s", r.Msg)
	}
	d := waitPhase(t)
	if d["phase"] != "failed" {
		t.Fatalf("只下到一小半却报 %v", d["phase"])
	}
	if r := call(t, 9004, "system.installUpdate", nil); r.OK {
		t.Fatal("没下好也让装了")
	}
}

func TestFetchAsset_Range断点续传206与200重写与416与磁盘不足(t *testing.T) {
	resetUpdateTestState(t)
	payload := []byte("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz")
	winName := "LinPlayer-Windows-Native-v99.0.0.zip"
	sumText := fmt.Sprintf("%s  ./%s\n", sha256Hex(payload), winName)

	// 1) 206 Partial Content：只发剩余字节
	paths.SetRoot(t.TempDir())
	if err := os.MkdirAll(paths.UpdateDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	part := filepath.Join(paths.UpdateDir(), winName+".part")
	if err := os.WriteFile(part, payload[:10], 0o644); err != nil {
		t.Fatal(err)
	}
	var gotRange atomic.Value
	var srv206 *httptest.Server
	srv206 = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/sum" {
			_, _ = w.Write([]byte(sumText))
			return
		}
		rng := r.Header.Get("Range")
		gotRange.Store(rng)
		if rng == "bytes=10-" {
			w.Header().Set("Content-Range", fmt.Sprintf("bytes 10-%d/%d", len(payload)-1, len(payload)))
			w.WriteHeader(http.StatusPartialContent)
			_, _ = w.Write(payload[10:])
			return
		}
		_, _ = w.Write(payload)
	}))
	defer srv206.Close()

	info := &UpdateInfo{
		Tag: "v99.0.0", AssetName: winName, AssetURL: srv206.URL + "/asset",
		AssetSize: int64(len(payload)), ChecksumURL: srv206.URL + "/sum",
	}
	dst, err := fetchAsset(context.Background(), info, func(int64) {})
	if err != nil {
		t.Fatalf("206 续传失败: %v", err)
	}
	if rng, _ := gotRange.Load().(string); rng != "bytes=10-" {
		t.Fatalf("未发送正确 Range 头，实得 %q", rng)
	}
	if got, _ := os.ReadFile(dst); !bytes.Equal(got, payload) {
		t.Fatalf("206 续传后内容不匹配: got %q", got)
	}

	// 2) 服务器回 200 OK：从 0 重写，不拼接到旧 .part 后
	paths.SetRoot(t.TempDir())
	if err := os.MkdirAll(paths.UpdateDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	part2 := filepath.Join(paths.UpdateDir(), winName+".part")
	if err := os.WriteFile(part2, []byte("STALE_PREFIX"), 0o644); err != nil {
		t.Fatal(err)
	}
	srv200 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/sum" {
			_, _ = w.Write([]byte(sumText))
			return
		}
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(payload)
	}))
	defer srv200.Close()
	info.AssetURL = srv200.URL + "/asset"
	info.ChecksumURL = srv200.URL + "/sum"
	dst2, err := fetchAsset(context.Background(), info, func(int64) {})
	if err != nil {
		t.Fatalf("200 重写失败: %v", err)
	}
	if got, _ := os.ReadFile(dst2); !bytes.Equal(got, payload) {
		t.Fatalf("200 回退重写内容错误（可能错误拼接了 .part）: got %q", got)
	}

	// 3) 416 Range Not Satisfiable：删除 .part 并重试一次从 0 下载
	paths.SetRoot(t.TempDir())
	if err := os.MkdirAll(paths.UpdateDir(), 0o755); err != nil {
		t.Fatal(err)
	}
	part3 := filepath.Join(paths.UpdateDir(), winName+".part")
	if err := os.WriteFile(part3, payload[:20], 0o644); err != nil {
		t.Fatal(err)
	}
	srv416 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/sum" {
			_, _ = w.Write([]byte(sumText))
			return
		}
		if r.Header.Get("Range") != "" {
			w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
			return
		}
		_, _ = w.Write(payload)
	}))
	defer srv416.Close()
	info.AssetURL = srv416.URL + "/asset"
	info.ChecksumURL = srv416.URL + "/sum"
	dst3, err := fetchAsset(context.Background(), info, func(int64) {})
	if err != nil {
		t.Fatalf("416 重试失败: %v", err)
	}
	if got, _ := os.ReadFile(dst3); !bytes.Equal(got, payload) {
		t.Fatalf("416 重试后内容不匹配")
	}

	// 4) 磁盘空间不足 -> disk_full
	oldDisk := diskFreeBytesFunc
	diskFreeBytesFunc = func(string) (uint64, error) { return 1024, nil }
	defer func() { diskFreeBytesFunc = oldDisk }()
	paths.SetRoot(t.TempDir())
	_, err = fetchAsset(context.Background(), info, func(int64) {})
	if err == nil || updateErrCode(err) != "disk_full" {
		t.Fatalf("磁盘空间不足应返回 disk_full，实得 %v", err)
	}
}

func TestDownloadUpdate_Generation防止旧任务污染新状态(t *testing.T) {
	resetUpdateTestState(t)
	paths.SetRoot(t.TempDir())
	upd = &updState{phase: "idle"}

	releaseFirst := make(chan struct{})
	payload1 := bytes.Repeat([]byte("1"), 200)
	payload2 := bytes.Repeat([]byte("2"), 200)
	winName := "LinPlayer-Windows-Native-v99.0.0.zip"
	var base string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/slow":
			<-releaseFirst
			_, _ = w.Write(payload1)
		case "/fast":
			_, _ = w.Write(payload2)
		case "/sum1":
			_, _ = w.Write([]byte(fmt.Sprintf("%s  ./%s\n", sha256Hex(payload1), winName)))
		case "/sum2":
			_, _ = w.Write([]byte(fmt.Sprintf("%s  ./%s\n", sha256Hex(payload2), winName)))
		}
	}))
	defer srv.Close()
	base = srv.URL

	g1 := upd.start(&UpdateInfo{
		Tag: "v1.0.0-slow", AssetName: winName, AssetURL: base + "/slow",
		AssetSize: int64(len(payload1)), ChecksumURL: base + "/sum1",
	})
	// 立刻取消并开启新任务
	call(t, 9201, "system.cancelUpdate", nil)
	g2 := upd.start(&UpdateInfo{
		Tag: "v2.0.0-fast", AssetName: winName, AssetURL: base + "/fast",
		AssetSize: int64(len(payload2)), ChecksumURL: base + "/sum2",
	})
	if g2 <= g1 {
		t.Fatalf("代数必须递增: g1=%d g2=%d", g1, g2)
	}

	d := waitPhase(t)
	if d["phase"] != "ready" || d["tag"] != "v2.0.0-fast" {
		t.Fatalf("新任务状态不对: %v", d)
	}
	// 现在放行旧任务，等待它退出后确认新任务状态未被污染
	close(releaseFirst)
	time.Sleep(150 * time.Millisecond)
	snap := upd.snap()
	if snap.Phase != "ready" || snap.Tag != "v2.0.0-fast" || snap.Generation != g2 {
		t.Fatalf("旧 goroutine 污染了新任务状态: %+v", snap)
	}
}

func TestCleanupUpdateDir与旧包清理(t *testing.T) {
	paths.SetRoot(t.TempDir())
	legacy := filepath.Join(paths.CacheDir(), "update")
	if err := os.MkdirAll(legacy, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(legacy, "old.zip"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	staged := filepath.Join(paths.UpdateDir(), "staged")
	if err := os.MkdirAll(staged, 0o755); err != nil {
		t.Fatal(err)
	}
	CleanupUpdateDir()
	if _, err := os.Stat(legacy); !os.IsNotExist(err) {
		t.Fatal("旧目录 cache/update 未被清理")
	}
	if _, err := os.Stat(staged); !os.IsNotExist(err) {
		t.Fatal("无失败标记时遗留 staged/ 未被清理")
	}

	// cleanupOldUpdateFiles：删除旧包，保留当前资产与 last-update-error.json
	oldZip := filepath.Join(paths.UpdateDir(), "LinPlayer-Windows-Native-v1.0.0.zip")
	curZip := filepath.Join(paths.UpdateDir(), "LinPlayer-Windows-Native-v2.0.0.zip")
	errFile := filepath.Join(paths.UpdateDir(), "last-update-error.json")
	for _, p := range []string{oldZip, curZip, errFile} {
		_ = os.WriteFile(p, []byte("x"), 0o644)
	}
	cleanupOldUpdateFiles("LinPlayer-Windows-Native-v2.0.0.zip")
	if _, err := os.Stat(oldZip); !os.IsNotExist(err) {
		t.Fatal("旧安装包未被清理")
	}
	for _, keep := range []string{curZip, errFile} {
		if _, err := os.Stat(keep); err != nil {
			t.Fatalf("误删了 %s", keep)
		}
	}
}

func Test覆盖脚本真跑一遍就地换文件(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("覆盖脚本是 PowerShell,只在 Windows 上跑得起来")
	}
	base := t.TempDir()
	dir := filepath.Join(base, "程序", "LinPlayer")
	staged := filepath.Join(dir, "userdata", "update", "staged", "LinPlayer")
	backup := filepath.Join(dir, "userdata", "update", "backup")
	errFile := filepath.Join(dir, "userdata", "update", "last-update-error.json")
	write := func(p, s string) {
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte(s), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	exe := filepath.Join(dir, "LinPlayer.exe")
	write(exe, "旧")
	write(filepath.Join(dir, "Theme", "x.axaml"), "旧")
	write(filepath.Join(dir, "userdata", "accounts.json"), "我的账号")
	write(filepath.Join(staged, "LinPlayer.exe"), "新")
	write(filepath.Join(staged, "Theme", "x.axaml"), "新")
	write(filepath.Join(staged, "lpcore.dll"), "新")

	dead := exec.Command("cmd", "/c", "exit")
	if err := dead.Run(); err != nil {
		t.Fatal(err)
	}
	log := filepath.Join(dir, "userdata", "logs", "update.log")
	_, body := applyScript("windows", applyPlan{
		Pid: dead.Process.Pid, Staged: staged, Dir: dir, Exe: exe,
		Log: log, Backup: backup, ErrorFile: errFile, TargetTag: "v2.0.0-build105", WaitSec: 5,
	})
	script, err := writeScript(filepath.Join(dir, "userdata", "update"), "apply-update.ps1", body)
	if err != nil {
		t.Fatal(err)
	}
	out, err := exec.Command("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
		"-File", script).CombinedOutput()
	if err != nil {
		t.Fatalf("脚本没跑完: %v\n%s", err, out)
	}

	read := func(p string) string {
		b, err := os.ReadFile(p)
		if err != nil {
			t.Fatalf("读不到 %s: %v", p, err)
		}
		return string(b)
	}
	if got := read(exe); got != "新" {
		t.Fatalf("exe 原地没换成新的: %q", got)
	}
	if _, err := os.Stat(filepath.Join(dir, "LinPlayer")); err == nil {
		t.Fatal("安装目录里多出了一层 LinPlayer/")
	}
	if got := read(filepath.Join(dir, "Theme", "x.axaml")); got != "新" {
		t.Fatalf("子目录里的文件没换: %q", got)
	}
	if _, err := os.Stat(filepath.Join(dir, "lpcore.dll")); err != nil {
		t.Fatalf("新增的文件没带过来: %v", err)
	}
	if got := read(filepath.Join(dir, "userdata", "accounts.json")); got != "我的账号" {
		t.Fatalf("用户数据被动了: %q", got)
	}
	if _, err := os.Stat(staged); err == nil {
		t.Fatal("暂存目录没清掉")
	}
	if _, err := os.Stat(backup); err == nil {
		t.Fatal("成功后 backup 目录没清掉")
	}
}

func Test覆盖脚本_PID未退出不覆盖并保留staged(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("只在 Windows 上执行 PowerShell 实跑测试")
	}
	base := t.TempDir()
	dir := filepath.Join(base, "LinPlayer")
	staged := filepath.Join(dir, "userdata", "update", "staged", "LinPlayer")
	backup := filepath.Join(dir, "userdata", "update", "backup")
	errFile := filepath.Join(dir, "userdata", "update", "last-update-error.json")
	write := func(p, s string) {
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte(s), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	exe := filepath.Join(dir, "LinPlayer.exe")
	write(exe, "旧版本")
	write(filepath.Join(staged, "LinPlayer.exe"), "新版本")

	// 起一个持续存活的进程（测试结束时杀掉）
	sleeper := exec.Command("powershell", "-NoProfile", "-Command", "Start-Sleep -Seconds 30")
	if err := sleeper.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		_ = sleeper.Process.Kill()
		_ = sleeper.Wait()
	}()

	_, body := applyScript("windows", applyPlan{
		Pid: sleeper.Process.Pid, Staged: staged, Dir: dir, Exe: exe,
		Log: filepath.Join(dir, "userdata", "logs", "update.log"),
		Backup: backup, ErrorFile: errFile, TargetTag: "v2.0.0-build106", WaitSec: 1,
	})
	script, err := writeScript(filepath.Join(dir, "userdata", "update"), "apply-update.ps1", body)
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script)
	if err := cmd.Run(); err == nil {
		t.Fatal("PID 未退出时脚本应退出非零")
	}
	got, _ := os.ReadFile(exe)
	if string(got) != "旧版本" {
		t.Fatalf("PID 未退出却覆盖了 exe: %q", string(got))
	}
	if _, err := os.Stat(staged); err != nil {
		t.Fatal("PID 未退出中止后必须保留 staged/")
	}
	if _, err := os.Stat(errFile); err != nil {
		t.Fatal("PID 未退出中止后必须写入 last-update-error.json")
	}
}

func Test覆盖脚本_覆盖失败触发回滚并写错误标记并保留staged(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("只在 Windows 上执行 PowerShell 实跑测试")
	}
	base := t.TempDir()
	dir := filepath.Join(base, "LinPlayer")
	staged := filepath.Join(dir, "userdata", "update", "staged", "LinPlayer")
	backup := filepath.Join(dir, "userdata", "update", "backup")
	errFile := filepath.Join(dir, "userdata", "update", "last-update-error.json")
	write := func(p, s string) {
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte(s), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	exe := filepath.Join(dir, "LinPlayer.exe")
	write(exe, "旧版本")
	write(filepath.Join(dir, "lpcore.dll"), "旧dll")
	write(filepath.Join(staged, "LinPlayer.exe"), "新版本")
	// 制造 robocopy 失败：用“同名目录 vs 文件”冲突让 robocopy 报 >=8（且 staged 仍保留存在！）
	if err := os.MkdirAll(filepath.Join(dir, "conflict_item"), 0o755); err != nil {
		t.Fatal(err)
	}
	write(filepath.Join(dir, "conflict_item", "keep.txt"), "keep")
	// robocopy 对指向一个不存在源目录返回 16 (>=8)；或者直接在测试脚本里把 robocopy 目标锁住
	dead := exec.Command("cmd", "/c", "exit")
	if err := dead.Run(); err != nil {
		t.Fatal(err)
	}
	// 用不存在的子路径触发 robocopy 返回 16，同时在父 staged 放入标记验证“不删除 staged”
	missingSrc := filepath.Join(staged, "nonexistent_sub")
	_, body := applyScript("windows", applyPlan{
		Pid: dead.Process.Pid, Staged: missingSrc, Dir: dir, Exe: exe,
		Log: filepath.Join(dir, "userdata", "logs", "update.log"),
		Backup: backup, ErrorFile: errFile, TargetTag: "v2.0.0-build107", WaitSec: 2,
	})
	script, err := writeScript(filepath.Join(dir, "userdata", "update"), "apply-update.ps1", body)
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script)
	if err := cmd.Run(); err == nil {
		t.Fatal("robocopy 失败时脚本应返回非零: pid=" + strconv.Itoa(dead.Process.Pid))
	}
	// 旧版核心文件必须通过 backup 完好无损
	if got, _ := os.ReadFile(exe); string(got) != "旧版本" {
		t.Fatalf("回滚后 exe 异常: %q", string(got))
	}
	if got, _ := os.ReadFile(filepath.Join(dir, "lpcore.dll")); string(got) != "旧dll" {
		t.Fatalf("回滚后 lpcore.dll 异常: %q", string(got))
	}
	// 失败后必须保留 staged/
	if _, err := os.Stat(staged); err != nil {
		t.Fatal("覆盖失败后必须保留 staged/")
	}
	// 写入的 last-update-error.json 必须能被 ReadLastUpdateError 解析
	rawErr, err := os.ReadFile(errFile)
	if err != nil {
		t.Fatalf("覆盖失败后必须写 last-update-error.json: %v", err)
	}
	var rec lastUpdateErrorRecord
	if err := json.Unmarshal(rawErr, &rec); err != nil {
		t.Fatalf("last-update-error.json 格式非法: %v (%s)", err, string(rawErr))
	}
	if rec.Stage != "robocopy" || rec.TargetTag != "v2.0.0-build107" || !rec.RolledBack {
		t.Fatalf("错误记录内容不符合预期: %+v", rec)
	}
	// 验证 ReadLastUpdateError() 可读出摘要
	paths.SetRoot(filepath.Join(dir, "userdata"))
	if summary := ReadLastUpdateError(); !strings.Contains(summary, "v2.0.0-build107") {
		t.Fatalf("ReadLastUpdateError 摘要缺目标版本: %q", summary)
	}
}
