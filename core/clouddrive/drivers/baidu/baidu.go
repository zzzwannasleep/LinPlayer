package baidu

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"linplayer/core/clouddrive/drv"
	"linplayer/core/source"
)

const Kind = "baidu"

const (
	defaultPanBase      = "https://pan.baidu.com"
	defaultPassportBase = "https://passport.baidu.com"
	defaultDownloadUA   = "pan.baidu.com"
)

// Driver implements Baidu Netdisk (Cookie BDUSS+STOKEN, Web QR, optional api.oplist.org token).
type Driver struct {
	PanBase      string
	PassportBase string

	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// New creates a Baidu Netdisk driver instance.
func New(persist drv.PersistFunc) *Driver {
	return &Driver{
		PanBase:      defaultPanBase,
		PassportBase: defaultPassportBase,
		rl: drv.NewRateLimiter(drv.RateLimitConfig{
			MinDelay:         300 * time.Millisecond,
			MaxJitter:        300 * time.Millisecond,
			CircuitThreshold: 2,
			CircuitCooldown:  60 * time.Second,
		}),
		rotator: drv.NewCredentialRotator(persist),
	}
}

func (d *Driver) Kind() string { return Kind }

func (d *Driver) Meta() drv.DriverMeta {
	return drv.DriverMeta{
		Kind:               Kind,
		Name:               "百度网盘",
		LoginModes:         []string{drv.LoginModeCookie, drv.LoginModeQR, drv.LoginModeToken},
		SupportsSpaces:     false,
		DefaultSafeThreads: 3,
		DefaultMinDelay:    350 * time.Millisecond,
		DefaultMinDelayMs:  350,
		SupportsSubtitle:   true,
	}
}

func (d *Driver) TakeRotatedCredentials(serverID string) map[string]string {
	return d.rotator.TakeRotatedCredentials(serverID)
}

// StartQR initiates Baidu web QR login.
func (d *Driver) StartQR(ctx context.Context, c *http.Client, _ string) (*drv.QRStartResult, error) {
	endpoint := d.PassportBase + "/v2/api/getqrcode?lp=pc&qrloginfrom=pc&apiver=v3"
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("百度网盘获取二维码失败 (HTTP %d)", status)
	}
	var resp struct {
		Sign   string `json:"sign"`
		ImgURL string `json:"imgurl"`
		ErrNo  int    `json:"errno"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "百度网盘获取二维码"); err != nil {
		return nil, err
	}
	if resp.Sign == "" {
		return nil, source.Msg("百度网盘获取二维码失败 (errno=%d)", resp.ErrNo)
	}
	qrURL := "https://wappass.baidu.com/wp/?qrlogin&sign=" + url.QueryEscape(resp.Sign)
	return &drv.QRStartResult{
		QRURL:     qrURL,
		ExpiresIn: 180,
		Tip:       "请使用百度网盘 App 或百度 App 扫码登录",
		State:     map[string]string{"sign": resp.Sign},
	}, nil
}

// PollQR checks Baidu web QR scan status and exchanges bduss upon confirmation.
func (d *Driver) PollQR(ctx context.Context, c *http.Client, state map[string]string) (*drv.QRPollResult, error) {
	sign := state["sign"]
	endpoint := fmt.Sprintf("%s/channel/unicast?channel_id=%s&tpl=netdisk&apiver=v3",
		d.PassportBase, url.QueryEscape(sign))
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("HTTP %d", status)}, nil
	}
	var resp struct {
		ErrNo    int    `json:"errno"`
		ChannelV string `json:"channel_v"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "百度网盘查询扫码状态"); err != nil {
		return nil, err
	}
	if resp.ErrNo == 1 {
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	}
	if resp.ErrNo == 2 {
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "二维码已过期"}, nil
	}
	var inner struct {
		Status int    `json:"status"`
		V      string `json:"v"`
	}
	_ = json.Unmarshal([]byte(resp.ChannelV), &inner)
	if inner.Status == 1 {
		return &drv.QRPollResult{Status: drv.QRStatusScanned, Message: "已扫码，请在手机端确认登录"}, nil
	}
	if inner.V == "" {
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	}

	// Exchange bduss token for BDUSS + STOKEN cookies.
	qbdussURL := fmt.Sprintf("%s/v3/login/main/qrbdusslogin?bduss=%s&tpl=netdisk&apiver=v3",
		d.PassportBase, url.QueryEscape(inner.V))
	_, _, hdr, err := drv.DoJSON(ctx, c, http.MethodGet, qbdussURL, nil, nil)
	if err != nil {
		return nil, err
	}
	cookie := drv.MergeSetCookies("BDUSS="+inner.V, hdr.Values("Set-Cookie"))
	return &drv.QRPollResult{
		Status: drv.QRStatusConfirmed,
		Login: &drv.LoginResult{
			ServerID: "baidu://default",
			Name:     "百度网盘",
			UserName: "baidu",
			Token:    cookie,
			Extra: map[string]string{
				"cookie":    cookie,
				"auth_mode": "cookie",
			},
		},
	}, nil
}

// LoginCookie validates a Baidu Netdisk cookie containing BDUSS (and STOKEN).
func (d *Driver) LoginCookie(ctx context.Context, c *http.Client, cookie, name string, _ map[string]string) (*drv.LoginResult, error) {
	cookie = drv.SanitizeCookie(cookie)
	if drv.ExtractCookieKey(cookie, "BDUSS") == "" {
		return nil, source.Auth("百度网盘 Cookie 缺少必要字段 BDUSS")
	}
	serverID := "baidu://default"
	srv := &source.Server{
		ID: serverID,
		Extra: map[string]string{
			"cookie":    cookie,
			"auth_mode": "cookie",
		},
	}
	if err := d.ProbeRoot(ctx, c, srv, ""); err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "百度网盘"
	}
	return &drv.LoginResult{
		ServerID: serverID,
		Name:     display,
		UserName: "baidu",
		Token:    cookie,
		Extra:    srv.Extra,
	}, nil
}

// LoginToken supports optional api.oplist.org refresh_token auth for Baidu Netdisk.
func (d *Driver) LoginToken(ctx context.Context, c *http.Client, refreshToken, authProxyBase, name string) (*drv.LoginResult, error) {
	proxy := drv.NewAuthProxy(authProxyBase)
	tok, err := proxy.RefreshToken(ctx, c, Kind, refreshToken)
	if err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "百度网盘 (Open)"
	}
	return &drv.LoginResult{
		ServerID: "baidu://open",
		Name:     display,
		UserName: "baidu-open",
		Token:    tok.AccessToken,
		Extra: map[string]string{
			"access_token":    tok.AccessToken,
			"refresh_token":   tok.RefreshToken,
			"auth_proxy_base": proxy.BaseURL,
			"auth_mode":       "oplist",
		},
	}, nil
}

func (d *Driver) isOplistMode(s *source.Server) bool {
	return drv.ExtraGet(s, "auth_mode") == "oplist" || (drv.ExtraGet(s, "cookie") == "" && drv.ExtraGet(s, "access_token") != "")
}

func (d *Driver) cookieOf(s *source.Server) string {
	if c := drv.ExtraGet(s, "cookie"); c != "" {
		return c
	}
	if s.Token != nil {
		return *s.Token
	}
	return ""
}

func (d *Driver) refreshForServer(ctx context.Context, c *http.Client, s *source.Server) error {
	updates, err := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
		rt := drv.ExtraGet(s, "refresh_token")
		if rt == "" {
			return nil, source.Auth("百度网盘缺少 refresh_token，请重新登录")
		}
		proxy := drv.NewAuthProxy(drv.ExtraGet(s, "auth_proxy_base"))
		tok, err := proxy.RefreshToken(ctx, c, Kind, rt)
		if err != nil {
			return nil, err
		}
		return map[string]string{
			"access_token":  tok.AccessToken,
			"refresh_token": tok.RefreshToken,
		}, nil
	})
	if err != nil {
		return err
	}
	if s.Extra == nil {
		s.Extra = map[string]string{}
	}
	for k, v := range updates {
		s.Extra[k] = v
	}
	if at := updates["access_token"]; at != "" {
		s.Token = &at
	}
	return nil
}

func (d *Driver) ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error {
	_, err := d.ListDir(ctx, c, s, rootID)
	return err
}

func (d *Driver) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	nodes, needRefresh, err := d.listDirAll(ctx, c, s, dirID)
	if err != nil && needRefresh && d.isOplistMode(s) {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		nodes, _, err = d.listDirAll(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *Driver) listDirAll(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, bool, error) {
	dirPath := strings.TrimSpace(dirID)
	if dirPath == "" || dirPath == "0" || strings.EqualFold(dirPath, "root") {
		dirPath = "/"
	}
	if !strings.HasPrefix(dirPath, "/") {
		dirPath = "/" + dirPath
	}

	const pageSize = 1000
	const maxPages = 50
	var out []drv.FileNode
	oplist := d.isOplistMode(s)

	for page := 1; page <= maxPages; page++ {
		if page > 1 {
			if err := d.rl.Wait(ctx, s.ID); err != nil {
				return nil, false, err
			}
		}
		var endpoint string
		hdrs := map[string]string{
			"User-Agent": defaultDownloadUA,
			"Referer":    "https://pan.baidu.com/disk/main",
		}
		if oplist {
			start := (page - 1) * pageSize
			endpoint = fmt.Sprintf("%s/rest/2.0/xpan/file?method=list&dir=%s&order=name&start=%d&limit=%d&access_token=%s",
				d.PanBase, url.QueryEscape(dirPath), start, pageSize, url.QueryEscape(drv.ExtraGet(s, "access_token")))
		} else {
			endpoint = fmt.Sprintf("%s/api/list?dir=%s&order=name&num=%d&page=%d&web=1",
				d.PanBase, url.QueryEscape(dirPath), pageSize, page)
			hdrs["Cookie"] = d.cookieOf(s)
		}

		raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, hdrs)
		if err != nil {
			return nil, false, err
		}
		if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
			return nil, status == http.StatusUnauthorized, err
		}

		var resp struct {
			ErrNo int `json:"errno"`
			List  []struct {
				FSID           int64  `json:"fs_id"`
				Path           string `json:"path"`
				ServerFilename string `json:"server_filename"`
				Size           int64  `json:"size"`
				IsDir          int    `json:"isdir"`
				ServerMtime    int64  `json:"server_mtime"`
				MD5            string `json:"md5"`
				Thumbs         struct {
					URL3 string `json:"url3"`
				} `json:"thumbs"`
			} `json:"list"`
		}
		if err := drv.UnmarshalJSON(raw, &resp, "百度网盘列目录"); err != nil {
			return nil, false, err
		}
		if resp.ErrNo == -6 || resp.ErrNo == 111 {
			return nil, true, source.Auth("百度网盘登录已失效 (errno=%d)", resp.ErrNo)
		}
		if resp.ErrNo != 0 {
			return nil, false, source.Msg("百度网盘列目录失败 (errno=%d)", resp.ErrNo)
		}

		for _, item := range resp.List {
			metaRaw, _ := json.Marshal(map[string]any{
				"fs_id": item.FSID,
				"path":  item.Path,
			})
			id := item.Path
			if item.IsDir == 0 && item.FSID > 0 {
				id = strconv.FormatInt(item.FSID, 10)
			}
			out = append(out, drv.FileNode{
				ID:       id,
				Name:     item.ServerFilename,
				RelPath:  strings.TrimPrefix(item.Path, "/"),
				IsDir:    item.IsDir == 1,
				Size:     item.Size,
				ModTime:  item.ServerMtime,
				ETag:     item.MD5,
				ParentID: dirPath,
				ThumbURL: item.Thumbs.URL3,
				Raw:      metaRaw,
			})
		}
		if len(resp.List) < pageSize {
			break
		}
	}
	return out, false, nil
}

func (d *Driver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	rp, needRefresh, err := d.resolvePlayOnce(ctx, c, s, node)
	if err != nil && needRefresh && d.isOplistMode(s) {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		rp, _, err = d.resolvePlayOnce(ctx, c, s, node)
	}
	return rp, err
}

func (d *Driver) resolvePlayOnce(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode) (*source.ResolvedPlay, bool, error) {
	var meta struct {
		FSID int64  `json:"fs_id"`
		Path string `json:"path"`
	}
	_ = json.Unmarshal(node.Raw, &meta)
	fsidStr := node.ID
	if meta.FSID > 0 {
		fsidStr = strconv.FormatInt(meta.FSID, 10)
	}

	hdrs := map[string]string{
		"User-Agent": defaultDownloadUA,
		"Referer":    "https://pan.baidu.com/disk/main",
	}
	var endpoint string
	if d.isOplistMode(s) {
		endpoint = fmt.Sprintf("%s/rest/2.0/xpan/multimedia?method=filemetas&fsids=[%s]&dlink=1&access_token=%s",
			d.PanBase, url.QueryEscape(fsidStr), url.QueryEscape(drv.ExtraGet(s, "access_token")))
	} else {
		endpoint = fmt.Sprintf("%s/rest/2.0/xpan/multimedia?method=filemetas&fsids=[%s]&dlink=1",
			d.PanBase, url.QueryEscape(fsidStr))
		hdrs["Cookie"] = d.cookieOf(s)
	}

	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, hdrs)
	if err != nil {
		return nil, false, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status == http.StatusUnauthorized, err
	}

	var resp struct {
		ErrNo int `json:"errno"`
		List  []struct {
			Filename string `json:"filename"`
			DLink    string `json:"dlink"`
		} `json:"list"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "百度网盘获取直链"); err != nil {
		return nil, false, err
	}
	if resp.ErrNo == -6 || resp.ErrNo == 111 {
		return nil, true, source.Auth("百度网盘登录已失效 (errno=%d)", resp.ErrNo)
	}
	if len(resp.List) == 0 || resp.List[0].DLink == "" {
		return nil, false, source.Msg("百度网盘获取直链失败 (errno=%d)", resp.ErrNo)
	}

	dlink := resp.List[0].DLink
	if d.isOplistMode(s) && !strings.Contains(dlink, "access_token=") {
		sep := "?"
		if strings.Contains(dlink, "?") {
			sep = "&"
		}
		dlink += sep + "access_token=" + url.QueryEscape(drv.ExtraGet(s, "access_token"))
	}

	// Baidu download links strictly require User-Agent: pan.baidu.com (otherwise 403).
	playHeaders := map[string]string{
		"User-Agent": defaultDownloadUA,
		"Referer":    "https://pan.baidu.com/",
	}
	if !d.isOplistMode(s) && hdrs["Cookie"] != "" {
		playHeaders["Cookie"] = hdrs["Cookie"]
	}
	ua := defaultDownloadUA
	title := node.Name
	if title == "" {
		title = resp.List[0].Filename
	}
	rp := source.Simple(dlink, title, playHeaders)
	rp.UserAgentOverride = &ua
	return &rp, false, nil
}
