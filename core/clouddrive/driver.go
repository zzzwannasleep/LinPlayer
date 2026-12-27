package clouddrive

import (
	"context"
	"net/http"

	"linplayer/core/clouddrive/drv"
	"linplayer/core/source"
)

// Re-export core driver types from drv so external packages only import core/clouddrive.
type (
	Driver             = drv.Driver
	DriverMeta         = drv.DriverMeta
	FileNode           = drv.FileNode
	Space              = drv.Space
	LoginResult        = drv.LoginResult
	QRStartResult      = drv.QRStartResult
	QRPollResult       = drv.QRPollResult
	SMSStartResult     = drv.SMSStartResult
	QRAuthDriver       = drv.QRAuthDriver
	PasswordAuthDriver = drv.PasswordAuthDriver
	SMSAuthDriver      = drv.SMSAuthDriver
	CookieAuthDriver   = drv.CookieAuthDriver
	TokenAuthDriver    = drv.TokenAuthDriver
	SpaceDriver        = drv.SpaceDriver
)

// Re-export sentinel errors & constants.
var (
	ErrRootOffline = drv.ErrRootOffline
	ErrRateLimited = drv.ErrRateLimited
	ErrCircuitOpen = drv.ErrCircuitOpen
	ErrAuthExpired = drv.ErrAuthExpired
)

const (
	LoginModeQR       = drv.LoginModeQR
	LoginModePassword = drv.LoginModePassword
	LoginModeSMS      = drv.LoginModeSMS
	LoginModeCookie   = drv.LoginModeCookie
	LoginModeToken    = drv.LoginModeToken
	LoginModeAnon     = drv.LoginModeAnon

	QRStatusWaiting   = drv.QRStatusWaiting
	QRStatusScanned   = drv.QRStatusScanned
	QRStatusConfirmed = drv.QRStatusConfirmed
	QRStatusExpired   = drv.QRStatusExpired
	QRStatusError     = drv.QRStatusError
)

// BackendAdapter bridges any clouddrive.Driver to source.Backend (and source.CredentialRotator).
type BackendAdapter struct {
	Driver Driver
}

// NewBackendAdapter wraps a Driver as a source.Backend.
func NewBackendAdapter(d Driver) *BackendAdapter {
	return &BackendAdapter{Driver: d}
}

func (a *BackendAdapter) Kind() source.Kind {
	return source.Kind(a.Driver.Kind())
}

func (a *BackendAdapter) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]source.Entry, error) {
	nodes, err := a.Driver.ListDir(ctx, c, s, dirID)
	if err != nil {
		return nil, err
	}
	out := make([]source.Entry, 0, len(nodes))
	for _, n := range nodes {
		out = append(out, n.ToSourceEntry())
	}
	source.SortEntries(out)
	return out, nil
}

func (a *BackendAdapter) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, e *source.Entry, qualityID string) (*source.ResolvedPlay, error) {
	node := FileNode{
		ID:   e.ID,
		Name: e.Name,
		Raw:  e.Raw,
	}
	if e.Size != nil {
		node.Size = *e.Size
	}
	return a.Driver.ResolvePlay(ctx, c, s, node, qualityID)
}

func (a *BackendAdapter) TakeRotatedCredentials(serverID string) map[string]string {
	if cr, ok := a.Driver.(source.CredentialRotator); ok {
		return cr.TakeRotatedCredentials(serverID)
	}
	return nil
}
