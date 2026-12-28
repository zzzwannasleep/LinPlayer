package prefetch

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"sort"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/httpx"
)

// relayBufPool 复用 32KB 流式透传缓冲，32 位低内存 Android TV 零磁盘缓存、零 4MB 分片池。
var relayBufPool = sync.Pool{
	New: func() any {
		b := make([]byte, 32*1024)
		return &b
	},
}

// relaySafeQueryKeys 允许在诊断日志中保留值的非敏感 query 参数名（小写）。
// 其余所有参数（如 api_key、token、sign、k、t、X-Amz-Signature 等）的值一律替换为 "***"。
var relaySafeQueryKeys = map[string]bool{
	"static":              true,
	"mediasourceid":       true,
	"container":           true,
	"playsessionid":       true,
	"audiostreamindex":    true,
	"subtitlestreamindex": true,
	"videostreamindex":    true,
}

// redactEmbeddedHost 脱敏通用反代路径中可能嵌套的 http(s)://<host>/...，避免泄露上游域名。
func redactEmbeddedHost(p string) string {
	lp := strings.ToLower(p)
	for _, scheme := range []string{"https://", "http://"} {
		idx := strings.Index(lp, scheme)
		if idx < 0 {
			continue
		}
		hostStart := idx + len(scheme)
		rest := p[hostStart:]
		slash := strings.IndexByte(rest, '/')
		if slash < 0 {
			return p[:hostStart] + "<host>"
		}
		p = p[:hostStart] + "<host>" + rest[slash:]
		lp = strings.ToLower(p)
	}
	return p
}

// redactRelayURL 生成用于诊断日志的脱敏路径：剥离 scheme 与 host，掩盖敏感 query 参数值。
func redactRelayURL(raw string) string {
	u, err := url.Parse(raw)
	if err != nil {
		return "<invalid-url>"
	}
	p := u.Path
	if p == "" {
		p = "/"
	}
	p = redactEmbeddedHost(p)
	if u.RawQuery == "" {
		return p
	}
	q := u.Query()
	keys := make([]string, 0, len(q))
	for k := range q {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	parts := make([]string, 0, len(keys))
	for _, k := range keys {
		if relaySafeQueryKeys[strings.ToLower(k)] {
			v := q.Get(k)
			if len(v) > 48 {
				v = v[:48] + "..."
			}
			parts = append(parts, k+"="+v)
		} else {
			parts = append(parts, k+"=***")
		}
	}
	return p + "?" + strings.Join(parts, "&")
}

// redactRelayErr 剥离 *url.Error 中携带的完整上游 URL（含域名与 api_key），只保留底层错误文本。
func redactRelayErr(err error) string {
	if err == nil {
		return ""
	}
	var ue *url.Error
	if errors.As(err, &ue) && ue.Err != nil {
		return ue.Op + ": " + ue.Err.Error()
	}
	return err.Error()
}

// relayLogDeduper 针对同一透传句柄的重复错误做轻量限频，避免播放器连续重试时刷屏。
type relayLogDeduper struct {
	mu   sync.Mutex
	seen map[string]time.Time
}

func (d *relayLogDeduper) allow(key string, cooldown time.Duration) bool {
	now := time.Now()
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.seen == nil {
		d.seen = make(map[string]time.Time, 8)
	}
	if last, ok := d.seen[key]; ok && now.Sub(last) < cooldown {
		return false
	}
	if len(d.seen) >= 32 {
		for k, t := range d.seen {
			if now.Sub(t) >= cooldown {
				delete(d.seen, k)
			}
		}
	}
	d.seen[key] = now
	return true
}

const relayLogCooldown = 5 * time.Second

// relayLogf 默认走 bus.Logf，单测可替换以断言脱敏日志输出。
var relayLogf = bus.Logf

// StartStreamRelay 启动极轻量纯流式透传本地代理（无磁盘缓存、无 4MB 预取池，仅 32KB 缓冲）。
//
// 专供 32 位低内存 Android TV 在关闭多线程预取时使用：
//  1. 内存开销极低（单连接仅 32KB，避免 StartPassthrough 的 4MB 缓冲尖峰）；
//  2. 上游统一走 Go httpx.MediaTransport()，彻底解决 Android 9 系统根证书过期导致 ExoPlayer
//     直连 HTTPS 握手失败、以及 Mihomo SOCKS5 代理 / 反代 302 重定向在播放器原生网络栈失效的问题。
func StartStreamRelay(ctx context.Context, upstreamURL string) (*Handle, error) {
	return StartStreamRelayWithHeaders(ctx, upstreamURL, nil)
}

// StartStreamRelayWithHeaders 同 StartStreamRelay，但会在转发每个上游 Range 请求及重定向时
// 自动附加自定义 HTTP 头（如网盘直链必需的 Cookie / Referer / User-Agent / Authorization），
// 让 mpv / ExoPlayer 只需请求本机 127.0.0.1 短地址，彻底避开 libavformat 超长 Cookie/URL 挂死与逗号截断。
func StartStreamRelayWithHeaders(_ context.Context, upstreamURL string, headers map[string]string) (*Handle, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("流式透传监听失败: %w", err)
	}

	hdrCopy := make(map[string]string, len(headers))
	hasCustomUA := false
	for k, v := range headers {
		k = strings.TrimSpace(k)
		if k == "" || v == "" {
			continue
		}
		if strings.EqualFold(k, "User-Agent") {
			hasCustomUA = true
		}
		hdrCopy[k] = v
	}
	defaultUA := httpx.UA()

	applyHeaders := func(req *http.Request) {
		if !hasCustomUA {
			req.Header.Set("User-Agent", defaultUA)
		}
		for k, v := range hdrCopy {
			req.Header.Set(k, v)
		}
	}

	client := &http.Client{
		Transport: httpx.MediaTransport(),
		// 不设整段 Timeout（流媒体播放可持续数小时），连接/响应头超时由 Transport 兜底。
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= 10 {
				return errors.New("stopped after 10 redirects")
			}
			applyHeaders(req)
			return nil
		},
	}
	o := &origin{
		url:    upstreamURL,
		ua:     defaultUA,
		client: client,
	}

	origParsed, _ := url.Parse(upstreamURL)
	redactedReq := redactRelayURL(upstreamURL)
	var deduper relayLogDeduper

	mux := http.NewServeMux()
	mux.HandleFunc("/stream", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		req, err := http.NewRequestWithContext(r.Context(), r.Method, upstreamURL, nil)
		if err != nil {
			http.Error(w, "invalid upstream url", http.StatusBadGateway)
			return
		}
		applyHeaders(req)
		rng := r.Header.Get("Range")
		if rng != "" {
			req.Header.Set("Range", rng)
		}
		if ir := r.Header.Get("If-Range"); ir != "" {
			req.Header.Set("If-Range", ir)
		}

		resp, err := client.Do(req)
		if err != nil {
			if r.Context().Err() == nil {
				errMsg := redactRelayErr(err)
				if deduper.allow("err|"+r.Method+"|"+errMsg, relayLogCooldown) {
					relayLogf("warn", "流式透传上游请求失败: method=%s range=%q req=%s err=%s",
						r.Method, rng, redactedReq, errMsg)
				}
				http.Error(w, "upstream error: "+errMsg, http.StatusBadGateway)
			}
			return
		}
		defer resp.Body.Close()

		if resp.StatusCode >= 400 {
			finalStr := ""
			redirected := false
			crossHost := false
			if resp.Request != nil && resp.Request.URL != nil {
				finalURL := resp.Request.URL
				if origParsed == nil || finalURL.String() != origParsed.String() {
					redirected = true
					if origParsed != nil && !strings.EqualFold(finalURL.Host, origParsed.Host) {
						crossHost = true
					}
					finalStr = redactRelayURL(finalURL.String())
				}
			}
			logKey := fmt.Sprintf("http|%d|%s|%s", resp.StatusCode, r.Method, finalStr)
			if deduper.allow(logKey, relayLogCooldown) {
				if redirected {
					relayLogf("warn", "流式透传上游异常: HTTP %d method=%s range=%q req=%s redirected=true cross_host=%t final=%s",
						resp.StatusCode, r.Method, rng, redactedReq, crossHost, finalStr)
				} else {
					relayLogf("warn", "流式透传上游异常: HTTP %d method=%s range=%q req=%s",
						resp.StatusCode, r.Method, rng, redactedReq)
				}
			}
		}

		dst := w.Header()
		for _, k := range []string{
			"Content-Type",
			"Content-Length",
			"Content-Range",
			"Accept-Ranges",
			"ETag",
			"Last-Modified",
		} {
			if v := resp.Header.Get(k); v != "" {
				dst.Set(k, v)
			}
		}
		w.WriteHeader(resp.StatusCode)
		if r.Method == http.MethodHead {
			return
		}

		bp := relayBufPool.Get().(*[]byte)
		defer relayBufPool.Put(bp)
		_, _ = io.CopyBuffer(w, resp.Body, *bp)
	})

	srv := &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}
	go func() {
		_ = srv.Serve(ln)
	}()

	return &Handle{
		URL:      "http://" + ln.Addr().String() + "/stream",
		origin:   o,
		ln:       ln,
		relaySrv: srv,
	}, nil
}
