package clouddrive

import (
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"sync"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/source"
)

var (
	regMu       sync.RWMutex
	drivers     = map[string]Driver{}
	driverOrder = []string{}
)

// Register registers a cloud drive driver in the clouddrive registry and bridges it into source.Register.
func Register(d Driver) {
	if d == nil {
		return
	}
	kind := d.Kind()
	regMu.Lock()
	if _, exists := drivers[kind]; !exists {
		driverOrder = append(driverOrder, kind)
	}
	drivers[kind] = d
	regMu.Unlock()

	source.Register(NewBackendAdapter(d))
}

// GetDriver returns a registered driver by kind.
func GetDriver(kind string) (Driver, bool) {
	regMu.RLock()
	defer regMu.RUnlock()
	d, ok := drivers[kind]
	return d, ok
}

// AllDrivers returns all registered cloud drive drivers in deterministic order.
func AllDrivers() []Driver {
	regMu.RLock()
	defer regMu.RUnlock()
	out := make([]Driver, 0, len(driverOrder))
	for _, k := range driverOrder {
		if d, ok := drivers[k]; ok {
			out = append(out, d)
		}
	}
	return out
}

// DriverMetas returns metadata for all registered drivers in deterministic order.
func DriverMetas() []DriverMeta {
	ds := AllDrivers()
	out := make([]DriverMeta, 0, len(ds))
	for _, d := range ds {
		out = append(out, d.Meta())
	}
	return out
}

// ---------------------------------------------------------------------------
// AccountStore helpers (config.Account persistence for cloud drive sources)
// ---------------------------------------------------------------------------

// AccountSummary is returned to frontends when a cloud drive account is created or updated.
type AccountSummary struct {
	ServerID   string `json:"server_id"`
	Name       string `json:"name"`
	UserName   string `json:"user_name"`
	SourceKind string `json:"source_kind"`
}

// SaveLoginAccount upserts a cloud drive LoginResult into config.Current() and saves atomically.
func SaveLoginAccount(kind string, res *LoginResult) (*AccountSummary, error) {
	if res == nil {
		return nil, fmt.Errorf("nil login result")
	}
	serverID := strings.TrimSpace(res.ServerID)
	if serverID == "" {
		if res.BaseURL != "" {
			serverID = source.NormalizeBaseURL(res.BaseURL)
		} else {
			serverID = source.Kind(kind).LegacyDebugLabel()
		}
	}

	srv := &source.Server{
		ID:      serverID,
		BaseURL: source.NormalizeBaseURL(res.BaseURL),
		Extra:   map[string]string{},
	}
	if res.UserName != "" {
		u := res.UserName
		srv.Username = &u
	}
	if res.Password != "" {
		p := res.Password
		srv.Password = &p
	}
	if res.Token != "" {
		t := res.Token
		srv.Token = &t
	}
	for k, v := range res.Extra {
		srv.Extra[k] = v
	}

	userName := strings.TrimSpace(res.UserName)
	if userName == "" {
		userName = source.Kind(kind).LegacyDebugLabel()
	}
	displayName := strings.TrimSpace(res.Name)
	if displayName == "" {
		displayName = userName
	}

	acc := config.Account{
		Server:   serverID,
		Name:     displayName,
		UserName: userName,
		UserID:   res.UserID,
	}
	acc.SetRestValue("source_kind", kind)
	acc.SetRestValue("source", srv)

	c := config.Current()
	c.Upsert(acc)
	if config.Ready() {
		if err := c.Save(); err != nil {
			return nil, fmt.Errorf("save account failed: %w", err)
		}
	}
	return &AccountSummary{
		ServerID:   serverID,
		Name:       displayName,
		UserName:   userName,
		SourceKind: kind,
	}, nil
}

// LoadAccountServer loads a cloud drive account's kind and source.Server by serverID.
func LoadAccountServer(serverID string) (string, *source.Server, error) {
	c := config.Current()
	acc := c.Find(serverID)
	if acc == nil && serverID == "" {
		acc = c.ActiveAccount()
	}
	if acc == nil {
		return "", nil, bus.NewErr(bus.ENotFound, "未找到网盘账号: %s", serverID)
	}
	kind := acc.SourceKind()
	raw := acc.RestValue("source")
	if len(raw) == 0 {
		return kind, nil, bus.NewErr(bus.EAuth, "网盘账号连接信息不完整，请重新登录")
	}
	var srv source.Server
	if err := json.Unmarshal(raw, &srv); err != nil {
		return kind, nil, bus.NewErr(bus.EInternal, "解析网盘凭据失败: %v", err)
	}
	if srv.ID == "" {
		srv.ID = acc.Server
	}
	if srv.Extra == nil {
		srv.Extra = map[string]string{}
	}
	return kind, &srv, nil
}

// PersistExtraUpdates atomically merges updated Extra keys (e.g. rotated refresh_token / space_id)
// into the matching config.Account and saves to disk.
func PersistExtraUpdates(serverID string, updates map[string]string) error {
	if len(updates) == 0 {
		return nil
	}
	apply := func(c *config.AppConfig) error {
		acc := c.Find(serverID)
		if acc == nil {
			return nil
		}
		var srv source.Server
		if raw := acc.RestValue("source"); len(raw) > 0 {
			_ = json.Unmarshal(raw, &srv)
		}
		if srv.ID == "" {
			srv.ID = acc.Server
		}
		if srv.Extra == nil {
			srv.Extra = map[string]string{}
		}
		keys := make([]string, 0, len(updates))
		for k := range updates {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			srv.Extra[k] = updates[k]
		}
		if tok, ok := updates["access_token"]; ok && tok != "" {
			t := tok
			srv.Token = &t
		} else if tok, ok := updates["cookie"]; ok && tok != "" {
			t := tok
			srv.Token = &t
		} else if tok, ok := updates["authorization"]; ok && tok != "" {
			t := tok
			srv.Token = &t
		}
		acc.SetRestValue("source", &srv)
		return nil
	}
	if config.Ready() {
		return config.Update(apply)
	}
	return apply(config.Current())
}
