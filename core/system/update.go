package system

//
// 应用内更新检查。**装的那一半在 update_install.go**。
//
// ★★ 版本比较为什么不能用标准 semver:
// CI 的版本串形如 `1.2.0-build91`,同一个 x.y.z 会出无数次预览版迭代。
// semver 会把 `1.2.0-build88` 和 `1.2.0-build91` 的核心部分都规约成 1.2.0 判等,
// 于是**预览版渠道永远检测不到新版本**。这里实现带严格全偏序的解析与比较：
//   (major, minor, patch, isNotSemverPre, stageRank, preNum, build, !hasPreFlag)
// 保证自反、反对称、传递（PickNewestRelease 绝对无环）。

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/httpx"
)

// repo 发布仓库。
const repo = "zzzwannasleep/LinPlayer"

// githubAPI GitHub API 基址。做成变量是为了让测试指向假上游 ——
// check() 要联网,不换基址就只测得到「查不动」那一半。
var githubAPI = "https://api.github.com"

func init() {
	if v := strings.TrimSpace(os.Getenv("LP_UPDATE_API")); v != "" {
		githubAPI = strings.TrimRight(v, "/")
	}
}

// ---------------------------------------------------------------- 版本守卫与端型变体

var (
	variantMu  sync.RWMutex
	appVariant string
)

// SetVariant 记录宿主端型（"desktop" / "mobile" / "tv"），避免只靠 ABI 猜包型。
func SetVariant(v string) {
	variantMu.Lock()
	defer variantMu.Unlock()
	appVariant = strings.ToLower(strings.TrimSpace(v))
}

func currentVariant() string {
	variantMu.RLock()
	defer variantMu.RUnlock()
	return appVariant
}

func isPlaceholderVersion(v string) bool {
	s := strings.ToLower(strings.TrimSpace(v))
	return s == "" || s == "dev" || s == "0.0.0" || s == "0.0.0-dev"
}

// ApplyHostVersion 处理宿主 lp_init 传入的 version。
// 若编译期已通过 -ldflags -X 注入权威版本（如 2.0.0-build105），禁止宿主传来的
// 裸 x.y.z 覆盖它；不一致时返回告警文本供调用方打日志。
func ApplyHostVersion(host string) string {
	h := strings.TrimSpace(host)
	compiled := strings.TrimSpace(Version)
	if isPlaceholderVersion(compiled) {
		if h != "" {
			Version = h
		}
		return ""
	}
	if h != "" && h != compiled {
		return fmt.Sprintf("宿主传入版本 %q 与核心层编译版本 %q 不一致，保留编译版本", h, compiled)
	}
	return ""
}

// ---------------------------------------------------------------- 结构化错误码

type updateErr struct {
	code string
	msg  string
	err  error
}

func (e *updateErr) Error() string { return e.msg }
func (e *updateErr) Unwrap() error { return e.err }

func newUpdateErr(code, format string, args ...any) error {
	return &updateErr{code: code, msg: fmt.Sprintf(format, args...)}
}

func wrapUpdateErr(code string, err error, format string, args ...any) error {
	return &updateErr{code: code, msg: fmt.Sprintf(format, args...), err: err}
}

func updateErrCode(err error) string {
	if err == nil {
		return ""
	}
	var ue *updateErr
	if errors.As(err, &ue) && ue.code != "" {
		return ue.code
	}
	if errors.Is(err, context.Canceled) {
		return "cancelled"
	}
	return "network"
}

// ---------------------------------------------------------------- 版本解析与比较

type preRank int

const (
	preDev     preRank = 1 // -dev, -dev.N, -devN
	preAlpha   preRank = 2 // -alpha, -alpha.N, -alphaN
	preBeta    preRank = 3 // -beta, -beta.N, -betaN
	preRC      preRank = 4 // -rc, -rc.N, -rcN
	preGeneric preRank = 5 // -pre, -pre.N, -buildN-pre
	preStable  preRank = 6 // 正式版（无预发布标记）
)

type parsedVersion struct {
	major, minor, patch int64
	rank                preRank
	preNum              int64 // alpha/beta/rc/dev 后的序号，无则为 0
	build               int64 // -buildN 的构建号，无则为 0
	hasBuild            bool
	hasPreFlag          bool // 显式带 -pre
	valid               bool
}

var (
	reCore     = regexp.MustCompile(`^(\d+)\.(\d+)\.(\d+)`)
	reBuild    = regexp.MustCompile(`(?i)(?:^|[-.])build(\d+)\b`)
	rePreToken = regexp.MustCompile(`(?i)(?:^|[-.])pre\b`)
	reStage    = regexp.MustCompile(`(?i)(?:^|[-.])(dev|alpha|beta|rc)(?:\.?(\d+))?\b`)
)

func atoi(s string) int64 { n, _ := strconv.ParseInt(s, 10, 64); return n }

func parseVersion(raw string) parsedVersion {
	p := parsedVersion{rank: preStable}
	s := strings.TrimSpace(raw)
	if strings.HasPrefix(s, "v") || strings.HasPrefix(s, "V") {
		s = s[1:]
	}
	// 丢弃 SemVer 构建元数据（如 +commit）
	if i := strings.IndexByte(s, '+'); i >= 0 {
		s = s[:i]
	}
	m := reCore.FindStringSubmatchIndex(s)
	if m == nil {
		return p
	}
	p.valid = true
	p.major = atoi(s[m[2]:m[3]])
	p.minor = atoi(s[m[4]:m[5]])
	p.patch = atoi(s[m[6]:m[7]])

	rest := s[m[1]:]
	if !strings.HasPrefix(rest, "-") {
		return p
	}
	pre := strings.ToLower(rest[1:])

	if bm := reBuild.FindStringSubmatch(pre); bm != nil {
		p.build = atoi(bm[1])
		p.hasBuild = true
	}
	if rePreToken.MatchString(pre) {
		p.hasPreFlag = true
	}
	if sm := reStage.FindStringSubmatch(pre); sm != nil {
		switch sm[1] {
		case "dev":
			p.rank = preDev
		case "alpha":
			p.rank = preAlpha
		case "beta":
			p.rank = preBeta
		case "rc":
			p.rank = preRC
		}
		if sm[2] != "" {
			p.preNum = atoi(sm[2])
		}
	} else if p.hasPreFlag {
		p.rank = preGeneric
	} else {
		// 既无 dev/alpha/beta/rc 也无独立 -pre 标记：
		// - 纯 x.y.z、-preview-x、已晋升正式版 x.y.z-buildN 均为 preStable
		p.rank = preStable
	}
	return p
}

func b2i64(b bool) int64 {
	if b {
		return 1
	}
	return 0
}

func cmpInt64(a, b int64) int {
	if a > b {
		return 1
	}
	if a < b {
		return -1
	}
	return 0
}

// CompareVersions a 比 b 新返回 1，旧返回 -1，一样返回 0。
// 两边都吃原始 tag（可带 `v` 前缀、`-dev`/`-alpha`/`-beta`/`-rc`、`-buildN`、`-pre`）。
//
// 严格全偏序元组（保证自反、反对称、传递，绝无环）：
//  1. (major, minor, patch)
//  2. isNotSemverPre: dev/alpha/beta/rc = 0, 其余 = 1
//  3. 若同为 dev/alpha/beta/rc: (rank, preNum)
//  4. build（无 -buildN 视为 0）
//  5. !hasPreFlag（0 = -pre，1 = 非 -pre）
func CompareVersions(a, b string) int {
	pa, pb := parseVersion(a), parseVersion(b)
	if !pa.valid && !pb.valid {
		return 0
	}
	if pa.valid != pb.valid {
		return cmpInt64(b2i64(pa.valid), b2i64(pb.valid))
	}
	if c := cmpInt64(pa.major, pb.major); c != 0 {
		return c
	}
	if c := cmpInt64(pa.minor, pb.minor); c != 0 {
		return c
	}
	if c := cmpInt64(pa.patch, pb.patch); c != 0 {
		return c
	}
	aNotSemi := b2i64(pa.rank > preRC)
	bNotSemi := b2i64(pb.rank > preRC)
	if c := cmpInt64(aNotSemi, bNotSemi); c != 0 {
		return c
	}
	if aNotSemi == 0 {
		if c := cmpInt64(int64(pa.rank), int64(pb.rank)); c != 0 {
			return c
		}
		if c := cmpInt64(pa.preNum, pb.preNum); c != 0 {
			return c
		}
	}
	if c := cmpInt64(pa.build, pb.build); c != 0 {
		return c
	}
	return cmpInt64(b2i64(!pa.hasPreFlag), b2i64(!pb.hasPreFlag))
}

// DisplayVersion 给界面看的版本串:只去掉 tag 前面那个 `v`,**其余原样留着**。
func DisplayVersion(raw string) string {
	return strings.TrimPrefix(strings.TrimPrefix(strings.TrimSpace(raw), "v"), "V")
}

// ---------------------------------------------------------------- Release 过滤与挑选

type releaseAsset struct {
	Name string `json:"name"`
	URL  string `json:"browser_download_url"`
	Size int64  `json:"size"`
}

// release GitHub 发布的形状,只取我们用得到的字段。
type release struct {
	TagName    string         `json:"tag_name"`
	Name       string         `json:"name"`
	Body       string         `json:"body"`
	HTMLURL    string         `json:"html_url"`
	Draft      bool           `json:"draft"`
	Prerelease bool           `json:"prerelease"`
	Assets     []releaseAsset `json:"assets"`
}

var nonClientPrefixes = []string{
	"libmpv-",
	"interp-runtime-",
	"asr-",
	"mihomo-",
}

// isClientRelease 判断 Release 是否为合法的客户端版本（过滤附属组件、草稿、非法 tag）。
func isClientRelease(rel release, channel string) bool {
	if rel.Draft {
		return false
	}
	tagLower := strings.ToLower(strings.TrimSpace(rel.TagName))
	if tagLower == "" {
		return false
	}
	for _, prefix := range nonClientPrefixes {
		if strings.HasPrefix(tagLower, prefix) {
			return false
		}
	}
	pv := parseVersion(rel.TagName)
	if !pv.valid {
		return false
	}
	if channel == "stable" {
		if rel.Prerelease || pv.hasPreFlag || pv.rank <= preRC {
			return false
		}
	}
	return true
}

// PickNewestRelease 从发布列表里挑**版本号最大**的非草稿客户端发布，**不是列表里的第一个**。
func PickNewestRelease(list []release) *release {
	return pickNewestClientRelease(list, "prerelease")
}

func pickNewestClientRelease(list []release, channel string) *release {
	var best *release
	for i := range list {
		if !isClientRelease(list[i], channel) {
			continue
		}
		if best == nil || CompareVersions(list[i].TagName, best.TagName) > 0 {
			best = &list[i]
		}
	}
	return best
}

// ---------------------------------------------------------------- 资产精确匹配

func assetKeywordSets() [][]string { return assetKeywordSetsFor(runtime.GOOS, runtime.GOARCH, currentVariant()) }

func assetKeywordSetsFor(goos, goarch, variant string) [][]string {
	v := strings.ToLower(strings.TrimSpace(variant))
	switch goos {
	case "windows":
		// Windows 旧壳 (LinPlayer-Windows-v*.zip) 已废弃，仅匹配现役原生端包。
		return [][]string{{"windows", "native", ".zip"}}
	case "android":
		abi := androidABI(goarch)
		if abi == "" {
			return nil
		}
		// 显式按 variant 匹配；未传 variant 时兼容按 32 位 arm 推断 TV。
		isTV := v == "tv" || (v == "" && goarch == "arm")
		if isTV {
			return [][]string{{".apk", "-tv-", abi}}
		}
		// Mobile 严格排除 -tv- 资产（使用负向关键词 "!-tv-"）
		return [][]string{{".apk", abi, "!-tv-"}}
	default:
		// 不再错误回退 "linux"：无对应平台实现则返回空，引导用户前往发布页。
		return nil
	}
}

// androidABI GOARCH → APK 名里的 ABI 串。未知 ABI 返回空串，绝不误用 runtime.GOARCH。
func androidABI(goarch string) string {
	switch goarch {
	case "arm64":
		return "arm64"
	case "arm":
		return "armeabi"
	case "amd64":
		return "x86_64"
	default:
		return ""
	}
}

// pickAsset 按 sets 的优先顺序挑一个资产，挑不到返回 -1。
// 以 `!` 开头的关键词表示文件名小写后**不得**包含该子串。
func pickAsset(names []string, sets [][]string) int {
	for _, kw := range sets {
		for i, n := range names {
			lower := strings.ToLower(n)
			hit := true
			for _, k := range kw {
				if strings.HasPrefix(k, "!") {
					if strings.Contains(lower, k[1:]) {
						hit = false
						break
					}
				} else if !strings.Contains(lower, k) {
					hit = false
					break
				}
			}
			if hit {
				return i
			}
		}
	}
	return -1
}

// ---------------------------------------------------------------- 对外类型

// UpdateInfo 查到的新版本。
type UpdateInfo struct {
	Tag         string `json:"tag"`
	Version     string `json:"version"`
	Name        string `json:"name"`
	Notes       string `json:"notes"`
	HTMLURL     string `json:"html_url"`
	Prerelease  bool   `json:"prerelease"`
	AssetName   string `json:"asset_name"`
	AssetURL    string `json:"asset_url"`
	AssetSize   int64  `json:"asset_size"`
	SHA256      string `json:"sha256,omitempty"`
	ChecksumURL string `json:"checksum_url,omitempty"`
}

// CheckOptions 更新检查可选参数。
type CheckOptions struct {
	Channel    string
	CurrentTag string
	Force      bool
	Variant    string
}

// CheckResult system.checkUpdate 的回包。
type CheckResult struct {
	HasUpdate     bool        `json:"has_update"`
	Current       string      `json:"current"`
	Update        *UpdateInfo `json:"update"`
	CanSelfUpdate bool        `json:"can_self_update"`
	Ignored       bool        `json:"ignored"`
	LastError     string      `json:"last_update_error,omitempty"`
	FromCache     bool        `json:"from_cache,omitempty"`
}

// ---------------------------------------------------------------- 代理校验与自动 Fallback

// GithubProxies 内置的几档 GitHub 代理【用户定 2026-09-12】。
var GithubProxies = []string{
	"https://gh-proxy.com",
	"https://ghproxy.net",
	"https://github.akams.cn",
}

// ValidateProxyURL 校验并归一化 GitHub 更新代理基址。
// 空串合法（代表直连）。仅允许 https://（测试域 .invalid 及回环地址放行 http://）。
func ValidateProxyURL(raw string) (string, error) {
	s := strings.TrimRight(strings.TrimSpace(raw), "/")
	if s == "" {
		return "", nil
	}
	u, err := url.Parse(s)
	if err != nil {
		return "", fmt.Errorf("代理地址格式无效: %w", err)
	}
	scheme := strings.ToLower(u.Scheme)
	host := strings.TrimSpace(u.Hostname())
	if host == "" || u.Host == "" {
		return "", fmt.Errorf("代理地址缺少主机名")
	}
	if u.User != nil {
		return "", fmt.Errorf("代理地址不允许包含用户名或密码")
	}
	if u.RawQuery != "" || u.Fragment != "" {
		return "", fmt.Errorf("代理地址不允许包含查询参数或片段")
	}
	switch scheme {
	case "https":
		return s, nil
	case "http":
		hl := strings.ToLower(host)
		if strings.HasSuffix(hl, ".invalid") || hl == "localhost" || hl == "127.0.0.1" || hl == "::1" {
			return s, nil
		}
		return "", fmt.Errorf("代理地址必须使用 https://（拒绝不安全的明文 http://）")
	default:
		return "", fmt.Errorf("代理地址仅支持 https:// 协议，不支持 %s://", scheme)
	}
}

func isGitHubOfficialURL(raw string) bool {
	for _, h := range []string{
		"https://api.github.com/",
		"https://github.com/",
		"https://objects.githubusercontent.com/",
		"https://raw.githubusercontent.com/",
	} {
		if strings.HasPrefix(raw, h) {
			return true
		}
	}
	return false
}

func applyProxy(base, raw string) string {
	if !isGitHubOfficialURL(raw) {
		return raw
	}
	base = strings.TrimRight(strings.TrimSpace(base), "/")
	if base == "" || strings.HasPrefix(raw, base) {
		return raw
	}
	return base + "/" + raw
}

// proxied 给一条 GitHub 地址套上用户选的代理。
func proxied(raw string) string {
	return applyProxy(config.Current().PrefsOf().UpdateProxy, raw)
}

// proxyCandidates 生成代理候选链：
// - 非 GitHub 官方域仅直连 [""]（保护 LP_UPDATE_API 假上游与测试）
// - 若用户填了 UpdateProxy：[userProxy, "", GithubProxies...]（去重）
// - 若用户未填：["" , GithubProxies...]（直连优先，若开启了软件全局代理/Mihomo 则优先经全局代理直连）
func proxyCandidates(targetURL, userProxy string) []string {
	if !isGitHubOfficialURL(targetURL) {
		return []string{""}
	}
	out := make([]string, 0, len(GithubProxies)+2)
	seen := map[string]bool{}
	add := func(p string) {
		p = strings.TrimRight(strings.TrimSpace(p), "/")
		if seen[p] {
			return
		}
		seen[p] = true
		out = append(out, p)
	}
	if up := strings.TrimRight(strings.TrimSpace(userProxy), "/"); up != "" {
		if norm, err := ValidateProxyURL(up); err == nil && norm != "" {
			add(norm)
		}
	}
	add("")
	for _, gp := range GithubProxies {
		add(gp)
	}
	return out
}

func shouldFallbackProxy(candidate string, status int, err error) bool {
	if err != nil {
		return true
	}
	if status == http.StatusForbidden || status == http.StatusTooManyRequests || status >= 500 {
		return true
	}
	if candidate != "" && status == http.StatusNotFound {
		return true
	}
	return false
}

// GitHubDownloadCandidates 返回 GitHub 官方地址的代理候选链（复用设置中的 UpdateProxy 与内置镜像）。
// 空串元素表示直连；非 GitHub 官方域仅返回 [""]。
func GitHubDownloadCandidates(targetURL string) []string {
	return proxyCandidates(targetURL, config.Current().PrefsOf().UpdateProxy)
}

// ApplyGitHubProxy 为 GitHub 官方地址套用镜像代理前缀；proxyBase 为空或非官方域时原样返回。
func ApplyGitHubProxy(proxyBase, rawURL string) string {
	return applyProxy(proxyBase, rawURL)
}

// ShouldFallbackGitHubProxy 判断当前代理候选失败时是否应尝试下一候选。
func ShouldFallbackGitHubProxy(candidate string, status int, err error) bool {
	return shouldFallbackProxy(candidate, status, err)
}

// cancelOnClose 在响应体关闭时释放 Header 超时定时器创建的 context。
type cancelOnClose struct {
	io.ReadCloser
	cancel context.CancelFunc
	once   sync.Once
}

func (c *cancelOnClose) Close() error {
	err := c.ReadCloser.Close()
	c.once.Do(c.cancel)
	return err
}

// doWithHeaderTimeout 严格复用 httpx.Client()，仅在等待响应头阶段设超时，
// 避免单个坏代理卡死，同时绝不截断合法的慢速响应体下载。
func doWithHeaderTimeout(parent context.Context, req *http.Request, timeout time.Duration) (*http.Response, error) {
	if timeout <= 0 {
		return httpx.Client().Do(req.WithContext(parent))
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
	resp, err := httpx.Client().Do(req.WithContext(ctx))
	mu.Lock()
	done = true
	timer.Stop()
	mu.Unlock()
	if err != nil {
		cancel()
		return nil, err
	}
	resp.Body = &cancelOnClose{ReadCloser: resp.Body, cancel: cancel}
	return resp, nil
}

// ---------------------------------------------------------------- 检查缓存与快照

const (
	checkCacheTTL        = 10 * time.Minute
	snapshotGraceTTL     = 30 * time.Minute
	apiHeaderTimeout     = 8 * time.Second
	maxReleasePages      = 3
	releasePageSize      = 30
	checksumHeaderTimout = 10 * time.Second
	dlHeaderTimeout      = 15 * time.Second
)

type cacheKey struct {
	api         string
	channel     string
	variant     string
	updateProxy string
	globalProxy string
}

type checkCacheEntry struct {
	checkedAt time.Time
	etag      string
	rel       *release
}

type snapshotKey struct {
	api     string
	channel string
	variant string
}

type snapshotEntry struct {
	checkedAt time.Time
	info      *UpdateInfo
}

var (
	cacheMu       sync.Mutex
	checkCache    = map[cacheKey]*checkCacheEntry{}
	snapshotCache = map[snapshotKey]snapshotEntry{}
	nowFn         = time.Now
)

// InvalidateUpdateCache 清空更新检查内存缓存与下载快照（切换渠道/代理时调用）。
func InvalidateUpdateCache() {
	cacheMu.Lock()
	checkCache = map[cacheKey]*checkCacheEntry{}
	snapshotCache = map[snapshotKey]snapshotEntry{}
	cacheMu.Unlock()
}

func currentCacheKey(channel, variant string) cacheKey {
	v := strings.ToLower(strings.TrimSpace(variant))
	if v == "" {
		v = currentVariant()
	}
	return cacheKey{
		api:         githubAPI,
		channel:     channel,
		variant:     v,
		updateProxy: strings.TrimRight(strings.TrimSpace(config.Current().PrefsOf().UpdateProxy), "/"),
		globalProxy: strings.TrimSpace(httpx.ProxyURL()),
	}
}

func saveSnapshot(channel, variant string, info *UpdateInfo) {
	if info == nil {
		return
	}
	v := strings.ToLower(strings.TrimSpace(variant))
	if v == "" {
		v = currentVariant()
	}
	cp := *info
	cacheMu.Lock()
	snapshotCache[snapshotKey{api: githubAPI, channel: channel, variant: v}] = snapshotEntry{
		checkedAt: nowFn(),
		info:      &cp,
	}
	cacheMu.Unlock()
}

func findCachedSnapshot(channel, variant, wantTag string) *UpdateInfo {
	v := strings.ToLower(strings.TrimSpace(variant))
	if v == "" {
		v = currentVariant()
	}
	cacheMu.Lock()
	ent, ok := snapshotCache[snapshotKey{api: githubAPI, channel: channel, variant: v}]
	cacheMu.Unlock()
	if !ok || ent.info == nil {
		return nil
	}
	if nowFn().Sub(ent.checkedAt) > snapshotGraceTTL {
		return nil
	}
	if wantTag != "" && ent.info.Tag != wantTag {
		return nil
	}
	cp := *ent.info
	return &cp
}

// ---------------------------------------------------------------- 网络请求与检查

// fetchAPIWithFallback 走 httpx.Client() + 代理候选自动 fallback 请求 JSON。
// 返回 (body, statusCode, etag, error)。
func fetchAPIWithFallback(ctx context.Context, rawURL, ifNoneMatch string) ([]byte, int, string, error) {
	userProxy := config.Current().PrefsOf().UpdateProxy
	cands := proxyCandidates(rawURL, userProxy)

	var (
		lastErr    error
		lastStatus int
	)
	for i, cand := range cands {
		if ctx.Err() != nil {
			return nil, 0, "", wrapUpdateErr("cancelled", ctx.Err(), "已取消检查更新")
		}
		target := applyProxy(cand, rawURL)
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
		if err != nil {
			lastErr = err
			continue
		}
		req.Header.Set("Accept", "application/vnd.github+json")
		if ifNoneMatch != "" {
			req.Header.Set("If-None-Match", ifNoneMatch)
		}

		resp, err := doWithHeaderTimeout(ctx, req, apiHeaderTimeout)
		if err != nil {
			if ctx.Err() != nil {
				return nil, 0, "", wrapUpdateErr("cancelled", ctx.Err(), "已取消检查更新")
			}
			lastErr = err
			lastStatus = 0
			if i+1 < len(cands) {
				continue
			}
			break
		}
		body, readErr := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		code := resp.StatusCode
		etag := resp.Header.Get("ETag")
		if readErr != nil {
			lastErr = readErr
			lastStatus = code
			if i+1 < len(cands) {
				continue
			}
			break
		}
		if code == http.StatusNotModified {
			return nil, code, etag, nil
		}
		if code >= 200 && code < 300 {
			return body, code, etag, nil
		}
		lastStatus = code
		lastErr = nil
		if shouldFallbackProxy(cand, code, nil) && i+1 < len(cands) {
			continue
		}
		break
	}

	if lastStatus > 0 {
		code := "network"
		if lastStatus == http.StatusForbidden || lastStatus == http.StatusTooManyRequests {
			code = "rate_limit"
		}
		return nil, lastStatus, "", newUpdateErr(code, "检查更新失败: GitHub 返回 %d", lastStatus)
	}
	return nil, 0, "", wrapUpdateErr("network", lastErr, "检查更新失败: %v", lastErr)
}

func fetchReleaseList(ctx context.Context, base, channel, etag string) (*release, string, bool, error) {
	var best *release
	newETag := ""
	for page := 1; page <= maxReleasePages; page++ {
		u := fmt.Sprintf("%s/releases?per_page=%d&page=%d", base, releasePageSize, page)
		inm := ""
		if page == 1 {
			inm = etag
		}
		body, code, respETag, err := fetchAPIWithFallback(ctx, u, inm)
		if err != nil {
			return nil, "", false, err
		}
		if page == 1 && code == http.StatusNotModified {
			return nil, respETag, true, nil
		}
		if page == 1 {
			newETag = respETag
		}
		var list []release
		if err := json.Unmarshal(body, &list); err != nil {
			return nil, "", false, wrapUpdateErr("network", err, "解析发布信息失败: %v", err)
		}
		if cand := pickNewestClientRelease(list, channel); cand != nil {
			if best == nil || CompareVersions(cand.TagName, best.TagName) > 0 {
				cp := *cand
				best = &cp
			}
		}
		if len(list) < releasePageSize {
			break
		}
	}
	return best, newETag, false, nil
}

func buildUpdateInfo(rel release, variant string) *UpdateInfo {
	info := &UpdateInfo{
		Tag:        rel.TagName,
		Version:    DisplayVersion(rel.TagName),
		Name:       rel.Name,
		Notes:      prettifyNotes(rel.Body),
		HTMLURL:    rel.HTMLURL,
		Prerelease: rel.Prerelease,
	}
	if info.Name == "" {
		info.Name = rel.TagName
	}
	names := make([]string, len(rel.Assets))
	for i, a := range rel.Assets {
		names[i] = a.Name
		if strings.EqualFold(a.Name, "SHA256SUMS.txt") {
			info.ChecksumURL = a.URL
		}
	}
	if i := pickAsset(names, assetKeywordSetsFor(runtime.GOOS, runtime.GOARCH, variant)); i >= 0 {
		a := rel.Assets[i]
		info.AssetName, info.AssetURL, info.AssetSize = a.Name, a.URL, a.Size
	}
	return info
}

// CheckUpdate 查有没有比 currentTag 新的版本（默认非强制，使用当前端型 variant）。
func CheckUpdate(ctx context.Context, channel, currentTag string) (*UpdateInfo, error) {
	info, _, err := CheckUpdateWithOptions(ctx, CheckOptions{
		Channel:    channel,
		CurrentTag: currentTag,
	})
	return info, err
}

// CheckUpdateWithOptions 带缓存（ETag + 10 分钟 TTL）、force 与 variant 控制的更新检查。
// 返回 (info, fromCache, err)：
// - info == nil && err == nil 表示确实已是最新
// - err != nil 表示网络/限流/解析失败，严禁当成「已是最新」
func CheckUpdateWithOptions(ctx context.Context, opts CheckOptions) (*UpdateInfo, bool, error) {
	ch := opts.Channel
	if ch != "prerelease" {
		ch = "stable"
	}
	variant := strings.ToLower(strings.TrimSpace(opts.Variant))
	if variant == "" {
		variant = currentVariant()
	}

	ck := currentCacheKey(ch, variant)
	cacheMu.Lock()
	cached := checkCache[ck]
	var cachedETag string
	var cachedRel *release
	if cached != nil {
		cachedETag = cached.etag
		if cached.rel != nil {
			cp := *cached.rel
			cachedRel = &cp
		}
		if !opts.Force && nowFn().Sub(cached.checkedAt) < checkCacheTTL {
			cacheMu.Unlock()
			return buildResultFromRelease(cachedRel, ch, opts.CurrentTag, variant), true, nil
		}
	}
	cacheMu.Unlock()

	base := githubAPI + "/repos/" + repo
	var (
		rel      *release
		newETag  string
		notMod   bool
		err      error
	)

	if ch == "prerelease" {
		rel, newETag, notMod, err = fetchReleaseList(ctx, base, ch, cachedETag)
		if err != nil {
			return nil, false, err
		}
	} else {
		body, code, respETag, fErr := fetchAPIWithFallback(ctx, base+"/releases/latest", cachedETag)
		if fErr != nil {
			// /releases/latest 返回 404 时回退翻页列表筛选正式客户端 Release
			if code == http.StatusNotFound {
				rel, newETag, notMod, err = fetchReleaseList(ctx, base, ch, "")
				if err != nil {
					return nil, false, err
				}
			} else {
				return nil, false, fErr
			}
		} else if code == http.StatusNotModified {
			notMod = true
			newETag = respETag
		} else {
			var single release
			if uErr := json.Unmarshal(body, &single); uErr != nil {
				return nil, false, wrapUpdateErr("network", uErr, "解析发布信息失败: %v", uErr)
			}
			if isClientRelease(single, "stable") {
				rel = &single
				newETag = respETag
			} else {
				// latest 命中非客户端 Release 或标记异常，回退翻页列表筛选最新正式版
				rel, newETag, notMod, err = fetchReleaseList(ctx, base, ch, "")
				if err != nil {
					return nil, false, err
				}
			}
		}
	}

	if notMod {
		cacheMu.Lock()
		if ent := checkCache[ck]; ent != nil {
			ent.checkedAt = nowFn()
			if newETag != "" {
				ent.etag = newETag
			}
		}
		cacheMu.Unlock()
		info := buildResultFromRelease(cachedRel, ch, opts.CurrentTag, variant)
		if info != nil {
			saveSnapshot(ch, variant, info)
		}
		return info, true, nil
	}

	if rel != nil && rel.TagName == "" {
		return nil, false, newUpdateErr("network", "发布信息里没有 tag_name")
	}

	var storedRel *release
	if rel != nil {
		cp := *rel
		storedRel = &cp
	}
	cacheMu.Lock()
	checkCache[ck] = &checkCacheEntry{
		checkedAt: nowFn(),
		etag:      newETag,
		rel:       storedRel,
	}
	cacheMu.Unlock()

	info := buildResultFromRelease(rel, ch, opts.CurrentTag, variant)
	if info != nil {
		saveSnapshot(ch, variant, info)
	}
	return info, false, nil
}

func buildResultFromRelease(rel *release, channel, currentTag, variant string) *UpdateInfo {
	if rel == nil || !isClientRelease(*rel, channel) {
		return nil
	}
	if CompareVersions(rel.TagName, currentTag) <= 0 {
		return nil
	}
	return buildUpdateInfo(*rel, variant)
}

var (
	reLink   = regexp.MustCompile(`\[([^\]]*)\]\([^)]*\)`)
	reHead   = regexp.MustCompile(`(?m)^#{1,6}\s*`)
	reBullet = regexp.MustCompile(`(?m)^\s*[-*+]\s+`)
)

// prettifyNotes GitHub Markdown → 纯文本。更新对话框不跑 Markdown 渲染器,
// 原样贴过去满屏 `##` 和 `**`。
func prettifyNotes(body string) string {
	s := reLink.ReplaceAllString(body, "$1")
	s = reHead.ReplaceAllString(s, "")
	s = reBullet.ReplaceAllString(s, "• ")
	s = strings.ReplaceAll(s, "**", "")
	s = strings.ReplaceAll(s, "__", "")
	s = strings.ReplaceAll(s, "`", "")
	return strings.TrimSpace(s)
}

func registerUpdateCommands() {
	registerInstallCommands()
	bus.Register("system.checkUpdate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		p := config.Current().PrefsOf()
		force, _ := a["force"].(bool)
		variant, _ := a["variant"].(string)
		info, fromCache, err := CheckUpdateWithOptions(ctx, CheckOptions{
			Channel:    p.UpdateChannel,
			CurrentTag: Version,
			Force:      force,
			Variant:    variant,
		})
		if err != nil {
			return nil, bus.NewErr(bus.ENetwork, "%v", err)
		}
		ignored := info != nil && info.Tag != "" && p.UpdateIgnoredVersion != "" && info.Tag == p.UpdateIgnoredVersion
		return CheckResult{
			HasUpdate:     info != nil,
			Current:       Version,
			Update:        info,
			CanSelfUpdate: CanSelfUpdate(),
			Ignored:       ignored,
			LastError:     ReadLastUpdateError(),
			FromCache:     fromCache,
		}, nil
	})
}
