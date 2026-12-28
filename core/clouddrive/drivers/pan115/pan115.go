package pan115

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

const Kind = "115"

// ClientUserAgents maps 115 QR client types to their matching User-Agent strings.
var ClientUserAgents = map[string]string{
	"web":        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36 115Browser/27.0.5.7",
	"android":    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.0.0 Mobile Safari/537.36 115disk/30.1.0",
	"tv":         "Mozilla/5.0 (Linux; Android 11; 115TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/108.0.0.0 Safari/537.36 115tv/3.2.0",
	"alipaymini": "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 AlipayClient/10.5.0",
}

// Driver implements 115 Cloud Drive protocol (multi-client QR, Cookie, optional oplist token, strict rate limiting).
type Driver struct {
	QRCodeAPIBase   string
	PassportAPIBase string
	WebAPIBase      string
	ProAPIBase      string

	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// New creates a 115 Cloud Drive driver with strict anti-risk-control throttling.
func New(persist drv.PersistFunc) *Driver {
	return &Driver{
		QRCodeAPIBase:   "https://qrcodeapi.115.com",
		PassportAPIBase: "https://passportapi.115.com",
		WebAPIBase:      "https://webapi.115.com",
		ProAPIBase:      "https://proapi.115.com",
		rl: drv.NewRateLimiter(drv.RateLimitConfig{
			MinDelay:         600 * time.Millisecond,
			MaxJitter:        600 * time.Millisecond, // 600ms ~ 1200ms
			MaxQPS:           1.5,
			CircuitThreshold: 1, // immediately trip on 405/429
			CircuitCooldown:  120 * time.Second,
		}),
		rotator: drv.NewCredentialRotator(persist),
	}
}

// SetRateLimiter allows tests to inject a custom rate limiter.
func (d *Driver) SetRateLimiter(rl *drv.RateLimiter) { d.rl = rl }

func (d *Driver) Kind() string { return Kind }

func (d *Driver) Meta() drv.DriverMeta {
	return drv.DriverMeta{
		Kind:               Kind,
		Name:               "115 网盘",
		LoginModes:         []string{drv.LoginModeQR, drv.LoginModeCookie, drv.LoginModeToken},
		QRClients:          []string{"web", "android", "tv", "alipaymini"},
		SupportsSpaces:     false,
		DefaultSafeThreads: 2,
		DefaultMinDelay:    800 * time.Millisecond,
		DefaultMinDelayMs:  800,
		MaxQPS:             1.5,
		SupportsSubtitle:   true,
	}
}

func (d *Driver) TakeRotatedCredentials(serverID string) map[string]string {
	return d.rotator.TakeRotatedCredentials(serverID)
}

func uaForClient(qrClient string) string {
	if ua, ok := ClientUserAgents[strings.ToLower(strings.TrimSpace(qrClient))]; ok {
		return ua
	}
	return ClientUserAgents["web"]
}

// StartQR initiates 115 multi-client QR login.
func (d *Driver) StartQR(ctx context.Context, c *http.Client, qrClient string) (*drv.QRStartResult, error) {
	clientType := strings.ToLower(strings.TrimSpace(qrClient))
	if _, ok := ClientUserAgents[clientType]; !ok {
		clientType = "web"
	}
	endpoint := fmt.Sprintf("%s/api/1.0/%s/1.0/token", d.QRCodeAPIBase, clientType)
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, map[string]string{
		"User-Agent": uaForClient(clientType),
	})
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("115 获取二维码失败 (HTTP %d)", status)
	}
	var resp struct {
		State   int    `json:"state"`
		Message string `json:"message"`
		Data    struct {
			UID    string `json:"uid"`
			Time   int64  `json:"time"`
			Sign   string `json:"sign"`
			QRCode string `json:"qrcode"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "115 获取二维码"); err != nil {
		return nil, err
	}
	if resp.State != 1 || resp.Data.UID == "" {
		return nil, source.Msg("115 获取二维码失败: %s", resp.Message)
	}
	qrURL := resp.Data.QRCode
	if qrURL == "" {
		qrURL = "https://115.com/scan/dg-" + resp.Data.UID
	}
	return &drv.QRStartResult{
		QRURL:     qrURL,
		ExpiresIn: 300,
		Tip:       fmt.Sprintf("请使用 115 App 扫描二维码（端型：%s）", clientType),
		State: map[string]string{
			"uid":       resp.Data.UID,
			"time":      strconv.FormatInt(resp.Data.Time, 10),
			"sign":      resp.Data.Sign,
			"qr_client": clientType,
		},
	}, nil
}

// PollQR checks 115 QR scan status and exchanges for UID/CID/SEID/KID cookies upon confirmation.
func (d *Driver) PollQR(ctx context.Context, c *http.Client, state map[string]string) (*drv.QRPollResult, error) {
	uid := state["uid"]
	t := state["time"]
	sign := state["sign"]
	clientType := state["qr_client"]
	if clientType == "" {
		clientType = "web"
	}
	ua := uaForClient(clientType)

	statusURL := fmt.Sprintf("%s/get/status/?uid=%s&time=%s&sign=%s",
		d.QRCodeAPIBase, url.QueryEscape(uid), url.QueryEscape(t), url.QueryEscape(sign))
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, statusURL, nil, map[string]string{
		"User-Agent": ua,
	})
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("HTTP %d", status)}, nil
	}
	var stResp struct {
		State   int    `json:"state"`
		Message string `json:"message"`
		Data    struct {
			Status int    `json:"status"`
			Msg    string `json:"msg"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &stResp, "115 查询扫码状态"); err != nil {
		return nil, err
	}
	if stResp.State == 0 {
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "二维码已过期"}, nil
	}
	switch stResp.Data.Status {
	case 0:
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	case 1:
		return &drv.QRPollResult{Status: drv.QRStatusScanned, Message: "已扫码，请在 115 App 确认登录"}, nil
	case 2:
		// Confirmed: exchange for cookies.
		loginURL := fmt.Sprintf("%s/app/1.0/%s/1.0/login/qrcode", d.PassportAPIBase, clientType)
		lRaw, lStatus, _, err := drv.DoForm(ctx, c, loginURL, url.Values{
			"account": {uid},
			"app":     {clientType},
		}, map[string]string{"User-Agent": ua})
		if err != nil {
			return nil, err
		}
		if lStatus < 200 || lStatus >= 300 {
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: "115 换取登录态失败"}, nil
		}
		var lResp struct {
			State   int    `json:"state"`
			Message string `json:"message"`
			Data    struct {
				UserID   int64  `json:"user_id"`
				UserName string `json:"user_name"`
				Cookie   struct {
					UID  string `json:"UID"`
					CID  string `json:"CID"`
					SEID string `json:"SEID"`
					KID  string `json:"KID"`
				} `json:"cookie"`
			} `json:"data"`
		}
		if err := drv.UnmarshalJSON(lRaw, &lResp, "115 换取登录态"); err != nil {
			return nil, err
		}
		if lResp.State != 1 || lResp.Data.Cookie.UID == "" {
			msg := lResp.Message
			if msg == "" {
				msg = "115 换取登录态失败"
			}
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: msg}, nil
		}
		cookie := fmt.Sprintf("UID=%s; CID=%s; SEID=%s", lResp.Data.Cookie.UID, lResp.Data.Cookie.CID, lResp.Data.Cookie.SEID)
		if lResp.Data.Cookie.KID != "" {
			cookie += "; KID=" + lResp.Data.Cookie.KID
		}
		userName := lResp.Data.UserName
		if userName == "" {
			userName = strconv.FormatInt(lResp.Data.UserID, 10)
		}
		serverID := "115://" + strconv.FormatInt(lResp.Data.UserID, 10)
		if lResp.Data.UserID == 0 {
			serverID = "115://default"
		}
		return &drv.QRPollResult{
			Status: drv.QRStatusConfirmed,
			Login: &drv.LoginResult{
				ServerID: serverID,
				Name:     "115 网盘 (" + userName + ")",
				UserName: userName,
				UserID:   strconv.FormatInt(lResp.Data.UserID, 10),
				Token:    cookie,
				Extra: map[string]string{
					"cookie":    cookie,
					"qr_client": clientType,
					"ua":        ua,
				},
			},
		}, nil
	default:
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "扫码已取消或过期"}, nil
	}
}

// LoginCookie validates a 115 cookie containing UID, CID, and SEID.
func (d *Driver) LoginCookie(ctx context.Context, c *http.Client, cookie, name string, extra map[string]string) (*drv.LoginResult, error) {
	cookie = drv.SanitizeCookie(cookie)
	uid := drv.ExtractCookieKey(cookie, "UID")
	cid := drv.ExtractCookieKey(cookie, "CID")
	seid := drv.ExtractCookieKey(cookie, "SEID")
	if uid == "" || cid == "" || seid == "" {
		return nil, source.Auth("115 Cookie 缺少必要字段（需包含 UID、CID、SEID）")
	}
	clientType := "web"
	if extra != nil && extra["qr_client"] != "" {
		clientType = extra["qr_client"]
	}
	ua := uaForClient(clientType)
	if extra != nil && extra["ua"] != "" {
		ua = extra["ua"]
	}
	userID, _, _ := strings.Cut(uid, "_")
	if userID == "" {
		userID = "default"
	}
	serverID := "115://" + userID
	srv := &source.Server{
		ID: serverID,
		Extra: map[string]string{
			"cookie":    cookie,
			"qr_client": clientType,
			"ua":        ua,
		},
	}
	if err := d.ProbeRoot(ctx, c, srv, ""); err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "115 网盘 (" + userID + ")"
	}
	return &drv.LoginResult{
		ServerID: serverID,
		Name:     display,
		UserName: userID,
		UserID:   userID,
		Token:    cookie,
		Extra:    srv.Extra,
	}, nil
}

// LoginToken supports optional api.oplist.org refresh_token auth for 115.
func (d *Driver) LoginToken(ctx context.Context, c *http.Client, refreshToken, authProxyBase, name string) (*drv.LoginResult, error) {
	proxy := drv.NewAuthProxy(authProxyBase)
	tok, err := proxy.RefreshToken(ctx, c, Kind, refreshToken)
	if err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "115 网盘 (Open)"
	}
	return &drv.LoginResult{
		ServerID: "115://open",
		Name:     display,
		UserName: "115-open",
		Token:    tok.AccessToken,
		Extra: map[string]string{
			"access_token":    tok.AccessToken,
			"refresh_token":   tok.RefreshToken,
			"auth_proxy_base": proxy.BaseURL,
			"auth_mode":       "oplist",
		},
	}, nil
}

func (d *Driver) headersFor(s *source.Server) map[string]string {
	cookie := drv.ExtraGet(s, "cookie")
	if cookie == "" && s.Token != nil {
		cookie = *s.Token
	}
	ua := drv.ExtraGet(s, "ua")
	if ua == "" {
		ua = uaForClient(drv.ExtraGet(s, "qr_client"))
	}
	h := map[string]string{
		"User-Agent": ua,
		"Referer":    "https://115.com/",
	}
	if cookie != "" {
		h["Cookie"] = cookie
	}
	if at := drv.ExtraGet(s, "access_token"); at != "" && drv.ExtraGet(s, "auth_mode") == "oplist" {
		h["Authorization"] = "Bearer " + at
	}
	return h
}

func (d *Driver) isOplistMode(s *source.Server) bool {
	return drv.ExtraGet(s, "auth_mode") == "oplist"
}

func (d *Driver) refreshForServer(ctx context.Context, c *http.Client, s *source.Server) error {
	updates, err := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
		rt := drv.ExtraGet(s, "refresh_token")
		if rt == "" {
			return nil, source.Auth("115 缺少 refresh_token，请重新登录")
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
	nodes, status, err := d.listDirAll(ctx, c, s, dirID)
	if err != nil && status == http.StatusUnauthorized && d.isOplistMode(s) {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		nodes, _, err = d.listDirAll(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *Driver) listDirAll(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, int, error) {
	cid := strings.TrimSpace(dirID)
	if cid == "" || cid == "/" || strings.EqualFold(cid, "root") {
		cid = "0"
	}

	const pageSize = 1000
	const maxPages = 50
	var out []drv.FileNode
	offset := 0

	for page := 0; page < maxPages; page++ {
		if page > 0 {
			if err := d.rl.Wait(ctx, s.ID); err != nil {
				return nil, 0, err
			}
		}
		endpoint := fmt.Sprintf("%s/files?aid=1&cid=%s&o=file_name&asc=1&offset=%d&show_dir=1&limit=%d&snap=0&record_open_time=1&format=json",
			d.WebAPIBase, url.QueryEscape(cid), offset, pageSize)
		raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, d.headersFor(s))
		if err != nil {
			return nil, status, err
		}
		if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
			return nil, status, err
		}

		var resp struct {
			State   bool   `json:"state"`
			ErrNo   int    `json:"errNo"`
			ErrCode int    `json:"errno"`
			Error   string `json:"error"`
			Count   int    `json:"count"`
			Data    []struct {
				CID  string `json:"cid"`
				FID  string `json:"fid"`
				PID  string `json:"pid"`
				Name string `json:"n"`
				Size int64  `json:"s"`
				PC   string `json:"pc"`
				SHA1 string `json:"sha"`
				Te   string `json:"te"`
				Tp   string `json:"tp"`
				U    string `json:"u"`
			} `json:"data"`
		}
		if err := drv.UnmarshalJSON(raw, &resp, "115 列目录"); err != nil {
			return nil, status, err
		}
		code := resp.ErrNo
		if code == 0 {
			code = resp.ErrCode
		}
		if !resp.State {
			if code == 99 || code == 990001 || code == 990002 {
				return nil, http.StatusUnauthorized, source.Auth("115 登录已失效(%d): %s", code, resp.Error)
			}
			if code == 405 || code == 429 || strings.Contains(resp.Error, "风控") || strings.Contains(resp.Error, "频繁") {
				d.rl.TripCircuit(s.ID)
				return nil, status, fmt.Errorf("%w: 115 risk control (%d): %s", drv.ErrCircuitOpen, code, resp.Error)
			}
			return nil, status, source.Msg("115 列目录失败(%d): %s", code, resp.Error)
		}

		for _, item := range resp.Data {
			isDir := item.FID == ""
			id := item.FID
			if isDir {
				id = item.CID
			}
			tsStr := item.Te
			if tsStr == "" {
				tsStr = item.Tp
			}
			modTime, _ := strconv.ParseInt(tsStr, 10, 64)
			metaRaw, _ := json.Marshal(map[string]string{
				"pick_code": item.PC,
				"sha1":      item.SHA1,
			})
			out = append(out, drv.FileNode{
				ID:       id,
				Name:     item.Name,
				RelPath:  item.Name,
				IsDir:    isDir,
				Size:     item.Size,
				ModTime:  modTime,
				ETag:     item.SHA1,
				ParentID: cid,
				ThumbURL: item.U,
				Raw:      metaRaw,
			})
		}

		offset += len(resp.Data)
		if len(resp.Data) < pageSize || (resp.Count > 0 && offset >= resp.Count) {
			break
		}
	}
	return out, http.StatusOK, nil
}

func (d *Driver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	rp, status, err := d.resolvePlayOnce(ctx, c, s, node)
	if err != nil && status == http.StatusUnauthorized && d.isOplistMode(s) {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		rp, _, err = d.resolvePlayOnce(ctx, c, s, node)
	}
	return rp, err
}

func (d *Driver) resolvePlayOnce(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode) (*source.ResolvedPlay, int, error) {
	var meta struct {
		PickCode string `json:"pick_code"`
	}
	_ = json.Unmarshal(node.Raw, &meta)
	pickCode := meta.PickCode
	if pickCode == "" {
		pickCode = node.ID
	}

	hdrs := d.headersFor(s)
	endpoint := fmt.Sprintf("%s/files/download?pickcode=%s", d.WebAPIBase, url.QueryEscape(pickCode))
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, hdrs)
	if err != nil {
		return nil, status, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status, err
	}

	var resp struct {
		State   bool   `json:"state"`
		ErrNo   int    `json:"errNo"`
		ErrCode int    `json:"errno"`
		Msg     string `json:"msg"`
		Error   string `json:"error"`
		FileURL string `json:"file_url"`
		Data    struct {
			URL struct {
				URL string `json:"url"`
			} `json:"url"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "115 获取直链"); err != nil {
		return nil, status, err
	}
	code := resp.ErrNo
	if code == 0 {
		code = resp.ErrCode
	}
	playURL := resp.FileURL
	if playURL == "" {
		playURL = resp.Data.URL.URL
	}
	if !resp.State || playURL == "" {
		if code == 99 || code == 990001 || code == 990002 {
			return nil, http.StatusUnauthorized, source.Auth("115 登录已失效")
		}
		msg := resp.Msg
		if msg == "" {
			msg = resp.Error
		}
		return nil, status, source.Msg("115 获取直链失败: %s", msg)
	}

	// 115 direct links strictly require the exact matching User-Agent and Cookie.
	playHeaders := map[string]string{
		"User-Agent": hdrs["User-Agent"],
		"Referer":    "https://115.com/",
	}
	if hdrs["Cookie"] != "" {
		playHeaders["Cookie"] = hdrs["Cookie"]
	}
	ua := hdrs["User-Agent"]
	rp := source.Simple(playURL, node.Name, playHeaders)
	rp.UserAgentOverride = &ua
	return &rp, status, nil
}
