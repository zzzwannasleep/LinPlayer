package prefetch

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"sync"
	"time"

	"linplayer/core/httpx"
)

// relayBufPool 复用 32KB 流式透传缓冲，32 位低内存 Android TV 零磁盘缓存、零 4MB 分片池。
var relayBufPool = sync.Pool{
	New: func() any {
		b := make([]byte, 32*1024)
		return &b
	},
}

// StartStreamRelay 启动极轻量纯流式透传本地代理（无磁盘缓存、无 4MB 预取池，仅 32KB 缓冲）。
//
// 专供 32 位低内存 Android TV 在关闭多线程预取时使用：
//  1. 内存开销极低（单连接仅 32KB，避免 StartPassthrough 的 4MB 缓冲尖峰）；
//  2. 上游统一走 Go httpx.MediaTransport()，彻底解决 Android 9 系统根证书过期导致 ExoPlayer
//     直连 HTTPS 握手失败、以及 Mihomo SOCKS5 代理 / 反代 302 重定向在播放器原生网络栈失效的问题。
func StartStreamRelay(_ context.Context, upstreamURL string) (*Handle, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("流式透传监听失败: %w", err)
	}

	client := &http.Client{
		Transport: httpx.MediaTransport(),
		// 不设整段 Timeout（流媒体播放可持续数小时），连接/响应头超时由 Transport 兜底。
	}
	o := &origin{
		url:    upstreamURL,
		ua:     httpx.UA(),
		client: client,
	}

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
		req.Header.Set("User-Agent", o.ua)
		if rng := r.Header.Get("Range"); rng != "" {
			req.Header.Set("Range", rng)
		}
		if ir := r.Header.Get("If-Range"); ir != "" {
			req.Header.Set("If-Range", ir)
		}

		resp, err := client.Do(req)
		if err != nil {
			if r.Context().Err() == nil {
				http.Error(w, "upstream error: "+err.Error(), http.StatusBadGateway)
			}
			return
		}
		defer resp.Body.Close()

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
