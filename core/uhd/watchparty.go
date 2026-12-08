package uhd

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	xproxy "golang.org/x/net/proxy"
	"golang.org/x/net/websocket"

	"linplayer/core/bus"
	"linplayer/core/httpx"
	"linplayer/core/net/tlspolicy"
)

// WatchPartyManager 管理当前活跃的 UHD 同看 WebSocket 连接与房间快照。
type WatchPartyManager struct {
	mu            sync.Mutex
	conn          *websocket.Conn
	stopCh        chan struct{}
	snapshot      *WatchPartySnapshot
	apiBase       string
	token         string
	selfUserID    string
	clockOffsetMS int64
	mediaTitle    string
	mediaTitleKey string
}

var wpManager = &WatchPartyManager{}

// WatchParty 返回全局同看管理器。
func WatchParty() *WatchPartyManager { return wpManager }

// Snapshot 返回当前房间状态快照的拷贝（未在房间时为 nil）。
func (m *WatchPartyManager) Snapshot() *WatchPartySnapshot {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.snapshot == nil {
		return nil
	}
	cp := *m.snapshot
	if m.snapshot.Members != nil {
		cp.Members = append([]WatchPartyMember(nil), m.snapshot.Members...)
	}
	if m.snapshot.Media != nil {
		mm := *m.snapshot.Media
		cp.Media = &mm
	}
	return &cp
}

// Disconnect 关闭现有 WebSocket 连接并清空房间状态。
func (m *WatchPartyManager) Disconnect(reason string) {
	m.mu.Lock()
	conn := m.conn
	stop := m.stopCh
	m.conn = nil
	m.stopCh = nil
	if m.snapshot != nil {
		m.snapshot.Connected = false
		if reason != "" {
			m.snapshot.EndReason = reason
		}
	}
	snap := m.snapshot
	m.snapshot = nil
	m.mediaTitle = ""
	m.mediaTitleKey = ""
	m.mu.Unlock()

	if stop != nil {
		select {
		case <-stop:
		default:
			close(stop)
		}
	}
	if conn != nil {
		_ = conn.Close()
	}
	if snap != nil {
		bus.Emit("uhd.watchPartyState", snap, "")
	} else {
		bus.Emit("uhd.watchPartyState", map[string]any{"connected": false, "end_reason": reason}, "")
	}
}

// Connect 建立到 wss://<API_BASE>/api/v1/stream/watch-party-socket?room_id=<roomID> 的连接。
func (m *WatchPartyManager) Connect(apiBase, token, selfUserID, roomID, invite string) error {
	m.Disconnect("")

	wsURL, origin, err := buildWatchPartyWSURL(apiBase, roomID)
	if err != nil {
		return err
	}
	cfg, err := websocket.NewConfig(wsURL, origin)
	if err != nil {
		return fmt.Errorf("构造同看 WebSocket 配置失败: %w", err)
	}
	cfg.Header.Set("Authorization", token)
	cfg.Header.Set("User-Agent", httpx.UA())

	rawConn, err := dialWS(wsURL)
	if err != nil {
		return fmt.Errorf("连接同看实时通道失败: %w", err)
	}
	ws, err := websocket.NewClient(cfg, rawConn)
	if err != nil {
		_ = rawConn.Close()
		return fmt.Errorf("同看 WebSocket 握手失败: %w", err)
	}

	stopCh := make(chan struct{})
	initSnap := &WatchPartySnapshot{
		ID:         roomID,
		Invite:     invite,
		SelfUserID: selfUserID,
		Phase:      "preparing",
		Rate:       1.0,
		Connected:  true,
	}

	m.mu.Lock()
	m.conn = ws
	m.stopCh = stopCh
	m.apiBase = apiBase
	m.token = token
	m.selfUserID = selfUserID
	m.clockOffsetMS = 0
	m.mediaTitle = ""
	m.mediaTitleKey = ""
	m.snapshot = initSnap
	m.mu.Unlock()

	bus.Emit("uhd.watchPartyState", m.Snapshot(), "")

	go m.readLoop(ws, stopCh)
	go m.heartbeatLoop(ws, stopCh)
	return nil
}

// Send 发送客户端控制帧（playback / switch / status / heartbeat）。
// 若未显式传入 revision，自动补齐当前快照的最新 revision，避免 PARTY_STALE。
func (m *WatchPartyManager) Send(payload map[string]any) error {
	m.mu.Lock()
	ws := m.conn
	snap := m.snapshot
	m.mu.Unlock()
	if ws == nil {
		return errors.New("当前未连接同看房间")
	}
	if typ, _ := payload["type"].(string); typ == "playback" || typ == "switch" || typ == "status" {
		if _, ok := payload["revision"]; !ok && snap != nil && snap.Revision > 0 {
			payload["revision"] = snap.Revision
		}
	}
	b, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	return websocket.Message.Send(ws, string(b))
}

func (m *WatchPartyManager) heartbeatLoop(ws *websocket.Conn, stopCh chan struct{}) {
	// 首次立即发一次校时心跳，之后每 10 秒发送一次（符合 watch-party.md 规范）
	sendBeat := func() error {
		msg, _ := json.Marshal(map[string]any{
			"type":      "heartbeat",
			"client_ms": time.Now().UnixMilli(),
		})
		return websocket.Message.Send(ws, string(msg))
	}
	_ = sendBeat()

	ticker := time.NewTicker(10 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-stopCh:
			return
		case <-ticker.C:
			if err := sendBeat(); err != nil {
				return
			}
		}
	}
}

func (m *WatchPartyManager) readLoop(ws *websocket.Conn, stopCh chan struct{}) {
	defer func() {
		m.mu.Lock()
		stillSame := m.conn == ws
		if stillSame {
			m.conn = nil
			if m.snapshot != nil {
				m.snapshot.Connected = false
			}
		}
		m.mu.Unlock()
		_ = ws.Close()
	}()

	for {
		select {
		case <-stopCh:
			return
		default:
		}
		var text string
		if err := websocket.Message.Receive(ws, &text); err != nil {
			m.mu.Lock()
			same := m.conn == ws
			if same && m.snapshot != nil {
				m.snapshot.Connected = false
				m.snapshot.EndReason = "实时连接已断开"
			}
			snap := m.snapshot
			m.mu.Unlock()
			if same && snap != nil {
				bus.Emit("uhd.watchPartyState", snap, "")
			}
			return
		}
		m.handleServerMessage(text)
	}
}

func (m *WatchPartyManager) handleServerMessage(raw string) {
	var env struct {
		Type     string          `json:"type"`
		Room     json.RawMessage `json:"room"`
		Message  string          `json:"message"`
		Code     string          `json:"code"`
		Reason   string          `json:"reason"`
		ClientMS int64           `json:"client_ms"`
		ServerMS int64           `json:"server_ms"`
	}
	if json.Unmarshal([]byte(raw), &env) != nil {
		return
	}

	switch env.Type {
	case "snapshot", "ack":
		var snap WatchPartySnapshot
		src := []byte(raw)
		if len(env.Room) > 2 {
			src = env.Room
		}
		if err := json.Unmarshal(src, &snap); err != nil {
			bus.Emit("uhd.watchPartyError", map[string]any{
				"code":    "PARSE_ERR",
				"message": "解析同看房间快照失败: " + err.Error(),
			}, "")
			return
		}
		snap.Connected = true
		var needTitleFetch bool
		var mediaType, mediaID, apiBase, token string
		m.mu.Lock()
		if snap.ID == "" && m.snapshot != nil {
			snap.ID = m.snapshot.ID
		}
		if snap.Invite == "" && m.snapshot != nil {
			snap.Invite = m.snapshot.Invite
		}
		snap.SelfUserID = m.selfUserID
		snap.IsHost = m.selfUserID != "" && snap.HostID != "" && m.selfUserID == snap.HostID
		snap.ClockOffsetMS = m.clockOffsetMS
		if snap.Media != nil && snap.Media.ItemID != "" {
			key := snap.Media.ItemType + ":" + snap.Media.ItemID
			if key == m.mediaTitleKey && m.mediaTitle != "" {
				snap.MediaTitle = m.mediaTitle
			} else {
				needTitleFetch = true
				mediaType = snap.Media.ItemType
				mediaID = snap.Media.ItemID
				apiBase = m.apiBase
				token = m.token
			}
		}
		m.snapshot = &snap
		m.mu.Unlock()

		// 记住快照里媒体的类型，确保加入好友房间播放剧集分集时 ResolveStream 能直接命中
		if snap.Media != nil && snap.Media.ItemID != "" && defaultAdapter != nil {
			kind := "movie"
			if snap.Media.ItemType == "episode" {
				kind = "episode"
			}
			defaultAdapter.remember(snap.Media.ItemID, itemMeta{Kind: kind})
		}

		bus.Emit("uhd.watchPartyState", m.Snapshot(), "")

		if needTitleFetch && apiBase != "" && token != "" {
			go m.resolveMediaTitle(apiBase, token, mediaType, mediaID)
		}

	case "pong":
		if env.ClientMS > 0 && env.ServerMS > 0 {
			now := time.Now().UnixMilli()
			rtt := now - env.ClientMS
			if rtt < 0 {
				rtt = 0
			}
			offset := env.ServerMS - (env.ClientMS + rtt/2)
			m.mu.Lock()
			m.clockOffsetMS = offset
			if m.snapshot != nil {
				m.snapshot.ClockOffsetMS = offset
			}
			m.mu.Unlock()
		}

	case "closed":
		m.Disconnect("房主已解散房间")
	case "removed":
		m.Disconnect("已被移出房间或成员资格已过期")
	case "replaced":
		m.Disconnect("同一账号在其他端接入了此同看房间")
	case "error":
		msg := env.Message
		if msg == "" {
			msg = env.Code
		}
		bus.Emit("uhd.watchPartyError", map[string]any{
			"code":    env.Code,
			"message": msg,
		}, "")
	}
}

func (m *WatchPartyManager) resolveMediaTitle(apiBase, token, itemType, itemID string) {
	if defaultAdapter == nil || defaultAdapter.client == nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()

	var title string
	if itemType == "episode" {
		if ed, err := defaultAdapter.client.EpisodeDetail(ctx, apiBase, token, itemID); err == nil && ed != nil {
			if ed.Series.Title != "" {
				title = fmt.Sprintf("%s · S%dE%d", ed.Series.Title, ed.Season.SeasonNumber, ed.Episode.EpisodeNumber)
				if ed.Episode.Title != "" {
					title += " " + ed.Episode.Title
				}
			} else if ed.Episode.Title != "" {
				title = ed.Episode.Title
			}
		}
	} else {
		if md, err := defaultAdapter.client.MovieDetail(ctx, apiBase, token, itemID); err == nil && md != nil {
			title = md.Title
		}
	}
	if title == "" {
		return
	}

	key := itemType + ":" + itemID
	m.mu.Lock()
	m.mediaTitleKey = key
	m.mediaTitle = title
	changed := false
	if m.snapshot != nil && m.snapshot.Media != nil && m.snapshot.Media.ItemID == itemID {
		m.snapshot.MediaTitle = title
		changed = true
	}
	m.mu.Unlock()
	if changed {
		bus.Emit("uhd.watchPartyState", m.Snapshot(), "")
	}
}

func buildWatchPartyWSURL(apiBase, roomID string) (wsURL, origin string, err error) {
	u, err := url.Parse(strings.TrimRight(strings.TrimSpace(apiBase), "/"))
	if err != nil || u.Host == "" {
		return "", "", errors.New("无效的 API_BASE")
	}
	origin = u.Scheme + "://" + u.Host
	switch strings.ToLower(u.Scheme) {
	case "https":
		u.Scheme = "wss"
	case "http":
		u.Scheme = "ws"
	default:
		return "", "", fmt.Errorf("不支持的协议: %s", u.Scheme)
	}
	u.Path = "/api/v1/stream/watch-party-socket"
	q := u.Query()
	q.Set("room_id", roomID)
	u.RawQuery = q.Encode()
	return u.String(), origin, nil
}

// dialWS 复用全局 httpx 代理设置（支持 HTTP CONNECT / SOCKS5 / 直连）并遵循 tlspolicy。
func dialWS(wsURL string) (net.Conn, error) {
	u, err := url.Parse(wsURL)
	if err != nil {
		return nil, err
	}
	hostPort := u.Host
	if !strings.Contains(hostPort, ":") {
		if u.Scheme == "wss" {
			hostPort += ":443"
		} else {
			hostPort += ":80"
		}
	}

	rawConn, err := dialTCPWithProxy(hostPort)
	if err != nil {
		return nil, err
	}
	if u.Scheme == "wss" {
		insecure := tlspolicy.AllowsHost(u.Host)
		tlsConn := tls.Client(rawConn, &tls.Config{
			ServerName:         u.Hostname(),
			InsecureSkipVerify: insecure, //nolint:gosec // 仅放行用户在账号里显式勾选的自签名主机
		})
		_ = tlsConn.SetDeadline(time.Now().Add(12 * time.Second))
		if err := tlsConn.Handshake(); err != nil {
			_ = rawConn.Close()
			return nil, err
		}
		_ = tlsConn.SetDeadline(time.Time{})
		return tlsConn, nil
	}
	return rawConn, nil
}

func dialTCPWithProxy(targetHostPort string) (net.Conn, error) {
	baseDialer := &net.Dialer{Timeout: 12 * time.Second, KeepAlive: 30 * time.Second}
	rawProxy := strings.TrimSpace(httpx.ProxyURL())
	if rawProxy == "" || httpx.IsLoopbackURL(targetHostPort) {
		return baseDialer.Dial("tcp", targetHostPort)
	}
	pu, err := url.Parse(rawProxy)
	if err != nil || pu.Host == "" {
		return baseDialer.Dial("tcp", targetHostPort)
	}
	switch strings.ToLower(pu.Scheme) {
	case "socks5", "socks5h":
		d, err := xproxy.FromURL(pu, baseDialer)
		if err != nil {
			return nil, fmt.Errorf("初始化 SOCKS 代理失败: %w", err)
		}
		return d.Dial("tcp", targetHostPort)
	case "http", "https":
		proxyAddr := pu.Host
		if !strings.Contains(proxyAddr, ":") {
			if strings.EqualFold(pu.Scheme, "https") {
				proxyAddr += ":443"
			} else {
				proxyAddr += ":80"
			}
		}
		var pconn net.Conn
		if strings.EqualFold(pu.Scheme, "https") {
			pconn, err = tls.DialWithDialer(baseDialer, "tcp", proxyAddr, &tls.Config{
				ServerName: pu.Hostname(),
			})
		} else {
			pconn, err = baseDialer.Dial("tcp", proxyAddr)
		}
		if err != nil {
			return nil, fmt.Errorf("连接 HTTP 代理失败: %w", err)
		}
		req := &http.Request{
			Method: http.MethodConnect,
			URL:    &url.URL{Opaque: targetHostPort},
			Host:   targetHostPort,
			Header: make(http.Header),
		}
		if pu.User != nil {
			pw, _ := pu.User.Password()
			cred := base64.StdEncoding.EncodeToString([]byte(pu.User.Username() + ":" + pw))
			req.Header.Set("Proxy-Authorization", "Basic "+cred)
		}
		_ = pconn.SetDeadline(time.Now().Add(12 * time.Second))
		if err := req.Write(pconn); err != nil {
			_ = pconn.Close()
			return nil, fmt.Errorf("发送代理 CONNECT 失败: %w", err)
		}
		br := bufio.NewReader(pconn)
		resp, err := http.ReadResponse(br, req)
		if err != nil {
			_ = pconn.Close()
			return nil, fmt.Errorf("读取代理 CONNECT 响应失败: %w", err)
		}
		_ = resp.Body.Close()
		_ = pconn.SetDeadline(time.Time{})
		if resp.StatusCode != http.StatusOK {
			_ = pconn.Close()
			return nil, fmt.Errorf("代理拒绝 CONNECT（HTTP %d）", resp.StatusCode)
		}
		return pconn, nil
	default:
		return baseDialer.Dial("tcp", targetHostPort)
	}
}
