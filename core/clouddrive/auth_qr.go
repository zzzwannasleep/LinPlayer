package clouddrive

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"net/http"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/httpx"
)

type qrSession struct {
	id        string
	kind      string
	driver    QRAuthDriver
	state     map[string]string
	expiresAt time.Time
	createdAt time.Time
}

// QRStartResponse is the payload returned by clouddrive.startQR.
type QRStartResponse struct {
	SessionID   string `json:"session_id"`
	QRURL       string `json:"qr_url"`
	QRPNGBase64 string `json:"qr_png_base64"`
	ExpiresIn   int    `json:"expires_in"`
	Tip         string `json:"tip"`
}

// QRPollResponse is the payload returned by clouddrive.pollQR.
type QRPollResponse struct {
	Status  string          `json:"status"`
	Account *AccountSummary `json:"account,omitempty"`
	Message string          `json:"message,omitempty"`
}

// QRManager manages active QR login sessions across all drivers with automatic expiry cleanup.
type QRManager struct {
	mu       sync.Mutex
	sessions map[string]*qrSession
	stopCh   chan struct{}
	once     sync.Once
	saveFn   func(kind string, res *LoginResult) (*AccountSummary, error)
}

var defaultQRManager = NewQRManager()

// NewQRManager creates a QR session manager and starts its background expiry cleanup goroutine.
func NewQRManager() *QRManager {
	m := &QRManager{
		sessions: map[string]*qrSession{},
		stopCh:   make(chan struct{}),
		saveFn:   SaveLoginAccount,
	}
	go m.cleanupLoop()
	return m
}

// Close stops the background cleanup goroutine.
func (m *QRManager) Close() {
	m.once.Do(func() { close(m.stopCh) })
}

func (m *QRManager) cleanupLoop() {
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-m.stopCh:
			return
		case now := <-ticker.C:
			m.mu.Lock()
			for id, s := range m.sessions {
				if now.After(s.expiresAt) {
					delete(m.sessions, id)
				}
			}
			m.mu.Unlock()
		}
	}
}

// Start initiates a QR login session for kind and returns the QR URL + PNG base64.
func (m *QRManager) Start(ctx context.Context, c *http.Client, kind, qrClient string) (*QRStartResponse, error) {
	d, ok := GetDriver(kind)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "不支持的网盘类型: %s", kind)
	}
	qd, ok := d.(QRAuthDriver)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "该网盘不支持扫码登录: %s", kind)
	}
	if c == nil {
		c = httpx.Client()
	}

	res, err := qd.StartQR(ctx, c, qrClient)
	if err != nil {
		return nil, err
	}
	if res == nil || res.QRURL == "" {
		return nil, bus.NewErr(bus.EUpstream, "获取二维码失败: 空二维码地址")
	}

	pngB64, err := EncodeQRPNGBase64(res.QRURL, 6)
	if err != nil {
		return nil, fmt.Errorf("encode qr png failed: %w", err)
	}

	expiresIn := res.ExpiresIn
	if expiresIn <= 0 {
		expiresIn = 300
	}
	sid := randomSessionID()
	now := time.Now()
	st := map[string]string{}
	for k, v := range res.State {
		st[k] = v
	}

	m.mu.Lock()
	m.sessions[sid] = &qrSession{
		id:        sid,
		kind:      kind,
		driver:    qd,
		state:     st,
		expiresAt: now.Add(time.Duration(expiresIn) * time.Second),
		createdAt: now,
	}
	m.mu.Unlock()

	return &QRStartResponse{
		SessionID:   sid,
		QRURL:       res.QRURL,
		QRPNGBase64: pngB64,
		ExpiresIn:   expiresIn,
		Tip:         res.Tip,
	}, nil
}

// Poll checks the status of an active QR session; on confirmation, it saves the account and removes the session.
func (m *QRManager) Poll(ctx context.Context, c *http.Client, sessionID string) (*QRPollResponse, error) {
	m.mu.Lock()
	sess, ok := m.sessions[sessionID]
	if !ok {
		m.mu.Unlock()
		return &QRPollResponse{Status: QRStatusExpired, Message: "扫码会话不存在或已过期"}, nil
	}
	if time.Now().After(sess.expiresAt) {
		delete(m.sessions, sessionID)
		m.mu.Unlock()
		return &QRPollResponse{Status: QRStatusExpired, Message: "二维码已过期，请刷新重试"}, nil
	}
	stateCopy := map[string]string{}
	for k, v := range sess.state {
		stateCopy[k] = v
	}
	m.mu.Unlock()

	if c == nil {
		c = httpx.Client()
	}
	res, err := sess.driver.PollQR(ctx, c, stateCopy)
	if err != nil {
		return &QRPollResponse{Status: QRStatusError, Message: err.Error()}, nil
	}
	if res == nil {
		return &QRPollResponse{Status: QRStatusWaiting}, nil
	}

	switch res.Status {
	case QRStatusConfirmed:
		m.mu.Lock()
		delete(m.sessions, sessionID)
		m.mu.Unlock()
		if res.Login == nil {
			return &QRPollResponse{Status: QRStatusError, Message: "扫码确认成功但缺少凭据"}, nil
		}
		acc, err := m.saveFn(sess.kind, res.Login)
		if err != nil {
			return &QRPollResponse{Status: QRStatusError, Message: err.Error()}, nil
		}
		return &QRPollResponse{
			Status:  QRStatusConfirmed,
			Account: acc,
			Message: res.Message,
		}, nil
	case QRStatusExpired, QRStatusError:
		m.mu.Lock()
		delete(m.sessions, sessionID)
		m.mu.Unlock()
		return &QRPollResponse{Status: res.Status, Message: res.Message}, nil
	default:
		return &QRPollResponse{Status: res.Status, Message: res.Message}, nil
	}
}

// Cancel deletes an active QR session.
func (m *QRManager) Cancel(sessionID string) {
	m.mu.Lock()
	delete(m.sessions, sessionID)
	m.mu.Unlock()
}

func randomSessionID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	return hex.EncodeToString(b[:])
}
