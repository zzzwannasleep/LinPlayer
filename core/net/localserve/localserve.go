// Package localserve 是数据通道的本地 HTTP 服务(SPEC §6)。
//
// 核心层启动时在 127.0.0.1 绑一个**随机端口**,通过 lp_init 后的首个事件告知宿主。
// 三端的图片加载器直接把 `http://127.0.0.1:PORT/img?src=...` 交给
// Coil / Avalonia Bitmap 去拉 —— 图片字节**不过 FFI**,也不过命令队列。
//
// # 安全约束(SPEC §6)
//
//   - 只绑 127.0.0.1。手机扫码遥控**不在这里**,是 core/companion 的独立监听器(UI_TV §9.3)。
//   - 所有路由都要鉴权。
//   - **/img 的 src 必须命中白名单**(已登录服务器 + 已授权插件源),否则 404。
//     没有这一条,它就是一个开放的 SSRF 代理 —— 局域网里任何一个能连到本机
//     回环的东西,都能借我们的进程去打内网。
//
// # 【坑】给 mpv 吃的路由,token 必须在 URL 里,不能在请求头
//
//	三端图片加载器、WebView  →  /img /icon /plugin/*  →  请求头 X-LP-Token
//	libmpv                   →  /stream/* /sub/*      →  URL 路径段
//
// 理由:给 mpv 加请求头只能改 http-header-fields,而那是一个**全局粘连属性** ——
// 现有教训是它把网盘的 Cookie 发给了 Emby。
//
// URL 里的 token 会进 mpv 日志,所以 token **每次启动重新随机生成,不落盘**。
package localserve

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/httpx"
	"linplayer/core/imgcache"
	"linplayer/core/net/tlspolicy"
)

// Server 一个跑着的本地服务。
type Server struct {
	// Addr 形如 `127.0.0.1:51234`。
	Addr string
	// Token 本次启动的随机 token。**不落盘。**
	Token string

	http *http.Server
	ln   net.Listener

	mu sync.RWMutex
	// allow 是 src 白名单:origin(scheme://host[:port])→ 取图时要带的头。
	allow map[string]http.Header
	// raw 不是 Emby 的图床(数据源、排行榜):不拼 maxWidth/maxHeight,改 query 会弄坏签名地址。
	// 整表重建白名单时不动它 —— 它只决定「怎么回源」,放不放行仍由 allow 管。
	raw map[string]bool

	// Client 出网口。测试可以换掉。
	Client *http.Client

	// MinFetchInterval 同一 origin 未命中缓存时的最小回源间隔,防瞬时爆发触发服务端 429/风控。
	// 缓存命中路径完全不走间隔。可在测试里覆写。
	MinFetchInterval time.Duration

	// gate 限并发回源。见 fetchSlots。
	gate chan struct{}

	// paceMu 保护同一 origin 的节流排期与 429 冷却窗口。
	paceMu      sync.Mutex
	nextAllowed map[string]time.Time
	cooldown    map[string]time.Time

	// inflightMu 合并同一缓存键的并发回源请求(singleflight),避免重复打上游。
	inflightMu sync.Mutex
	inflight   map[string]*inflightCall
}

type inflightCall struct {
	done chan struct{}
	body []byte
	err  error
}

type upstreamStatusError struct {
	status     int
	retryAfter string
}

func (e *upstreamStatusError) Error() string {
	return fmt.Sprintf("上游 HTTP %d", e.status)
}

// fetchSlots 同时最多几张图在**回源**。
//
// ★ 这是「整个 App 都很慢」以及「首页瞬间触发服务端风控/429」的真因。
// 封面和 itemDetail / views / listLatest 这些 JSON 走的是**同一台服务器**。
// 首页一屏大量封面同时回源时,反代每 IP 并发上限或 WAF 限速会直接排队或回 429。
//
// ★ 4 是折中:配合单 origin 节流间隔与前端分批队列,首屏按顺序平滑铺开,不和 API 抢连接,也不吃风控。
// **缓存命中的那条路不占名额**(先查缓存,查到就直接返回)。
const fetchSlots = 4

// defaultMinFetchInterval 同一 origin 未命中缓存时的默认最小回源起始间隔。
// 仅在缓存未命中时生效,持续回源上限约 12.5 req/s;命中 L1/L2 缓存的图 0 延迟直出。
const defaultMinFetchInterval = 80 * time.Millisecond

// fetchTimeout 单张图回源的墙钟上限。
//
// ★ 有闸就必须有超时:一条卡死的连接会把名额**永久**占住,
// 六条卡死 = 整个应用再也加载不出任何一张图,而且一声不吭。
const fetchTimeout = 20 * time.Second

// maxOneImage 单张上限。防「图片地址被填成一部电影的直链」。
const maxOneImage = 32 * 1024 * 1024

// Start 起服务。端口交给系统挑(0)。
func Start() (*Server, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("本地服务起不来: %w", err)
	}
	tok := make([]byte, 24)
	if _, err := rand.Read(tok); err != nil {
		_ = ln.Close()
		return nil, fmt.Errorf("生成 token 失败: %w", err)
	}
	s := &Server{
		Addr:  ln.Addr().String(),
		Token: hex.EncodeToString(tok),
		ln:    ln,
		allow: map[string]http.Header{},
		// ★ 走 tlspolicy:自签名服务器上不走的话**一张封面都没有,而命令全都正常** ——
		//   和「白名单没同步」长得一模一样,极难分辨。
		Client:           &http.Client{Timeout: fetchTimeout, Transport: tlspolicy.Transport()},
		MinFetchInterval: defaultMinFetchInterval,
		gate:             make(chan struct{}, fetchSlots),
		nextAllowed:      map[string]time.Time{},
		cooldown:         map[string]time.Time{},
		inflight:         map[string]*inflightCall{},
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/img", s.handleImg)
	mux.HandleFunc("/p/", s.handlePluginAsset)
	s.http = &http.Server{Handler: mux, ReadHeaderTimeout: 10 * time.Second}
	go func() {
		if err := s.http.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			// ponytail: 接上 core/log 之后写一条 error。现在静默退出,
			// 表现是「所有图都加载不出来」—— 所以这条日志不能一直欠着。
			_ = err
		}
	}()
	return s, nil
}

// Close 停服务。
func (s *Server) Close() error { return s.http.Close() }

// BaseURL 给宿主的前缀。
func (s *Server) BaseURL() string { return "http://" + s.Addr }

// Allow 把一个来源加进白名单。
//
// 登录成功 / 授权插件源时调。headers 是取图时要带的头(Emby 是 X-Emby-Token,
// 网盘可能是 Cookie + Referer)。
//
// ★ 白名单按 **origin** 存,不按完整 URL:同一台服务器的图片路径千变万化,
// 按 URL 存等于没有白名单。
func (s *Server) Allow(rawOrigin string, headers http.Header) {
	o, ok := originOf(rawOrigin)
	if !ok {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if headers == nil {
		headers = http.Header{}
	}
	s.allow[o] = headers
	if s.raw == nil {
		s.raw = map[string]bool{}
	}
	s.raw[o] = true
}

// Revoke 从白名单里去掉一个来源(登出 / 删账号 / 撤销插件授权时调)。
//
// ★ 这条不能忘:删了账号但白名单还留着,那个 origin 就成了永久的 SSRF 出口。
func (s *Server) Revoke(rawOrigin string) {
	o, ok := originOf(rawOrigin)
	if !ok {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.allow, o)
}

// lookup 查白名单。返回(要带的头, 命中没有)。
func (s *Server) lookup(rawURL string) (http.Header, bool) {
	o, ok := originOf(rawURL)
	if !ok {
		return nil, false
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	h, ok := s.allow[o]
	return h, ok
}

func (s *Server) isRaw(origin string) bool {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.raw[origin]
}

// originOf 取 scheme://host[:port]。
//
// ★ 只认 http/https。放行别的 scheme 等于把 file:// gopher:// 一起放行了,
// 那正是 SSRF 代理最经典的越权路径。
func originOf(raw string) (string, bool) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Host == "" {
		return "", false
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return "", false
	}
	return strings.ToLower(u.Scheme + "://" + u.Host), true
}

// PluginAssetDir 插件 id → 包解压目录;由插件宿主注入(本包不认识插件)。
var PluginAssetDir func(pluginID string) string

// PluginAssetURL 包内资源在数据通道上的地址(SPEC 4.1)。
// token 放路径段:这个地址会交给 <Image>、mpv、WebView,它们没法统一带请求头。
func (s *Server) PluginAssetURL(pluginID, p string) string {
	return s.BaseURL() + "/p/" + s.Token + "/" + pluginID + "/" + strings.TrimPrefix(p, "/")
}

// handlePluginAsset GET /p/<token>/<作者>/<名字>/<路径>
func (s *Server) handlePluginAsset(w http.ResponseWriter, r *http.Request) {
	parts := strings.SplitN(strings.TrimPrefix(r.URL.Path, "/p/"), "/", 4)
	if len(parts) < 4 || subtle.ConstantTimeCompare([]byte(parts[0]), []byte(s.Token)) != 1 || PluginAssetDir == nil {
		http.NotFound(w, r)
		return
	}
	root := PluginAssetDir(parts[1] + "/" + parts[2])
	if root == "" {
		http.NotFound(w, r)
		return
	}
	// ServeFile 拒绝含 .. 的路径;再把请求钉在包目录里
	clean := filepath.Join(root, filepath.FromSlash(path.Clean("/"+parts[3])))
	if !strings.HasPrefix(clean, root+string(filepath.Separator)) {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Access-Control-Allow-Origin", "*")
	http.ServeFile(w, r, clean)
}

// authed 校验 token。
//
// ★ 用 constant-time 比较:token 是本次启动随机生成的,
// 但没有理由把一个可被计时侧信道逐字节猜出来的比较留在这。
func (s *Server) authed(r *http.Request) bool {
	got := r.Header.Get("X-LP-Token")
	if got == "" {
		// 给 mpv 吃的路由才走 URL 参数。/img 是图片加载器在用,只认头。
		return false
	}
	return subtle.ConstantTimeCompare([]byte(got), []byte(s.Token)) == 1
}

// handleImg 图片代理:查缓存 → 回源 → 落缓存。
//
//	GET /img?src=<完整图片 URL>&w=<px>&h=<px>
func (s *Server) handleImg(w http.ResponseWriter, r *http.Request) {
	if !s.authed(r) {
		http.Error(w, "缺少或不正确的 X-LP-Token", http.StatusUnauthorized)
		return
	}
	q := r.URL.Query()
	src := q.Get("src")
	headers, ok := s.lookup(src)
	if !ok {
		// ★ 回 404 不回 403:不告诉调用方「这个地址存在但你没权限」。
		//   而且失败必须有状态码,**不能回 200 + 空体** —— 空体会被当成一张坏图,
		//   前端的 onError 也不触发,又一个「不报错,只是不显示」。
		http.Error(w, "src 不在白名单里", http.StatusNotFound)
		return
	}

	origin, _ := originOf(src)
	wq, hq := q.Get("w"), q.Get("h")
	if s.isRaw(origin) {
		wq, hq = "", ""
	}
	upstream, err := withSize(src, wq, hq)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}

	/* 缓存键用**带尺寸的上游 URL**。约定 src 里**不带凭据**(凭据在白名单登记的
	   headers 里)—— 否则重登一次 token 变了,整盘缓存就全废。 */
	key := upstream
	if b := imgcache.Get2L(key); b != nil {
		writeImage(w, b, true)
		return
	}

	// ★ 若该 origin 刚触发 429 风控冷却,立刻熔断回源(缓存命中上面已放行),避免继续撞墙。
	if rem := s.cooldownRemaining(origin); rem > 0 {
		secs := int(rem.Seconds())
		if secs < 1 {
			secs = 1
		}
		w.Header().Set("Retry-After", strconv.Itoa(secs))
		http.Error(w, fmt.Sprintf("上游限流冷却中,请 %d 秒后重试", secs), http.StatusTooManyRequests)
		return
	}

	b, err := s.fetchSingleflight(r.Context(), origin, key, upstream, headers)
	if err != nil {
		var uerr *upstreamStatusError
		if errors.As(err, &uerr) {
			switch uerr.status {
			case http.StatusNotFound, http.StatusGone:
				// ★ 透传 404/410:原本一律转 502 会让前端把「没有 Logo/Backdrop」当网络错误连重试 3 次,
				//   直接把无效请求数放大三倍。
				http.Error(w, uerr.Error(), http.StatusNotFound)
				return
			case http.StatusTooManyRequests:
				wait := s.recordCooldown(origin, uerr.retryAfter)
				secs := int(wait.Seconds())
				if secs < 1 {
					secs = 1
				}
				w.Header().Set("Retry-After", strconv.Itoa(secs))
				http.Error(w, uerr.Error(), http.StatusTooManyRequests)
				return
			}
		}
		if errors.Is(err, context.Canceled) {
			return
		}
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	writeImage(w, b, false)
}

func (s *Server) fetchSingleflight(
	reqCtx context.Context,
	origin, key, upstream string,
	headers http.Header,
) ([]byte, error) {
	s.inflightMu.Lock()
	if s.inflight == nil {
		s.inflight = map[string]*inflightCall{}
	}
	if existing, ok := s.inflight[key]; ok {
		s.inflightMu.Unlock()
		select {
		case <-existing.done:
			return existing.body, existing.err
		case <-reqCtx.Done():
			return nil, reqCtx.Err()
		}
	}
	call := &inflightCall{done: make(chan struct{})}
	s.inflight[key] = call
	s.inflightMu.Unlock()

	go func() {
		defer func() {
			s.inflightMu.Lock()
			delete(s.inflight, key)
			s.inflightMu.Unlock()
			close(call.done)
		}()

		// ★ 到这里才占名额 —— 缓存命中的那条路在上面已经 return 了,不排队。
		ctx, cancel := context.WithTimeout(context.Background(), fetchTimeout)
		defer cancel()

		select {
		case s.gate <- struct{}{}:
			defer func() { <-s.gate }()
		case <-ctx.Done():
			call.err = ctx.Err()
			return
		}

		// 拿名额后再复查一次缓存与冷却窗口,防止排队期间已有同键落盘或同源触发 429
		if b := imgcache.Get2L(key); b != nil {
			call.body = b
			return
		}
		if rem := s.cooldownRemaining(origin); rem > 0 {
			secs := int(rem.Seconds())
			if secs < 1 {
				secs = 1
			}
			call.err = &upstreamStatusError{
				status:     http.StatusTooManyRequests,
				retryAfter: strconv.Itoa(secs),
			}
			return
		}

		if err := s.paceOrigin(ctx, origin); err != nil {
			call.err = err
			return
		}

		b, err := s.fetch(ctx, upstream, headers)
		if err != nil {
			call.err = err
			return
		}
		imgcache.Put2L(key, b)
		call.body = b
	}()

	select {
	case <-call.done:
		return call.body, call.err
	case <-reqCtx.Done():
		return nil, reqCtx.Err()
	}
}

func (s *Server) cooldownRemaining(origin string) time.Duration {
	if origin == "" {
		return 0
	}
	var rem time.Duration
	s.paceMu.Lock()
	if until, ok := s.cooldown[origin]; ok {
		if r := time.Until(until); r > 0 {
			rem = r
		} else {
			delete(s.cooldown, origin)
		}
	}
	s.paceMu.Unlock()
	if shared := httpx.CooldownRemaining(origin); shared > rem {
		rem = shared
	}
	return rem
}

func (s *Server) recordCooldown(origin, retryAfter string) time.Duration {
	wait := parseRetryAfter(retryAfter)
	if origin == "" {
		return wait
	}
	httpx.RecordCooldown(origin, retryAfter, wait)
	until := time.Now().Add(wait)
	s.paceMu.Lock()
	if s.cooldown == nil {
		s.cooldown = map[string]time.Time{}
	}
	if prev, ok := s.cooldown[origin]; !ok || until.After(prev) {
		s.cooldown[origin] = until
	}
	s.paceMu.Unlock()
	return wait
}

func parseRetryAfter(h string) time.Duration {
	const defWait = 10 * time.Second
	h = strings.TrimSpace(h)
	if h == "" {
		return defWait
	}
	if secs, err := strconv.Atoi(h); err == nil && secs > 0 {
		d := time.Duration(secs) * time.Second
		if d < 5*time.Second {
			return 5 * time.Second
		}
		if d > 60*time.Second {
			return 60 * time.Second
		}
		return d
	}
	if t, err := http.ParseTime(h); err == nil {
		d := time.Until(t)
		if d < 5*time.Second {
			return 5 * time.Second
		}
		if d > 60*time.Second {
			return 60 * time.Second
		}
		return d
	}
	return defWait
}

func (s *Server) paceOrigin(ctx context.Context, origin string) error {
	interval := s.MinFetchInterval
	if interval <= 0 || origin == "" {
		return nil
	}
	s.paceMu.Lock()
	if s.nextAllowed == nil {
		s.nextAllowed = map[string]time.Time{}
	}
	now := time.Now()
	slot := s.nextAllowed[origin]
	if slot.Before(now) {
		slot = now
	}
	s.nextAllowed[origin] = slot.Add(interval)
	wait := slot.Sub(now)
	s.paceMu.Unlock()

	if wait <= 0 {
		return nil
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case <-timer.C:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (s *Server) fetch(ctx context.Context, u string, headers http.Header) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return nil, fmt.Errorf("请求构造失败: %w", err)
	}
	for k, vs := range headers {
		for _, v := range vs {
			req.Header.Add(k, v)
		}
	}
	// ★ 调用方没给就补 LinPlayer/{版本}:不设是 Go-http-client/1.1,按 UA 拉黑的服上封面 / Logo / 背景全 403
	if req.Header.Get("User-Agent") == "" {
		req.Header.Set("User-Agent", httpx.UA())
	}
	/* ★ 必须跟 301。实测某 fork 的 /Items/{id}/Images/Backdrop/0 会 **301 跳到静态文件**。
	   不跟跳只会拿到几十字节的 HTML,然后被 Sniff 判成 octet-stream ——
	   表现为「图不显示但也不报错」。Go 的 http.Client 默认就跟(最多 10 跳),
	   这里依赖那个默认值,别给它装一个拒绝跳转的 CheckRedirect。 */
	resp, err := s.Client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("取图失败: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, &upstreamStatusError{
			status:     resp.StatusCode,
			retryAfter: resp.Header.Get("Retry-After"),
		}
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, maxOneImage))
	if err != nil {
		return nil, fmt.Errorf("读图失败: %w", err)
	}
	if len(b) == 0 {
		return nil, errors.New("上游给了个空响应")
	}
	return b, nil
}

// withSize 把尺寸参数拼成上游认得的形状。
//
// ★ 只放行**纯数字**的 w/h,别把任意 query 拼给上游 —— src 已经过白名单了,
// 但 query 拼接仍是往别人服务器上构造请求,能收窄就收窄。
func withSize(src, w, h string) (string, error) {
	u, err := url.Parse(src)
	if err != nil {
		return "", fmt.Errorf("src 不是合法 URL: %w", err)
	}
	if !allDigits(w) && !allDigits(h) {
		// 不带尺寸就原样回源:重编码 query 会改坏数据源图床的签名地址
		return src, nil
	}
	q := u.Query()
	if allDigits(w) {
		q.Set("maxWidth", w)
	}
	if allDigits(h) {
		q.Set("maxHeight", h)
	}
	u.RawQuery = q.Encode()
	return u.String(), nil
}

func allDigits(s string) bool {
	if s == "" {
		return false
	}
	for _, c := range s {
		if c < '0' || c > '9' {
			return false
		}
	}
	return true
}

func writeImage(w http.ResponseWriter, b []byte, cached bool) {
	// ★ 按魔数嗅 MIME,**不信上游的 Content-Type**:反代经常把它抹成
	//   application/octet-stream,那样图片解码器不认,图就是不显示且不报错。
	w.Header().Set("Content-Type", imgcache.Sniff(b))
	w.Header().Set("Cache-Control", "public, max-age=604800")
	// 图片加载器可能在 WebView 里,跨源画进 canvas 取主色要这个头。
	// 没有它 getImageData 抛 SecurityError,表现是「渐变永远不出现」且被 try 吞掉。
	w.Header().Set("Access-Control-Allow-Origin", "*")
	// 自检用:分得清这一张是缓存给的还是回源拿的
	if cached {
		w.Header().Set("X-LP-Cache", "hit")
	} else {
		w.Header().Set("X-LP-Cache", "miss")
	}
	_, _ = w.Write(b)
}

// ---------------------------------------------------------------- 进程级单例

// def 是本进程那一个 localserve。ffi 层起完服务后 SetDefault 一次。
//
// ponytail: 用包级变量而不是把 *Server 一路传下去 —— 白名单的登记点散在
// 登录 / 插件授权 / 删账号好几处,穿参会把 *Server 塞进一堆和它无关的签名里。
// 本包同仓的 blocklist / config 也是这个形状。
var (
	defMu sync.RWMutex
	def   *Server
)

// SetDefault 由 ffi 层在起完服务后调一次。
func SetDefault(s *Server) {
	defMu.Lock()
	defer defMu.Unlock()
	def = s
}

// Default 取当前实例。服务没起来时返回 nil —— 调用方必须判。
func Default() *Server {
	defMu.RLock()
	defer defMu.RUnlock()
	return def
}

// AllowDefault 往当前实例的白名单里加一条。服务没起来时什么也不做。
func AllowDefault(origin string, headers http.Header) {
	if s := Default(); s != nil {
		s.Allow(origin, headers)
	}
}

// RevokeDefault 从当前实例的白名单里去掉一条。
func RevokeDefault(origin string) {
	if s := Default(); s != nil {
		s.Revoke(origin)
	}
}

// ReplaceAllowlist 整表重建白名单。
//
// ★ 为什么是**重建**而不是提供 Allow/Revoke 让调用方增量维护:
// 删账号 / 删线路时忘了 Revoke 的话,那个 origin 会永久留在白名单里 ——
// 一个长期存在、谁也不会再想起来的 SSRF 出口。让调用方每次把「现在应该有哪些」
// 完整报一遍,漏删这件事就不可能发生。
//
// 回调里调 add 逐条登记;回调返回后一次性换上。回调内不要再碰这个 Server。
func (s *Server) ReplaceAllowlist(fill func(add func(origin string, headers http.Header))) {
	next := map[string]http.Header{}
	fill(func(origin string, headers http.Header) {
		o, ok := originOf(origin)
		if !ok {
			return
		}
		if headers == nil {
			headers = http.Header{}
		}
		next[o] = headers
	})
	s.mu.Lock()
	defer s.mu.Unlock()
	s.allow = next
}
