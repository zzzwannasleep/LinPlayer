package drv

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"time"

	"linplayer/core/source"
)

// Sentinel errors for cloud drive operations and MediaFS bridging.
var (
	ErrRootOffline = errors.New("clouddrive: root offline or unreachable")
	ErrRateLimited = errors.New("clouddrive: rate limited by upstream")
	ErrCircuitOpen = errors.New("clouddrive: circuit breaker open due to upstream throttling")
	ErrAuthExpired = errors.New("clouddrive: authentication expired")
)

// LoginMode enumerates supported login methods for a cloud drive driver.
const (
	LoginModeQR       = "qr"
	LoginModePassword = "password"
	LoginModeSMS      = "sms"
	LoginModeCookie   = "cookie"
	LoginModeToken    = "token"
	LoginModeAnon     = "anonymous"
)

// QRStatus enumerates the unified QR login session states.
const (
	QRStatusWaiting   = "waiting"
	QRStatusScanned   = "scanned"
	QRStatusConfirmed = "confirmed"
	QRStatusExpired   = "expired"
	QRStatusError     = "error"
)

// DriverMeta describes a cloud drive driver's capabilities for UI & scheduler.
type DriverMeta struct {
	Kind               string        `json:"kind"`
	Name               string        `json:"name"`
	LoginModes         []string      `json:"login_modes"`
	QRClients          []string      `json:"qr_clients,omitempty"`
	SupportsSpaces     bool          `json:"supports_spaces"`
	DefaultSafeThreads int           `json:"default_safe_threads"`
	DefaultMinDelay    time.Duration `json:"default_min_delay_ns"`
	DefaultMinDelayMs  int64         `json:"default_min_delay_ms"`
	MaxQPS             float64       `json:"max_qps,omitempty"`
	SupportsSubtitle   bool          `json:"supports_subtitle"`
}

// FileNode is the MediaFS-compatible directory entry returned by cloud drivers.
type FileNode struct {
	ID       string          `json:"id"`
	Name     string          `json:"name"`
	RelPath  string          `json:"rel_path"`
	IsDir    bool            `json:"is_dir"`
	Size     int64           `json:"size"`
	ModTime  int64           `json:"mod_time"`
	ETag     string          `json:"etag,omitempty"`
	ParentID string          `json:"parent_id,omitempty"`
	ThumbURL string          `json:"thumb_url,omitempty"`
	Raw      json.RawMessage `json:"raw,omitempty"`
}

// ToSourceEntry converts a FileNode into a source.Entry for source.Backend compatibility.
func (n FileNode) ToSourceEntry() source.Entry {
	var sz *int64
	if !n.IsDir && n.Size >= 0 {
		v := n.Size
		sz = &v
	}
	var thumb *string
	if n.ThumbURL != "" {
		v := n.ThumbURL
		thumb = &v
	}
	return source.Entry{
		ID:       n.ID,
		Name:     n.Name,
		IsDir:    n.IsDir,
		IsVideo:  !n.IsDir && source.IsVideoFileName(n.Name),
		Size:     sz,
		ThumbURL: thumb,
		Raw:      n.Raw,
	}
}

// Space represents a selectable storage space (e.g. personal vs family cloud, resource vs backup drive).
type Space struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Type string `json:"type"`
}

// LoginResult is returned by authentication methods upon successful login.
type LoginResult struct {
	ServerID string            `json:"server_id"`
	BaseURL  string            `json:"base_url,omitempty"`
	Name     string            `json:"name"`
	UserName string            `json:"user_name"`
	UserID   string            `json:"user_id,omitempty"`
	Token    string            `json:"token,omitempty"`
	Password string            `json:"password,omitempty"`
	Extra    map[string]string `json:"extra,omitempty"`
}

// QRStartResult is returned by a driver when starting a QR login session.
type QRStartResult struct {
	QRURL     string            `json:"qr_url"`
	ExpiresIn int               `json:"expires_in"`
	Tip       string            `json:"tip"`
	State     map[string]string `json:"state,omitempty"`
}

// QRPollResult is returned by a driver when polling a QR login session.
type QRPollResult struct {
	Status  string       `json:"status"`
	Message string       `json:"message,omitempty"`
	Login   *LoginResult `json:"login,omitempty"`
}

// SMSStartResult is returned by a driver when sending an SMS verification code.
type SMSStartResult struct {
	SessionID    string            `json:"session_id"`
	CooldownSecs int               `json:"cooldown_secs"`
	State        map[string]string `json:"state,omitempty"`
}

// Driver is the core read-only cloud drive interface.
type Driver interface {
	Kind() string
	Meta() DriverMeta

	// ProbeRoot checks whether the root directory / credentials are reachable.
	// Returns ErrRootOffline or source.Auth(...) when unreachable or unauthorized.
	ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error

	// ListDir lists direct children of dirID (empty string means root).
	// Strictly read-only: must never resolve play URLs or read file bytes.
	ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]FileNode, error)

	// ResolvePlay resolves a playable direct URL and required HTTP headers for playback.
	ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node FileNode, qualityID string) (*source.ResolvedPlay, error)
}

// QRAuthDriver is implemented by drivers supporting QR code login.
type QRAuthDriver interface {
	StartQR(ctx context.Context, c *http.Client, qrClient string) (*QRStartResult, error)
	PollQR(ctx context.Context, c *http.Client, state map[string]string) (*QRPollResult, error)
}

// PasswordAuthDriver is implemented by drivers supporting username/password (or anonymous) login.
type PasswordAuthDriver interface {
	LoginPassword(ctx context.Context, c *http.Client, baseURL, username, password string, extra map[string]string) (*LoginResult, error)
}

// SMSAuthDriver is implemented by drivers supporting SMS verification code login.
type SMSAuthDriver interface {
	SendSMS(ctx context.Context, c *http.Client, phone string) (*SMSStartResult, error)
	LoginSMS(ctx context.Context, c *http.Client, sessionID, phone, code string, state map[string]string) (*LoginResult, error)
}

// CookieAuthDriver is implemented by drivers supporting Cookie / Authorization header login.
type CookieAuthDriver interface {
	LoginCookie(ctx context.Context, c *http.Client, cookie, name string, extra map[string]string) (*LoginResult, error)
}

// TokenAuthDriver is implemented by drivers supporting refresh_token / auth proxy login.
type TokenAuthDriver interface {
	LoginToken(ctx context.Context, c *http.Client, refreshToken, authProxyBase, name string) (*LoginResult, error)
}

// SpaceDriver is implemented by drivers supporting multiple spaces (personal/family, resource/backup).
type SpaceDriver interface {
	ListSpaces(ctx context.Context, c *http.Client, s *source.Server) ([]Space, error)
	SetSpace(ctx context.Context, s *source.Server, spaceID string) (map[string]string, error)
}
