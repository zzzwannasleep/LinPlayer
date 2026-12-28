package openlist

import (
	"context"
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"time"

	"linplayer/core/clouddrive/drv"
	"linplayer/core/source"
)

const Kind = "openlist"

// Driver implements OpenList / AList REST API v3 read-only cloud access.
type Driver struct {
	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// New creates an OpenList/AList driver instance.
func New(persist drv.PersistFunc) *Driver {
	return &Driver{
		rl: drv.NewRateLimiter(drv.RateLimitConfig{
			MinDelay:         150 * time.Millisecond,
			MaxJitter:        150 * time.Millisecond,
			CircuitThreshold: 3,
			CircuitCooldown:  30 * time.Second,
		}),
		rotator: drv.NewCredentialRotator(persist),
	}
}

func (d *Driver) Kind() string { return Kind }

func (d *Driver) Meta() drv.DriverMeta {
	return drv.DriverMeta{
		Kind:               Kind,
		Name:               "OpenList / AList",
		LoginModes:         []string{drv.LoginModePassword, drv.LoginModeToken, drv.LoginModeAnon},
		SupportsSpaces:     false,
		DefaultSafeThreads: 4,
		DefaultMinDelay:    150 * time.Millisecond,
		DefaultMinDelayMs:  150,
		SupportsSubtitle:   true,
	}
}

func (d *Driver) TakeRotatedCredentials(serverID string) map[string]string {
	return d.rotator.TakeRotatedCredentials(serverID)
}

// LoginPassword authenticates with OpenList via username/password, token (in extra["token"]), or anonymous.
func (d *Driver) LoginPassword(ctx context.Context, c *http.Client, baseURL, username, password string, extra map[string]string) (*drv.LoginResult, error) {
	base := source.NormalizeBaseURL(baseURL)
	if base == "" {
		return nil, source.Msg("缺少服务器地址 base_url")
	}
	tok := ""
	if extra != nil {
		tok = strings.TrimSpace(extra["token"])
	}
	if tok == "" && username != "" {
		var err error
		tok, err = d.authLogin(ctx, c, base, username, password)
		if err != nil {
			return nil, err
		}
	}

	srv := &source.Server{
		ID:      base,
		BaseURL: base,
		Extra:   map[string]string{},
	}
	if username != "" {
		u := username
		srv.Username = &u
	}
	if password != "" {
		p := password
		srv.Password = &p
	}
	if tok != "" {
		t := tok
		srv.Token = &t
	}
	if err := d.ProbeRoot(ctx, c, srv, ""); err != nil {
		return nil, err
	}

	name := base
	if u, err := url.Parse(base); err == nil && u.Host != "" {
		name = "OpenList (" + u.Host + ")"
	}
	if extra != nil && strings.TrimSpace(extra["name"]) != "" {
		name = strings.TrimSpace(extra["name"])
	}
	userName := username
	if userName == "" {
		if tok != "" {
			userName = "token"
		} else {
			userName = "guest"
		}
	}
	return &drv.LoginResult{
		ServerID: base,
		BaseURL:  base,
		Name:     name,
		UserName: userName,
		Token:    tok,
		Password: password,
		Extra:    map[string]string{},
	}, nil
}

// LoginToken authenticates with an OpenList static token (base_url passed via authProxyBase or extra).
func (d *Driver) LoginToken(ctx context.Context, c *http.Client, refreshToken, authProxyBase, name string) (*drv.LoginResult, error) {
	base := source.NormalizeBaseURL(authProxyBase)
	if base == "" {
		return nil, source.Msg("OpenList Token 登录需要提供服务器地址")
	}
	extra := map[string]string{"token": strings.TrimSpace(refreshToken)}
	if name != "" {
		extra["name"] = name
	}
	return d.LoginPassword(ctx, c, base, "", "", extra)
}

func (d *Driver) authLogin(ctx context.Context, c *http.Client, baseURL, username, password string) (string, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, baseURL+"/api/auth/login", map[string]string{
		"username": username,
		"password": password,
	}, nil)
	if err != nil {
		return "", err
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return "", source.Auth("OpenList 账号或密码错误")
	}
	if status < 200 || status >= 300 {
		return "", source.Msg("OpenList 登录服务异常 (HTTP %d)", status)
	}
	var resp struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    struct {
			Token string `json:"token"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "OpenList 登录"); err != nil {
		return "", err
	}
	if resp.Code != 200 || resp.Data.Token == "" {
		return "", source.Auth("OpenList 登录失败: %s", resp.Message)
	}
	return resp.Data.Token, nil
}

func (d *Driver) ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error {
	_, err := d.ListDir(ctx, c, s, rootID)
	return err
}

func (d *Driver) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	base := source.NormalizeBaseURL(s.BaseURL)
	if base == "" {
		return nil, source.Auth("OpenList 缺少 base_url")
	}
	path := dirID
	if path == "" {
		path = "/"
	}
	if !strings.HasPrefix(path, "/") {
		path = "/" + path
	}

	nodes, needRelogin, err := d.listDirOnce(ctx, c, s, base, path)
	if err != nil && needRelogin && s.Username != nil && *s.Username != "" && s.Password != nil {
		updates, rerr := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
			tok, aerr := d.authLogin(ctx, c, base, *s.Username, *s.Password)
			if aerr != nil {
				return nil, aerr
			}
			return map[string]string{"access_token": tok}, nil
		})
		if rerr != nil {
			return nil, rerr
		}
		if tok := updates["access_token"]; tok != "" {
			s.Token = &tok
		}
		nodes, _, err = d.listDirOnce(ctx, c, s, base, path)
	}
	return nodes, err
}

func (d *Driver) listDirOnce(ctx context.Context, c *http.Client, s *source.Server, base, path string) ([]drv.FileNode, bool, error) {
	hdrs := map[string]string{}
	if s.Token != nil && *s.Token != "" {
		hdrs["Authorization"] = *s.Token
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, base+"/api/fs/list", map[string]any{
		"path":     path,
		"password": "",
		"page":     1,
		"per_page": 0,
		"refresh":  false,
	}, hdrs)
	if err != nil {
		return nil, false, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status == http.StatusUnauthorized, err
	}
	var resp struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    struct {
			Content []struct {
				Name     string `json:"name"`
				Size     int64  `json:"size"`
				IsDir    bool   `json:"is_dir"`
				Modified string `json:"modified"`
				Sign     string `json:"sign"`
				Thumb    string `json:"thumb"`
			} `json:"content"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "OpenList 列目录"); err != nil {
		return nil, false, err
	}
	if resp.Code == 401 || resp.Code == 403 {
		return nil, true, source.Auth("OpenList 鉴权失效: %s", resp.Message)
	}
	if resp.Code != 200 {
		return nil, false, source.Msg("OpenList 列目录失败(%d): %s", resp.Code, resp.Message)
	}

	out := make([]drv.FileNode, 0, len(resp.Data.Content))
	for _, item := range resp.Data.Content {
		childPath := strings.TrimRight(path, "/") + "/" + item.Name
		var modUnix int64
		if item.Modified != "" {
			if t, err := time.Parse(time.RFC3339, item.Modified); err == nil {
				modUnix = t.Unix()
			}
		}
		metaRaw, _ := json.Marshal(map[string]string{"sign": item.Sign})
		out = append(out, drv.FileNode{
			ID:       childPath,
			Name:     item.Name,
			RelPath:  strings.TrimPrefix(childPath, "/"),
			IsDir:    item.IsDir,
			Size:     item.Size,
			ModTime:  modUnix,
			ParentID: path,
			ThumbURL: item.Thumb,
			Raw:      metaRaw,
		})
	}
	return out, false, nil
}

func (d *Driver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	base := source.NormalizeBaseURL(s.BaseURL)
	if base == "" {
		return nil, source.Auth("OpenList 缺少 base_url")
	}
	rp, needRelogin, err := d.resolvePlayOnce(ctx, c, s, base, node)
	if err != nil && needRelogin && s.Username != nil && *s.Username != "" && s.Password != nil {
		updates, rerr := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
			tok, aerr := d.authLogin(ctx, c, base, *s.Username, *s.Password)
			if aerr != nil {
				return nil, aerr
			}
			return map[string]string{"access_token": tok}, nil
		})
		if rerr != nil {
			return nil, rerr
		}
		if tok := updates["access_token"]; tok != "" {
			s.Token = &tok
		}
		rp, _, err = d.resolvePlayOnce(ctx, c, s, base, node)
	}
	return rp, err
}

func (d *Driver) resolvePlayOnce(ctx context.Context, c *http.Client, s *source.Server, base string, node drv.FileNode) (*source.ResolvedPlay, bool, error) {
	hdrs := map[string]string{}
	if s.Token != nil && *s.Token != "" {
		hdrs["Authorization"] = *s.Token
	}

	path := node.ID
	if !strings.HasPrefix(path, "/") {
		path = "/" + path
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, base+"/api/fs/get", map[string]any{
		"path":     path,
		"password": "",
	}, hdrs)
	if err != nil {
		return nil, false, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status == http.StatusUnauthorized || status == http.StatusForbidden, err
	}
	var resp struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    struct {
			Name   string            `json:"name"`
			RawURL string            `json:"raw_url"`
			Sign   string            `json:"sign"`
			Header map[string]string `json:"header"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "OpenList 获取直链"); err != nil {
		return nil, false, err
	}
	if resp.Code == 401 || resp.Code == 403 {
		return nil, true, source.Auth("OpenList 鉴权失效: %s", resp.Message)
	}
	if resp.Code != 200 {
		return nil, false, source.Msg("OpenList 获取直链失败(%d): %s", resp.Code, resp.Message)
	}

	playURL := resp.Data.RawURL
	if playURL == "" {
		playURL = base + "/d" + encodeURLPath(path)
		if resp.Data.Sign != "" {
			playURL += "?sign=" + url.QueryEscape(resp.Data.Sign)
		}
	}
	playHeaders := map[string]string{}
	var uaOverride string
	for k, v := range resp.Data.Header {
		playHeaders[k] = v
		if strings.EqualFold(k, "User-Agent") && v != "" {
			uaOverride = v
		}
	}
	title := node.Name
	if title == "" {
		title = resp.Data.Name
	}
	rp := source.Simple(playURL, title, playHeaders)
	if uaOverride != "" {
		rp.UserAgentOverride = &uaOverride
	}
	return &rp, false, nil
}

func encodeURLPath(p string) string {
	parts := strings.Split(p, "/")
	for i, seg := range parts {
		parts[i] = url.PathEscape(seg)
	}
	return strings.Join(parts, "/")
}
