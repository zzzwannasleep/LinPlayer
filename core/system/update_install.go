package system

//
// 应用内一条龙更新:下载（断点续传 + 代理 fallback + 空间预检）→ 强制 SHA256SUMS.txt 校验
// → 安全解包就位 → 严格等本进程退出 → 备份核心文件 → /XD userdata 覆盖（失败自动回滚）→ 重启。
//
// ☠ 覆盖**只加不删**且显式 `/XD userdata`。绿色包的全部用户数据就在 exe 同级的 userdata/ 里。
// ☠ 下载地址**不收 UI 传进来的 URL**:要装的东西只能由核心层自己从发布快照/接口解析。

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/paths"
)

// updateDir 独立于 cache/ 的更新专用目录，清理缓存绝不碰它。
func updateDir() string { return paths.UpdateDir() }

func lastUpdateErrorFile() string {
	return filepath.Join(updateDir(), "last-update-error.json")
}

func installDir() (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "", err
	}
	return filepath.Dir(exe), nil
}

// CanSelfUpdate 安装目录写得进去吗。
func CanSelfUpdate() bool {
	if runtime.GOOS == "android" {
		return false // 安卓交给系统装包器,不走覆盖这条路
	}
	dir, err := installDir()
	if err != nil {
		return false
	}
	p := filepath.Join(dir, ".lp-write-probe")
	f, err := os.OpenFile(p, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		return false
	}
	_ = f.Close()
	_ = os.Remove(p)
	return true
}

// ---------------------------------------------------------------- 失败诊断与残留清理

type lastUpdateErrorRecord struct {
	Timestamp  string `json:"timestamp"`
	TargetTag  string `json:"target_tag"`
	Stage      string `json:"stage"`
	ExitCode   int    `json:"exit_code"`
	RolledBack bool   `json:"rolled_back"`
	Message    string `json:"message"`
	LogPath    string `json:"log_path"`
}

// ReadLastUpdateError 读取上次桌面覆盖脚本失败诊断摘要，无失败记录返回空串。
func ReadLastUpdateError() string {
	b, err := os.ReadFile(lastUpdateErrorFile())
	if err != nil || len(b) == 0 {
		return ""
	}
	// 容错剥离可能存在的 UTF-8 BOM
	b = bytes.TrimPrefix(b, []byte{0xEF, 0xBB, 0xBF})
	var rec lastUpdateErrorRecord
	if err := json.Unmarshal(b, &rec); err != nil {
		return strings.TrimSpace(string(b))
	}
	msg := strings.TrimSpace(rec.Message)
	if msg == "" {
		msg = "上次应用更新失败"
	}
	var parts []string
	parts = append(parts, msg)
	if rec.TargetTag != "" {
		parts = append(parts, "目标版本 "+rec.TargetTag)
	}
	if rec.RolledBack {
		parts = append(parts, "已自动回滚到旧版本")
	}
	if rec.LogPath != "" {
		parts = append(parts, "日志: "+rec.LogPath)
	}
	return strings.Join(parts, "；")
}

// ClearLastUpdateError 清除上次失败诊断标记文件。
func ClearLastUpdateError() {
	_ = os.Remove(lastUpdateErrorFile())
}

// CleanupUpdateDir 后台清理遗留的 cache/update 旧目录，并在无失败标记时清理已完成更新的暂存/脚本残留。
func CleanupUpdateDir() {
	legacy := filepath.Join(paths.CacheDir(), "update")
	if legacy != updateDir() {
		_ = os.RemoveAll(legacy)
	}
	if ReadLastUpdateError() != "" {
		return
	}
	dir := updateDir()
	for _, sub := range []string{"staged", "backup", "apply-update.ps1", "apply-update.sh"} {
		_ = os.RemoveAll(filepath.Join(dir, sub))
	}
}

func cleanupOldUpdateFiles(keepAssetName string) {
	dir := updateDir()
	ents, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	keepBase := filepath.Base(keepAssetName)
	keepPrefixes := map[string]bool{
		keepBase:               true,
		keepBase + ".part":     true,
		keepBase + ".part.meta": true,
		keepBase + ".sha256":   true,
	}
	for _, e := range ents {
		if e.IsDir() {
			continue
		}
		name := e.Name()
		if keepPrefixes[name] || name == "last-update-error.json" {
			continue
		}
		lower := strings.ToLower(name)
		if strings.HasSuffix(lower, ".apk") ||
			strings.HasSuffix(lower, ".zip") ||
			strings.HasSuffix(lower, ".tar.gz") ||
			strings.HasSuffix(lower, ".part") ||
			strings.HasSuffix(lower, ".part.meta") ||
			strings.HasSuffix(lower, ".sha256") {
			_ = os.Remove(filepath.Join(dir, name))
		}
	}
}

// ---------------------------------------------------------------- SHA256SUMS 校验

type shaMarker struct {
	SHA256    string `json:"sha256"`
	Tag       string `json:"tag"`
	AssetName string `json:"asset_name"`
}

func writeSHAMarker(dst, sum, tag, assetName string) error {
	b, err := json.Marshal(shaMarker{
		SHA256:    strings.ToLower(strings.TrimSpace(sum)),
		Tag:       tag,
		AssetName: assetName,
	})
	if err != nil {
		return err
	}
	return os.WriteFile(dst+".sha256", b, 0o644)
}

func verifySHAMarker(dst, wantTag, wantSHA string) bool {
	b, err := os.ReadFile(dst + ".sha256")
	if err != nil {
		return false
	}
	var m shaMarker
	if err := json.Unmarshal(b, &m); err != nil {
		return false
	}
	if !isHex64(m.SHA256) {
		return false
	}
	if wantTag != "" && m.Tag != wantTag {
		return false
	}
	if wantSHA != "" && !strings.EqualFold(m.SHA256, wantSHA) {
		return false
	}
	got, err := fileSHA256(dst)
	if err != nil {
		return false
	}
	return strings.EqualFold(got, m.SHA256)
}

func isHex64(s string) bool {
	if len(s) != 64 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
			return false
		}
	}
	return true
}

// parseSHA256Sums 解析标准 sha256sum 输出（支持 `<hex>  <name>`、`<hex> *<name>`、`<hex>  ./<name>`）。
func parseSHA256Sums(content, assetName string) (string, error) {
	want := path.Base(strings.ReplaceAll(strings.TrimSpace(assetName), "\\", "/"))
	if want == "" || want == "." {
		return "", newUpdateErr("checksum_missing", "校验失败：资产文件名为空")
	}
	found := ""
	lines := strings.Split(strings.ReplaceAll(content, "\r\n", "\n"), "\n")
	for _, raw := range lines {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		sum := strings.ToLower(fields[0])
		if !isHex64(sum) {
			continue
		}
		// 兼容文件名里可能含空格：取 sum 之后剩余整段
		rest := strings.TrimSpace(line[len(fields[0]):])
		rest = strings.TrimPrefix(rest, "*")
		rest = strings.TrimSpace(rest)
		rest = strings.ReplaceAll(rest, "\\", "/")
		rest = strings.TrimPrefix(rest, "./")
		base := path.Base(rest)
		if base == want {
			if found != "" && found != sum {
				return "", newUpdateErr("checksum_missing", "SHA256SUMS.txt 中存在冲突的 %s 摘要", want)
			}
			found = sum
		}
	}
	if found == "" {
		return "", newUpdateErr("checksum_missing", "SHA256SUMS.txt 中未找到 %s 的校验摘要", want)
	}
	return found, nil
}

// fetchChecksum 获取并解析 SHA256SUMS.txt。若 avoidProxy 非空，优先尝试不同源的候选以防同代理投毒。
func fetchChecksum(ctx context.Context, info *UpdateInfo, avoidProxy string) (string, error) {
	if info.ChecksumURL == "" {
		return "", newUpdateErr("checksum_missing", "该版本缺少 SHA256SUMS.txt 校验文件，已阻止下载，请前往发布页核对")
	}
	cands := proxyCandidates(info.ChecksumURL, config.Current().PrefsOf().UpdateProxy)
	if avoidProxy != "" && len(cands) > 1 {
		reordered := make([]string, 0, len(cands))
		var deferred []string
		for _, c := range cands {
			if c == avoidProxy {
				deferred = append(deferred, c)
			} else {
				reordered = append(reordered, c)
			}
		}
		cands = append(reordered, deferred...)
	}

	var (
		lastErr    error
		lastStatus int
	)
	for i, cand := range cands {
		if ctx.Err() != nil {
			return "", wrapUpdateErr("cancelled", ctx.Err(), "已取消下载")
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, applyProxy(cand, info.ChecksumURL), nil)
		if err != nil {
			lastErr = err
			continue
		}
		resp, err := doWithHeaderTimeout(ctx, req, checksumHeaderTimout)
		if err != nil {
			if ctx.Err() != nil {
				return "", wrapUpdateErr("cancelled", ctx.Err(), "已取消下载")
			}
			lastErr = err
			lastStatus = 0
			if i+1 < len(cands) {
				continue
			}
			break
		}
		body, readErr := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
		_ = resp.Body.Close()
		code := resp.StatusCode
		if readErr != nil {
			lastErr = readErr
			lastStatus = code
			if i+1 < len(cands) {
				continue
			}
			break
		}
		if code >= 200 && code < 300 {
			return parseSHA256Sums(string(body), info.AssetName)
		}
		lastStatus = code
		lastErr = nil
		if shouldFallbackProxy(cand, code, nil) && i+1 < len(cands) {
			continue
		}
		break
	}
	if lastStatus > 0 {
		code := "checksum_missing"
		if lastStatus == http.StatusForbidden || lastStatus == http.StatusTooManyRequests {
			code = "rate_limit"
		}
		return "", newUpdateErr(code, "获取 SHA256SUMS.txt 失败: 服务器返回 %d", lastStatus)
	}
	return "", wrapUpdateErr("network", lastErr, "获取 SHA256SUMS.txt 失败: %v", lastErr)
}

func fileSHA256(p string) (string, error) {
	f, err := os.Open(p)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// ---------------------------------------------------------------- 下载状态机

// diskFreeBytesFunc 可在测试中替换以模拟磁盘空间不足。
var diskFreeBytesFunc = diskFreeBytes

type updState struct {
	mu          sync.Mutex
	phase       string // idle | downloading | verifying | staging | ready | failed | restarting
	tag         string
	name        string
	file        string
	errMsg      string
	errCode     string
	got         int64
	total       int64
	gen         uint64
	proxyUsed   string
	verifiedTag string
	verifiedSHA string
	cancel      context.CancelFunc
}

var upd = &updState{phase: "idle"}

// UpdateProgress 下载进度。做成 struct 不是 map:字段名是**跨语言契约**。
type UpdateProgress struct {
	Phase      string `json:"phase"`
	Tag        string `json:"tag"`
	AssetName  string `json:"asset_name"`
	File       string `json:"file"`
	Error      string `json:"error"`
	ErrorCode  string `json:"error_code,omitempty"`
	Downloaded int64  `json:"downloaded"`
	Total      int64  `json:"total"`
	Percent    int    `json:"percent"`
	Generation uint64 `json:"generation"`
	ProxyUsed  string `json:"proxy_used,omitempty"`
}

func calcPercent(got, total int64) int {
	if total <= 0 {
		return -1
	}
	if got <= 0 {
		return 0
	}
	if got >= total {
		return 100
	}
	return int(got * 100 / total)
}

func (s *updState) snap() UpdateProgress {
	s.mu.Lock()
	defer s.mu.Unlock()
	return UpdateProgress{
		Phase:      s.phase,
		Tag:        s.tag,
		AssetName:  s.name,
		File:       s.file,
		Error:      s.errMsg,
		ErrorCode:  s.errCode,
		Downloaded: s.got,
		Total:      s.total,
		Percent:    calcPercent(s.got, s.total),
		Generation: s.gen,
		ProxyUsed:  s.proxyUsed,
	}
}

func (s *updState) setProgress(myGen uint64, n int64) {
	s.mu.Lock()
	if s.gen == myGen {
		s.got = n
	}
	s.mu.Unlock()
}

func (s *updState) setTotal(myGen uint64, total int64) {
	if total <= 0 {
		return
	}
	s.mu.Lock()
	if s.gen == myGen {
		s.total = total
	}
	s.mu.Unlock()
}

func (s *updState) setPhase(myGen uint64, phase string) {
	s.mu.Lock()
	if s.gen == myGen {
		s.phase = phase
	}
	s.mu.Unlock()
}

func (s *updState) setProxyUsed(myGen uint64, p string) {
	s.mu.Lock()
	if s.gen == myGen {
		s.proxyUsed = p
	}
	s.mu.Unlock()
}

// start 开下载。同 tag 且正在进行中则幂等返回；否则递增代数启动新任务。
func (s *updState) start(info *UpdateInfo) uint64 {
	s.mu.Lock()
	if (s.phase == "downloading" || s.phase == "verifying" || s.phase == "staging") && s.tag == info.Tag {
		g := s.gen
		s.mu.Unlock()
		return g
	}
	if s.cancel != nil {
		s.cancel()
	}
	ctx, cancel := context.WithCancel(context.Background())
	s.gen++
	myGen := s.gen
	s.phase = "downloading"
	s.tag = info.Tag
	s.name = info.AssetName
	s.file = ""
	s.errMsg = ""
	s.errCode = ""
	s.got = 0
	s.total = info.AssetSize
	s.proxyUsed = ""
	s.verifiedTag = ""
	s.verifiedSHA = ""
	s.cancel = cancel
	s.mu.Unlock()

	go func() {
		f, sha, usedProxy, err := fetchAssetWithCallbacks(ctx, info, fetchCallbacks{
			onProgress: func(n int64) { s.setProgress(myGen, n) },
			onTotal:    func(t int64) { s.setTotal(myGen, t) },
			onPhase:    func(ph string) { s.setPhase(myGen, ph) },
			onProxy:    func(p string) { s.setProxyUsed(myGen, p) },
		})
		s.mu.Lock()
		defer s.mu.Unlock()
		// ★★ generation 守卫：取消或启动了新任务后，旧 goroutine 绝不覆盖当前状态！
		if s.gen != myGen {
			return
		}
		s.cancel = nil
		if err != nil {
			s.phase = "failed"
			s.errMsg = err.Error()
			s.errCode = updateErrCode(err)
			return
		}
		s.phase = "ready"
		s.file = f
		s.proxyUsed = usedProxy
		s.verifiedTag = info.Tag
		s.verifiedSHA = sha
		if s.total > 0 {
			s.got = s.total
		}
	}()
	return myGen
}

// ---------------------------------------------------------------- 下载与断点续传

type fetchCallbacks struct {
	onProgress func(int64)
	onTotal    func(int64)
	onPhase    func(string)
	onProxy    func(string)
}

type partMeta struct {
	URL          string `json:"url"`
	ETag         string `json:"etag,omitempty"`
	LastModified string `json:"last_modified,omitempty"`
}

func readPartMeta(partPath, wantURL string) partMeta {
	b, err := os.ReadFile(partPath + ".meta")
	if err != nil {
		return partMeta{}
	}
	var m partMeta
	if err := json.Unmarshal(b, &m); err != nil {
		return partMeta{}
	}
	if m.URL != wantURL {
		return partMeta{}
	}
	return m
}

func writePartMeta(partPath string, m partMeta) {
	if b, err := json.Marshal(m); err == nil {
		_ = os.WriteFile(partPath+".meta", b, 0o644)
	}
}

// countWriter 节流上报进度（>=100ms 或 >=64KB）。
type countWriter struct {
	n      int64
	lastN  int64
	lastAt time.Time
	on     func(int64)
}

func (w *countWriter) Write(p []byte) (int, error) {
	w.n += int64(len(p))
	if w.on != nil {
		now := time.Now()
		if w.n-w.lastN >= 64<<10 || now.Sub(w.lastAt) >= 100*time.Millisecond {
			w.lastN = w.n
			w.lastAt = now
			w.on(w.n)
		}
	}
	return len(p), nil
}

func (w *countWriter) Flush() {
	if w.on != nil {
		w.on(w.n)
	}
}

// parseContentRange 解析 `bytes <start>-<end>/<total|*>`.
func parseContentRange(hdr string) (start, end, total int64, ok bool) {
	s := strings.TrimSpace(hdr)
	if !strings.HasPrefix(strings.ToLower(s), "bytes ") {
		return 0, 0, 0, false
	}
	s = strings.TrimSpace(s[6:])
	slash := strings.IndexByte(s, '/')
	if slash < 0 {
		return 0, 0, 0, false
	}
	rangePart := strings.TrimSpace(s[:slash])
	totalPart := strings.TrimSpace(s[slash+1:])
	dash := strings.IndexByte(rangePart, '-')
	if dash < 0 {
		return 0, 0, 0, false
	}
	var err error
	start, err = strconv.ParseInt(rangePart[:dash], 10, 64)
	if err != nil {
		return 0, 0, 0, false
	}
	end, err = strconv.ParseInt(rangePart[dash+1:], 10, 64)
	if err != nil {
		return 0, 0, 0, false
	}
	if totalPart != "*" {
		total, _ = strconv.ParseInt(totalPart, 10, 64)
	}
	return start, end, total, true
}

func requiredFreeBytes(assetSize, existingPart int64) int64 {
	var base int64
	if runtime.GOOS == "android" {
		base = assetSize * 2
		if base < 128<<20 {
			base = 128 << 20
		}
	} else {
		base = assetSize * 3
		if base < 256<<20 {
			base = 256 << 20
		}
	}
	need := base - existingPart
	if need < 0 {
		return 0
	}
	return need
}

// fetchAsset 兼容旧内部签名（供测试直接调用）。
func fetchAsset(ctx context.Context, info *UpdateInfo, on func(int64)) (string, error) {
	f, _, _, err := fetchAssetWithCallbacks(ctx, info, fetchCallbacks{
		onProgress: on,
	})
	return f, err
}

func fetchAssetWithCallbacks(ctx context.Context, info *UpdateInfo, cb fetchCallbacks) (string, string, string, error) {
	if info.AssetURL == "" {
		return "", "", "", newUpdateErr("network", "这个版本没有适合本平台的安装包")
	}
	if info.ChecksumURL == "" {
		return "", "", "", newUpdateErr("checksum_missing", "该版本缺少 SHA256SUMS.txt 校验文件，已阻止下载，请前往发布页核对")
	}

	dir := updateDir()
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", "", "", err
	}
	baseName := filepath.Base(info.AssetName)
	cleanupOldUpdateFiles(baseName)
	dst := filepath.Join(dir, baseName)
	part := dst + ".part"

	// 先拉取期望 SHA256（缺校验文件立即阻断，不浪费流量）
	expectedSHA, err := fetchChecksum(ctx, info, "")
	if err != nil {
		return "", "", "", err
	}

	// 复用已有缓存包前必须计算并校验 SHA256
	if fi, err := os.Stat(dst); err == nil && info.AssetSize > 0 && fi.Size() == info.AssetSize {
		if cb.onPhase != nil {
			cb.onPhase("verifying")
		}
		gotSHA, hErr := fileSHA256(dst)
		if hErr == nil && strings.EqualFold(gotSHA, expectedSHA) {
			_ = writeSHAMarker(dst, expectedSHA, info.Tag, baseName)
			if cb.onProgress != nil {
				cb.onProgress(fi.Size())
			}
			return dst, expectedSHA, "", nil
		}
		// 大小相同但校验不匹配：删除坏包并重新下载
		_ = os.Remove(dst)
		_ = os.Remove(dst + ".sha256")
	}

	// 检查 .part 断点续传状态
	var offset int64
	if fi, err := os.Stat(part); err == nil {
		offset = fi.Size()
		if info.AssetSize > 0 && offset > info.AssetSize {
			_ = os.Remove(part)
			_ = os.Remove(part + ".meta")
			offset = 0
		}
	}

	usedProxy := ""
	if info.AssetSize == 0 || offset < info.AssetSize {
		// 磁盘空间预检
		need := requiredFreeBytes(info.AssetSize, offset)
		if free, dErr := diskFreeBytesFunc(dir); dErr == nil && need > 0 && free < uint64(need) {
			needMB := (need + (1 << 20) - 1) >> 20
			freeMB := free >> 20
			return "", "", "", newUpdateErr("disk_full",
				"磁盘空间不足：至少需要 %d MB 可用空间，当前剩余 %d MB", needMB, freeMB)
		}

		if cb.onPhase != nil {
			cb.onPhase("downloading")
		}
		if cb.onProgress != nil && offset > 0 {
			cb.onProgress(offset)
		}
		usedProxy, err = downloadToPart(ctx, info, part, offset, cb)
		if err != nil {
			return "", "", "", err
		}
		// 若安装包走了代理且有多候选，尽可能交叉源二次确认 SHA256SUMS.txt
		if usedProxy != "" {
			if crossSHA, cErr := fetchChecksum(ctx, info, usedProxy); cErr == nil && crossSHA != "" {
				if !strings.EqualFold(crossSHA, expectedSHA) {
					_ = os.Remove(part)
					_ = os.Remove(part + ".meta")
					_ = os.Remove(dst + ".sha256")
					return "", "", "", newUpdateErr("checksum_mismatch", "安装包校验失败：不同源返回的校验摘要不一致，已删除临时文件")
				}
			}
		}
	} else {
		if cb.onProgress != nil {
			cb.onProgress(offset)
		}
	}

	// 进入 verifying 阶段：流式计算 .part 的 SHA-256
	if cb.onPhase != nil {
		cb.onPhase("verifying")
	}
	gotSHA, err := fileSHA256(part)
	if err != nil {
		return "", "", "", wrapUpdateErr("checksum_mismatch", err, "计算安装包校验摘要失败: %v", err)
	}
	if !strings.EqualFold(gotSHA, expectedSHA) {
		_ = os.Remove(part)
		_ = os.Remove(part + ".meta")
		_ = os.Remove(dst + ".sha256")
		return "", "", "", newUpdateErr("checksum_mismatch", "安装包校验失败，可能传输损坏或被篡改，已删除临时文件")
	}

	_ = os.Remove(dst)
	if err := os.Rename(part, dst); err != nil {
		return "", "", "", err
	}
	_ = os.Remove(part + ".meta")
	if err := writeSHAMarker(dst, expectedSHA, info.Tag, baseName); err != nil {
		return "", "", "", err
	}
	return dst, expectedSHA, usedProxy, nil
}

func downloadToPart(ctx context.Context, info *UpdateInfo, part string, offset int64, cb fetchCallbacks) (string, error) {
	cands := proxyCandidates(info.AssetURL, config.Current().PrefsOf().UpdateProxy)
	var (
		lastErr    error
		lastStatus int
	)

	for i, cand := range cands {
		target := applyProxy(cand, info.AssetURL)
		usedProxy, status, err := tryDownloadCandidate(ctx, info, target, part, &offset, cb)
		if err == nil {
			if cb.onProxy != nil {
				cb.onProxy(cand)
			}
			_ = usedProxy
			return cand, nil
		}
		if ctx.Err() != nil {
			return "", wrapUpdateErr("cancelled", ctx.Err(), "已取消下载")
		}
		lastErr = err
		lastStatus = status
		// 若是明确的大小不匹配（完整 EOF 但长度不足），不必反复重试同一损坏源；若还有其它代理则尝试切换
		if shouldFallbackProxy(cand, status, err) && i+1 < len(cands) {
			continue
		}
		break
	}
	if lastStatus > 0 && lastErr == nil {
		code := "network"
		if lastStatus == http.StatusForbidden || lastStatus == http.StatusTooManyRequests {
			code = "rate_limit"
		}
		return "", newUpdateErr(code, "下载更新失败: 服务器返回 %d", lastStatus)
	}
	return "", lastErr
}

func tryDownloadCandidate(ctx context.Context, info *UpdateInfo, targetURL, part string, offset *int64, cb fetchCallbacks) (string, int, error) {
	for attempt := 0; attempt < 2; attempt++ {
		if ctx.Err() != nil {
			return "", 0, wrapUpdateErr("cancelled", ctx.Err(), "已取消下载")
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, targetURL, nil)
		if err != nil {
			return "", 0, err
		}
		if *offset > 0 {
			req.Header.Set("Range", fmt.Sprintf("bytes=%d-", *offset))
			meta := readPartMeta(part, info.AssetURL)
			if meta.ETag != "" {
				req.Header.Set("If-Range", meta.ETag)
			} else if meta.LastModified != "" {
				req.Header.Set("If-Range", meta.LastModified)
			}
		}

		resp, err := doWithHeaderTimeout(ctx, req, dlHeaderTimeout)
		if err != nil {
			return "", 0, wrapUpdateErr("network", err, "下载更新失败: %v", err)
		}

		if resp.StatusCode == http.StatusRequestedRangeNotSatisfiable && attempt == 0 {
			_ = resp.Body.Close()
			_ = os.Remove(part)
			_ = os.Remove(part + ".meta")
			*offset = 0
			continue
		}
		if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent {
			status := resp.StatusCode
			_ = resp.Body.Close()
			code := "network"
			if status == http.StatusForbidden || status == http.StatusTooManyRequests {
				code = "rate_limit"
			}
			return "", status, newUpdateErr(code, "下载更新失败: 服务器返回 %d", status)
		}

		var (
			f      *os.File
			startN int64
		)
		if resp.StatusCode == http.StatusPartialContent && *offset > 0 {
			start, _, total, ok := parseContentRange(resp.Header.Get("Content-Range"))
			if !ok || start != *offset {
				_ = resp.Body.Close()
				if attempt == 0 {
					_ = os.Remove(part)
					_ = os.Remove(part + ".meta")
					*offset = 0
					continue
				}
				return "", resp.StatusCode, newUpdateErr("network", "下载续传失败: Content-Range 偏移不匹配")
			}
			if total > 0 && cb.onTotal != nil {
				cb.onTotal(total)
			}
			f, err = os.OpenFile(part, os.O_APPEND|os.O_WRONLY, 0o644)
			if err != nil {
				_ = resp.Body.Close()
				return "", 0, err
			}
			startN = *offset
		} else {
			// 200 OK：服务器不支持 Range 或资源已变更，重写 .part，绝不拼接！
			if resp.ContentLength > 0 && info.AssetSize == 0 && cb.onTotal != nil {
				cb.onTotal(resp.ContentLength)
			}
			f, err = os.Create(part)
			if err != nil {
				_ = resp.Body.Close()
				return "", 0, err
			}
			*offset = 0
			startN = 0
			writePartMeta(part, partMeta{
				URL:          info.AssetURL,
				ETag:         resp.Header.Get("ETag"),
				LastModified: resp.Header.Get("Last-Modified"),
			})
		}

		cw := &countWriter{n: startN, lastN: startN, lastAt: time.Now(), on: cb.onProgress}
		n, copyErr := io.Copy(io.MultiWriter(f, cw), resp.Body)
		cw.Flush()
		_ = resp.Body.Close()
		if cerr := f.Close(); copyErr == nil {
			copyErr = cerr
		}
		finalSize := startN + n
		*offset = finalSize
		if copyErr != nil {
			// 保留 .part 供下次断点续传
			if ctx.Err() != nil {
				return "", 0, wrapUpdateErr("cancelled", ctx.Err(), "已取消下载")
			}
			return "", 0, wrapUpdateErr("network", copyErr, "下载更新失败: %v", copyErr)
		}
		if info.AssetSize > 0 && finalSize != info.AssetSize {
			_ = os.Remove(part)
			_ = os.Remove(part + ".meta")
			*offset = 0
			return "", 0, newUpdateErr("network", "下载不完整(%d/%d 字节),没装", finalSize, info.AssetSize)
		}
		return targetURL, resp.StatusCode, nil
	}
	return "", 0, newUpdateErr("network", "下载更新失败")
}

// ---------------------------------------------------------------- 解包就位（安全加固）

var (
	maxZipEntries      = 10_000
	maxSingleFileBytes = int64(512 << 20) // 512 MB
	maxTotalBytes      = int64(2 << 30)   // 2 GB
)

func isASCIIAlpha(b byte) bool {
	return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z')
}

func validateZipEntryName(raw string) (string, error) {
	if raw == "" || strings.ContainsRune(raw, 0) {
		return "", newUpdateErr("extract_failed", "更新包里有非法空路径或 NUL 字符")
	}
	if strings.HasPrefix(raw, "/") || strings.HasPrefix(raw, "\\") {
		return "", newUpdateErr("extract_failed", "更新包里有越界绝对路径: %s", raw)
	}
	if strings.HasPrefix(raw, "\\\\") || strings.HasPrefix(raw, "//") {
		return "", newUpdateErr("extract_failed", "更新包里有越界 UNC 路径: %s", raw)
	}
	// 拦截 Windows 盘符路径（含 C:foo 盘符相对路径与 C:\foo）
	if len(raw) >= 2 && isASCIIAlpha(raw[0]) && raw[1] == ':' {
		return "", newUpdateErr("extract_failed", "更新包里有越界盘符路径: %s", raw)
	}
	slash := strings.ReplaceAll(raw, "\\", "/")
	for _, seg := range strings.Split(slash, "/") {
		if seg == ".." {
			return "", newUpdateErr("extract_failed", "更新包里有越界路径: %s", raw)
		}
		if strings.EqualFold(seg, "userdata") {
			return "", newUpdateErr("extract_failed", "更新包包含禁止覆盖的 userdata 目录: %s", raw)
		}
	}
	clean := filepath.Clean(filepath.FromSlash(slash))
	sep := string(filepath.Separator)
	if clean == sep || filepath.IsAbs(clean) || clean == ".." || strings.HasPrefix(clean, ".."+sep) {
		return "", newUpdateErr("extract_failed", "更新包里有越界路径: %s", raw)
	}
	return clean, nil
}

// stageZip 把更新包安全解到 destDir，返回真正的负载根。
// 任意安全校验失败都会清理 destDir。
func stageZip(zipPath, destDir, wantExe string) (string, error) {
	r, err := zip.OpenReader(zipPath)
	if err != nil {
		return "", wrapUpdateErr("extract_failed", err, "更新包打不开(可能没下全): %v", err)
	}
	defer r.Close()

	if len(r.File) > maxZipEntries {
		return "", newUpdateErr("extract_failed", "更新包条目数过多(%d > %d)，已拒绝解压", len(r.File), maxZipEntries)
	}
	if err := os.MkdirAll(destDir, 0o755); err != nil {
		return "", err
	}
	fail := func(err error) (string, error) {
		_ = os.RemoveAll(destDir)
		return "", err
	}

	var totalWritten int64
	for _, f := range r.File {
		mode := f.Mode()
		// 拦截 symlink 与非常规文件（FIFO / socket / device）
		if mode&os.ModeSymlink != 0 {
			return fail(newUpdateErr("extract_failed", "更新包包含符号链接(symlink)，已拒绝解压: %s", f.Name))
		}
		isDir := f.FileInfo().IsDir()
		if !isDir && !mode.IsRegular() {
			return fail(newUpdateErr("extract_failed", "更新包包含非常规文件，已拒绝解压: %s", f.Name))
		}

		clean, err := validateZipEntryName(f.Name)
		if err != nil {
			return fail(err)
		}
		if clean == "." {
			if isDir {
				continue
			}
			return fail(newUpdateErr("extract_failed", "更新包里有非法文件路径: %s", f.Name))
		}

		target := filepath.Join(destDir, clean)
		rel, err := filepath.Rel(destDir, target)
		if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) || (!isDir && rel == ".") {
			return fail(newUpdateErr("extract_failed", "更新包里有越界路径: %s", f.Name))
		}

		if isDir {
			if err := os.MkdirAll(target, 0o755); err != nil {
				return fail(err)
			}
			continue
		}

		if f.UncompressedSize64 > uint64(maxSingleFileBytes) {
			return fail(newUpdateErr("extract_failed", "更新包单文件超过大小上限(%s)，已拒绝解压", f.Name))
		}
		if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
			return fail(err)
		}
		remaining := maxTotalBytes - totalWritten
		if remaining < 0 {
			return fail(newUpdateErr("extract_failed", "更新包解压总大小超过上限，已拒绝解压"))
		}
		written, err := copyZipEntryLimited(f, target, maxSingleFileBytes, remaining)
		if err != nil {
			return fail(err)
		}
		totalWritten += written
	}

	root, err := payloadRoot(destDir)
	if err != nil {
		return fail(err)
	}
	if _, err := os.Stat(filepath.Join(root, wantExe)); err != nil {
		return fail(newUpdateErr("extract_failed", "更新包里没有 %s,不敢往安装目录上覆盖", wantExe))
	}
	return root, nil
}

func copyZipEntryLimited(f *zip.File, dst string, maxFile, maxRemain int64) (int64, error) {
	rc, err := f.Open()
	if err != nil {
		return 0, err
	}
	defer rc.Close()

	limit := maxFile
	if maxRemain < limit {
		limit = maxRemain
	}
	perm := f.Mode().Perm()
	if perm == 0 {
		perm = 0o644
	}
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, perm|0o200)
	if err != nil {
		return 0, err
	}
	n, err := io.Copy(out, io.LimitReader(rc, limit+1))
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		_ = os.Remove(dst)
		return 0, err
	}
	if n > limit {
		_ = os.Remove(dst)
		if limit == maxFile {
			return 0, newUpdateErr("extract_failed", "更新包单文件实际解压大小超过上限(%s)，疑似 Zip Bomb", f.Name)
		}
		return 0, newUpdateErr("extract_failed", "更新包总解压大小超过上限，疑似 Zip Bomb")
	}
	return n, nil
}

// payloadRoot 顺着「里面只有一个子目录」一路往下钻。
func payloadRoot(dir string) (string, error) {
	for range 4 {
		ents, err := os.ReadDir(dir)
		if err != nil {
			return "", err
		}
		if len(ents) != 1 || !ents[0].IsDir() {
			return dir, nil
		}
		dir = filepath.Join(dir, ents[0].Name())
	}
	return dir, nil
}

// ---------------------------------------------------------------- 覆盖脚本

// applyPlan 交给覆盖脚本的路径与参数。
type applyPlan struct {
	Pid       int    // 等谁退出
	Staged    string // 新版文件的负载根
	Dir       string // 安装目录
	Exe       string // 覆盖完重启谁
	Log       string // 脚本自己的日志
	Backup    string // 覆盖前旧版核心文件备份目录
	ErrorFile string // last-update-error.json 路径
	TargetTag string // 目标版本 tag
	WaitSec   int    // 等待退出超时秒数（<=0 默认 120）
}

func psq(s string) string { return "'" + strings.ReplaceAll(s, "'", "''") + "'" }

func shq(s string) string { return "'" + strings.ReplaceAll(s, "'", `'"'"'`) + "'" }

// applyScript 生成「严格等退出 → 备份 → /XD userdata 覆盖 → 失败自动回滚 / 成功清理并重启」的脚本。
func applyScript(goos string, p applyPlan) (name, body string) {
	pid := strconv.Itoa(p.Pid)
	waitSec := p.WaitSec
	if waitSec <= 0 {
		waitSec = 120
	}
	if goos == "windows" {
		backupDir := p.Backup
		if backupDir == "" {
			backupDir = filepath.Join(filepath.Dir(p.Staged), "backup")
		}
		errFile := p.ErrorFile
		if errFile == "" {
			errFile = filepath.Join(filepath.Dir(backupDir), "last-update-error.json")
		}
		lines := []string{
			"$ErrorActionPreference = 'Continue'",
			"$targetPid = " + pid,
			"$staged = " + psq(p.Staged),
			"$dir = " + psq(p.Dir),
			"$exe = " + psq(p.Exe),
			"$log = " + psq(p.Log),
			"$backup = " + psq(backupDir),
			"$errFile = " + psq(errFile),
			"$targetTag = " + psq(p.TargetTag),
			"$logDir = Split-Path -Parent $log",
			"if ($logDir -and -not (Test-Path -LiteralPath $logDir)) { New-Item -ItemType Directory -Path $logDir -Force | Out-Null }",
			"Start-Transcript -Path $log -Force | Out-Null",
			"function Write-UpdateError($stage, $exitCode, $rolledBack, $msg) {",
			"  try {",
			"    $ed = Split-Path -Parent $errFile",
			"    if ($ed -and -not (Test-Path -LiteralPath $ed)) { New-Item -ItemType Directory -Path $ed -Force | Out-Null }",
			"    $obj = [ordered]@{ timestamp = (Get-Date).ToString('o'); target_tag = $targetTag; stage = $stage; exit_code = [int]$exitCode; rolled_back = [bool]$rolledBack; message = [string]$msg; log_path = $log }",
			"    $json = $obj | ConvertTo-Json -Compress",
			"    [System.IO.File]::WriteAllText($errFile, $json, [System.Text.UTF8Encoding]::new($false))",
			"  } catch { Write-Output \"write error file failed: $_\" }",
			"}",
			"$proc = Get-Process -Id $targetPid -ErrorAction SilentlyContinue",
			"if ($proc) {",
			"  Wait-Process -Id $targetPid -Timeout " + strconv.Itoa(waitSec) + " -ErrorAction SilentlyContinue",
			"  if (Get-Process -Id $targetPid -ErrorAction SilentlyContinue) {",
			"    Write-Output 'old process did not exit in time; aborting overwrite'",
			"    Write-UpdateError 'wait_process' 1 $false '旧进程未在规定时间内退出，已取消覆盖以保护现有文件'",
			"    Stop-Transcript | Out-Null",
			"    exit 1",
			"  }",
			"}",
			"Start-Sleep -Milliseconds 500",
			"foreach ($probeName in @('LinPlayer.exe', 'lpcore.dll', 'libmpv-2.dll')) {",
			"  $probePath = Join-Path $dir $probeName",
			"  if (Test-Path -LiteralPath $probePath) {",
			"    for ($i = 0; $i -lt 10; $i++) {",
			"      try {",
			"        $fs = [System.IO.File]::Open($probePath, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)",
			"        $fs.Close()",
			"        break",
			"      } catch {",
			"        Start-Sleep -Milliseconds 300",
			"      }",
			"    }",
			"  }",
			"}",
			"try {",
			"  if (Test-Path -LiteralPath $backup) { Remove-Item -LiteralPath $backup -Recurse -Force -ErrorAction Stop }",
			"  New-Item -ItemType Directory -Path $backup -Force -ErrorAction Stop | Out-Null",
			"  Get-ChildItem -LiteralPath $dir -File -ErrorAction Stop | Where-Object { $_.Extension -ieq '.exe' -or $_.Extension -ieq '.dll' } | ForEach-Object {",
			"    Copy-Item -LiteralPath $_.FullName -Destination (Join-Path $backup $_.Name) -Force -ErrorAction Stop",
			"  }",
			"} catch {",
			"  Write-Output \"backup failed: $_\"",
			"  Write-UpdateError 'backup' 2 $false (\"覆盖前备份旧版本失败: \" + $_.Exception.Message)",
			"  Start-Process -FilePath $exe -WorkingDirectory $dir -ErrorAction SilentlyContinue",
			"  Stop-Transcript | Out-Null",
			"  exit 2",
			"}",
			"& robocopy $staged $dir /E /XD 'userdata' /R:3 /W:1 /NFL /NDL /NJH /NJS | Out-Null",
			"$rc = $LASTEXITCODE",
			"if ($rc -ge 8) {",
			"  Write-Output \"robocopy failed: $rc\"",
			"  & robocopy $backup $dir /E /R:3 /W:1 /NFL /NDL /NJH /NJS | Out-Null",
			"  $rb = ($LASTEXITCODE -lt 8)",
			"  Write-UpdateError 'robocopy' $rc $rb \"覆盖更新失败 (robocopy exit $rc)\"",
			"  Start-Process -FilePath $exe -WorkingDirectory $dir -ErrorAction SilentlyContinue",
			"  Stop-Transcript | Out-Null",
			"  exit $rc",
			"}",
			"if (Test-Path -LiteralPath $errFile) { Remove-Item -LiteralPath $errFile -Force -ErrorAction SilentlyContinue }",
			"Remove-Item -LiteralPath $staged -Recurse -Force -ErrorAction SilentlyContinue",
			"Remove-Item -LiteralPath $backup -Recurse -Force -ErrorAction SilentlyContinue",
			"Start-Process -FilePath $exe -WorkingDirectory $dir -ErrorAction SilentlyContinue",
			"Stop-Transcript | Out-Null",
		}
		return "apply-update.ps1", strings.Join(lines, "\r\n") + "\r\n"
	}
	lines := []string{
		"#!/bin/sh",
		"exec >>" + shq(p.Log) + " 2>&1",
		"while kill -0 " + pid + " 2>/dev/null; do sleep 1; done",
		"sleep 1",
		"cp -a " + shq(p.Staged+"/.") + " " + shq(p.Dir+"/"),
		"rm -rf " + shq(p.Staged),
		"cd " + shq(p.Dir) + " && " + shq(p.Exe) + " &",
	}
	return "apply-update.sh", strings.Join(lines, "\n") + "\n"
}

// writeScript 落盘。Windows 上 .ps1 必须写 UTF-8 BOM。
func writeScript(dir, name, body string) (string, error) {
	p := filepath.Join(dir, name)
	data := []byte(body)
	mode := os.FileMode(0o755)
	if strings.HasSuffix(name, ".ps1") {
		data = append([]byte{0xEF, 0xBB, 0xBF}, data...)
		mode = 0o644
	}
	return p, os.WriteFile(p, data, mode)
}

// spawnDetached 起覆盖脚本并**立刻撒手**。它要活过本进程的死亡。
func spawnDetached(script string) error {
	var c *exec.Cmd
	if runtime.GOOS == "windows" {
		c = exec.Command("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
			"-WindowStyle", "Hidden", "-File", script)
	} else {
		c = exec.Command("sh", script)
	}
	hideConsole(c)
	if err := c.Start(); err != nil {
		return err
	}
	go func() { _ = c.Wait() }()
	return nil
}

// ---------------------------------------------------------------- 命令

func registerInstallCommands() {
	// system.downloadUpdate —— 严禁接收 URL，仅允许可选 tag / variant 做快照一致性确认。
	bus.Register("system.downloadUpdate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		ch := config.Current().PrefsOf().UpdateChannel
		wantTag, _ := a["tag"].(string)
		wantTag = strings.TrimSpace(wantTag)
		variant, _ := a["variant"].(string)

		// 优先复用 checkUpdate 缓存快照（不二次请求 GitHub API）
		info := findCachedSnapshot(ch, variant, wantTag)
		if info == nil {
			var err error
			info, _, err = CheckUpdateWithOptions(ctx, CheckOptions{
				Channel:    ch,
				CurrentTag: Version,
				Variant:    variant,
			})
			if err != nil {
				return nil, bus.NewErr(bus.ENetwork, "%v", err)
			}
			if info != nil && wantTag != "" && info.Tag != wantTag {
				info = nil
			}
		}
		if info == nil {
			return nil, bus.NewErr(bus.EInvalid, "已经是最新版本了")
		}
		if info.AssetURL == "" {
			return nil, bus.NewErr(bus.ENotFound, "这个版本没有适合本平台的安装包,去发布页手动下吧")
		}
		if info.ChecksumURL == "" {
			return nil, bus.NewErr(bus.EInvalid, "该版本缺少 SHA256SUMS.txt 校验文件，已阻止下载，请前往发布页核对")
		}
		upd.start(info)
		return upd.snap(), nil
	})

	bus.Register("system.updateProgress", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return upd.snap(), nil
	})

	bus.Register("system.cancelUpdate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		discard, _ := a["discard"].(bool)
		upd.mu.Lock()
		upd.gen++
		if upd.cancel != nil {
			upd.cancel()
		}
		assetName := upd.name
		upd.phase = "idle"
		upd.errMsg = ""
		upd.errCode = ""
		upd.cancel = nil
		upd.mu.Unlock()
		if discard && assetName != "" {
			part := filepath.Join(updateDir(), filepath.Base(assetName)+".part")
			_ = os.Remove(part)
			_ = os.Remove(part + ".meta")
		}
		return upd.snap(), nil
	})

	// system.installUpdate —— 再次核对 SHA256 校验标记 → 解包 → 起脚本 → 返回 restart / apk。
	bus.Register("system.installUpdate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		upd.mu.Lock()
		phase, file, tag, sha, myGen := upd.phase, upd.file, upd.tag, upd.verifiedSHA, upd.gen
		upd.mu.Unlock()
		if phase != "ready" || file == "" {
			return nil, bus.NewErr(bus.EInvalid, "安装包还没下好")
		}
		if !verifySHAMarker(file, tag, sha) {
			return nil, bus.NewErr(bus.EInvalid, "安装包校验标记缺失或文件已损坏，请重新下载")
		}
		if runtime.GOOS == "android" {
			return InstallResult{Action: "apk", File: file}, nil
		}
		if !CanSelfUpdate() {
			upd.mu.Lock()
			if upd.gen == myGen {
				upd.phase = "failed"
				upd.errCode = "not_writable"
				upd.errMsg = "程序所在的文件夹写不进去,没法自动覆盖。把整个文件夹挪到个人目录下再试。"
			}
			upd.mu.Unlock()
			return nil, bus.NewErr(bus.EInternal,
				"程序所在的文件夹写不进去,没法自动覆盖。把整个文件夹挪到个人目录下再试。")
		}
		upd.setPhase(myGen, "staging")

		exe, err := os.Executable()
		if err != nil {
			upd.setPhase(myGen, "failed")
			return nil, bus.NewErr(bus.EInternal, "找不到程序自己的位置: %v", err)
		}
		dir := filepath.Dir(exe)
		staged := filepath.Join(updateDir(), "staged")
		_ = os.RemoveAll(staged)
		root, err := stageZip(file, staged, filepath.Base(exe))
		if err != nil {
			_ = os.RemoveAll(staged)
			upd.mu.Lock()
			if upd.gen == myGen {
				upd.phase = "failed"
				upd.errCode = "extract_failed"
				upd.errMsg = err.Error()
			}
			upd.mu.Unlock()
			return nil, bus.NewErr(bus.EInternal, "%v", err)
		}
		name, body := applyScript(runtime.GOOS, applyPlan{
			Pid:       os.Getpid(),
			Staged:    root,
			Dir:       dir,
			Exe:       exe,
			Log:       filepath.Join(paths.LogsDir(), "update.log"),
			Backup:    filepath.Join(updateDir(), "backup"),
			ErrorFile: lastUpdateErrorFile(),
			TargetTag: tag,
			WaitSec:   120,
		})
		_ = os.MkdirAll(paths.LogsDir(), 0o755)
		script, err := writeScript(updateDir(), name, body)
		if err != nil {
			upd.mu.Lock()
			if upd.gen == myGen {
				upd.phase = "failed"
				upd.errCode = "not_writable"
				upd.errMsg = err.Error()
			}
			upd.mu.Unlock()
			return nil, bus.NewErr(bus.EInternal, "写不出覆盖脚本: %v", err)
		}
		if err := spawnDetached(script); err != nil {
			upd.mu.Lock()
			if upd.gen == myGen {
				upd.phase = "failed"
				upd.errCode = "not_writable"
				upd.errMsg = err.Error()
			}
			upd.mu.Unlock()
			return nil, bus.NewErr(bus.EInternal, "覆盖脚本起不来: %v", err)
		}
		upd.setPhase(myGen, "restarting")
		bus.Logf("info", "更新就位,等本进程退出后覆盖: %s", root)
		return InstallResult{Action: "restart", File: file}, nil
	})
}

// InstallResult 装这一步之后宿主该干什么。
type InstallResult struct {
	Action string `json:"action"`
	File   string `json:"file"`
}
