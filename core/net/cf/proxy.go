package cf

// 本地反代:监听 127.0.0.1:<随机端口>,把明文 HTTP 桥接成到**指定边缘 IP** 的 HTTPS。
//
// ★ Rust 侧那份是从 Dart 手写的 TLS 隧道 + 连接池 + chunked 解析一路收敛来的;
// Go 这边 `net/http` + `httputil.ReverseProxy` 把这些全带了 ——
// 钉 IP 只需换掉 Transport 的 DialContext,SNI 仍由 URL 的 host 决定。
// **别再手写一遍入站解析**:那是 Dart 时代的历史包袱,不是设计。

import (
	"context"
	"crypto/tls"
	"fmt"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// dynamicTransport 通过 atomic.Pointer[http.Transport] 无锁读取当前优选 IP 的底层 Transport，
// 彻底消除 UpdateIP 并发替换 ReverseProxy.Transport 带来的 Data Race。
type dynamicTransport struct {
	cur atomic.Pointer[http.Transport]
}

func (d *dynamicTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	return d.cur.Load().RoundTrip(req)
}

// Handle 一个跑着的反代。**Close 即停服。**
type Handle struct {
	Port int

	mu     sync.Mutex
	ip     string
	srv    *http.Server
	ln     net.Listener
	proxy  *httputil.ReverseProxy
	tr     *dynamicTransport
	closed atomic.Bool

	scheme, host  string
	upPort        int
	allowInsecure bool
}

// PinnedIP 当前钉的是哪个 IP。
func (h *Handle) PinnedIP() string {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.ip
}

// UpdateIP 切换优选 IP。**端口不变** —— 换端口就等于让所有已登记的改写全部作废。
//
// 切 IP 属低频(重测速之后),重建 Transport 的成本可忽略;
// 旧连接自然淘汰,不用去追。
func (h *Handle) UpdateIP(ip string) {
	h.mu.Lock()
	if h.ip == ip || ip == "" {
		h.mu.Unlock()
		return
	}
	h.ip = ip
	next := transportFor(ip, h.upPort, h.allowInsecure)
	old := h.tr.cur.Swap(next)
	h.mu.Unlock()
	if old != nil {
		go old.CloseIdleConnections()
	}
}

// Close 停服。
func (h *Handle) Close() {
	if h.closed.Swap(true) {
		return
	}
	_ = h.srv.Close()
	_ = h.ln.Close()
	if h.tr != nil {
		if cur := h.tr.cur.Load(); cur != nil {
			cur.CloseIdleConnections()
		}
	}
}

// shouldCloseConn 判定是否需要向客户端回 `Connection: close`。
//
// Emby API（JSON / 图片 / 204 / 304）保持回环 keep-alive 复用连接；
// 流媒体及带 Content-Range / Accept-Ranges / 206（或未知裸字节流）响应维持 Connection: close，
// 防止 mpv/ffmpeg 管线化 seek 到同一条 socket 引发黑屏卡死。
func shouldCloseConn(resp *http.Response) bool {
	ct := strings.ToLower(resp.Header.Get("Content-Type"))
	if strings.HasPrefix(ct, "application/json") ||
		strings.Contains(ct, "+json") ||
		strings.HasPrefix(ct, "image/") {
		return false
	}
	if resp.StatusCode == http.StatusNoContent || resp.StatusCode == http.StatusNotModified {
		return false
	}
	if resp.StatusCode == http.StatusPartialContent ||
		resp.Header.Get("Content-Range") != "" ||
		resp.Header.Get("Accept-Ranges") != "" ||
		strings.HasPrefix(ct, "video/") ||
		strings.HasPrefix(ct, "audio/") ||
		strings.HasPrefix(ct, "application/octet-stream") {
		return true
	}
	return true
}

// transportFor 把上游 host 的 DNS **钉到指定 IP**,而 TLS SNI / HTTP Host 仍是真实域名。
//
// ★ 这一句就是整套优选的全部技术内容:CF anycast 按 SNI + Host 调度回源,
// 连到哪个边缘 IP 都能正确回源。
//
// ★ Go 在 TLSClientConfig.ServerName 为空时会**用 URL 的 host 做 SNI** ——
// 所以这里千万别顺手把 ServerName 设成 IP,那样握手会被对端拒(或者更糟:
// 拿到一张通配证书然后回源到错的站点)。
func transportFor(ip string, port int, allowInsecure bool) *http.Transport {
	pinned := net.JoinHostPort(ip, fmt.Sprint(port))
	d := &net.Dialer{Timeout: 15 * time.Second, KeepAlive: 30 * time.Second}
	return &http.Transport{
		// 本地反代直连优选边缘 IP，不绕道系统/环境变量 HTTP 代理
		Proxy: nil,
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			// 忽略传进来的 addr(它是真实域名),一律连钉住的那个 IP
			return d.DialContext(ctx, network, pinned)
		},
		TLSClientConfig:     &tls.Config{InsecureSkipVerify: allowInsecure}, //nolint:gosec // 由账号的「允许自签名」开关控制
		MaxIdleConnsPerHost: 8,
		IdleConnTimeout:     90 * time.Second,
	}
}

// Start 起反代,返回句柄(本地基址 = http://127.0.0.1:<Port>)。
func Start(scheme, host string, port int, ip string, allowInsecure bool) (*Handle, error) {
	if ip == "" {
		return nil, fmt.Errorf("没有可用的优选 IP")
	}
	target := &url.URL{Scheme: scheme, Host: net.JoinHostPort(host, fmt.Sprint(port))}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("起本地反代失败: %w", err)
	}

	dt := &dynamicTransport{}
	dt.cur.Store(transportFor(ip, port, allowInsecure))

	rp := &httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(target)
			// ★ Host 必须是**真实域名**:CF 靠它调度回源,写成 127.0.0.1 直接 404/403
			r.Out.Host = target.Host
			/* ★ 不要转发 X-Forwarded-For:这是个**本机**反代,不是网关。
			   把用户的内网地址捅到公网上没有任何好处。 */
			r.Out.Header.Del("X-Forwarded-For")
		},
		Transport: dt,
		/* ★ 反代**忠实透传,不代客户端跟跳** —— 跟了的话客户端拿不到 302,
		   而 302 的落点(CDN 直链)恰恰是取流那条路要自己缓存的东西。 */
		ModifyResponse: func(resp *http.Response) error {
			/* ★★ 流媒体与分段响应必须显式 `Connection: close`，防止 mpv/ffmpeg
			   将 seek 的 Range 管线化发到同一条 socket 导致黑屏卡死；
			   Emby JSON / 图片 API 保留回环 keep-alive，不再破坏连接复用。 */
			if shouldCloseConn(resp) {
				resp.Header.Set("Connection", "close")
				resp.Close = true
			}
			return nil
		},
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			/* ★ 这里回的 502 **不代表签名链失效**。预取代理那边看到 5xx 会去重签,
			   而重签当然还是解析出同一个本地地址 —— 所以那边**不能**据此停用重签
			   (一次网关抖动把重签永久关掉,等片子真的播到签名过期时已经没人能换地址了)。 */
			w.Header().Set("Connection", "close")
			http.Error(w, "反代上游连不上: "+err.Error(), http.StatusBadGateway)
		},
	}

	h := &Handle{
		Port: ln.Addr().(*net.TCPAddr).Port,
		ip:   ip, ln: ln, proxy: rp, tr: dt,
		scheme: scheme, host: host, upPort: port, allowInsecure: allowInsecure,
	}
	h.srv = &http.Server{Handler: rp, ReadHeaderTimeout: 15 * time.Second}
	go func() { _ = h.srv.Serve(ln) }()
	return h, nil
}
