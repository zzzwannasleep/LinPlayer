package clouddrive

import "linplayer/core/clouddrive/drv"

// DefaultAuthProxyBase is the default OpenList authentication proxy site.
const DefaultAuthProxyBase = drv.DefaultAuthProxyBase

// Re-export AuthProxy types and constructor.
type (
	AuthProxy      = drv.AuthProxy
	AuthProxyToken = drv.AuthProxyToken
)

// NewAuthProxy creates a client for the OpenList auth proxy (default https://api.oplist.org).
func NewAuthProxy(baseURL string) *AuthProxy {
	return drv.NewAuthProxy(baseURL)
}
