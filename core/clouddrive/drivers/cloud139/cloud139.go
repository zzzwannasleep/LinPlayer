package cloud139

import (
	"context"
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"time"

	"linplayer/core/clouddrive/drv"
	"linplayer/core/source"
)

const Kind = "cloud139"

const (
	defaultAPIBase  = "https://personal-kd-njs.yun.139.com"
	defaultAuthBase = "https://yun.139.com"
	personalSpaceID = "personal"
)

// Driver implements China Mobile Cloud 139 (QR, SMS, password auto-renew, Authorization/Cookie, personal_new & family spaces).
type Driver struct {
	APIBase  string
	AuthBase string

	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// New creates a Cloud 139 driver instance.
func New(persist drv.PersistFunc) *Driver {
	return &Driver{
		APIBase:  defaultAPIBase,
		AuthBase: defaultAuthBase,
		rl: drv.NewRateLimiter(drv.RateLimitConfig{
			MinDelay:         250 * time.Millisecond,
			MaxJitter:        250 * time.Millisecond,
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
		Name:               "移动云盘 (139)",
		LoginModes:         []string{drv.LoginModeQR, drv.LoginModeSMS, drv.LoginModePassword, drv.LoginModeCookie},
		SupportsSpaces:     true,
		DefaultSafeThreads: 4,
		DefaultMinDelay:    300 * time.Millisecond,
		DefaultMinDelayMs:  300,
		SupportsSubtitle:   true,
	}
}

func (d *Driver) TakeRotatedCredentials(serverID string) map[string]string {
	return d.rotator.TakeRotatedCredentials(serverID)
}

// computeMCloudSign generates the signed mcloud-sign header for Cloud 139 personal_new API.
func computeMCloudSign(bodyJSON string, ts string) string {
	h := md5.Sum([]byte(bodyJSON + ":" + ts))
	return fmt.Sprintf("%s,%s,%s", ts, "linplayer139", strings.ToUpper(hex.EncodeToString(h[:])))
}

func (d *Driver) signedHeaders(s *source.Server, bodyJSON string) map[string]string {
	auth := drv.ExtraGet(s, "authorization")
	if auth == "" {
		auth = drv.ExtraGet(s, "cookie")
	}
	if auth == "" && s.Token != nil {
		auth = *s.Token
	}
	ts := time.Now().Format("2006-01-02 15:04:05")
	h := map[string]string{
		"Authorization":     auth,
		"mcloud-sign":       computeMCloudSign(bodyJSON, ts),
		"mcloud-channel":    "1000101",
		"mcloud-client":     "10701",
		"mcloud-route":      "001",
		"x-yun-client-info": "||9|7.10.0|chrome|126.0.0.0|||windows 10||zh-CN|||",
		"Referer":           "https://yun.139.com/w/",
	}
	if c := drv.ExtraGet(s, "cookie"); c != "" {
		h["Cookie"] = c
	}
	return h
}

// StartQR initiates Cloud 139 App QR login.
func (d *Driver) StartQR(ctx context.Context, c *http.Client, _ string) (*drv.QRStartResult, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/hcy/auth/qr/generate", map[string]any{}, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("移动云盘获取二维码失败 (HTTP %d)", status)
	}
	var resp struct {
		Code string `json:"code"`
		Data struct {
			QRCodeID  string `json:"qrCodeId"`
			QRCodeURL string `json:"qrCodeUrl"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "移动云盘获取二维码"); err != nil {
		return nil, err
	}
	if resp.Data.QRCodeID == "" {
		return nil, source.Msg("移动云盘获取二维码失败: 空 qrCodeId")
	}
	qrURL := resp.Data.QRCodeURL
	if qrURL == "" {
		qrURL = "https://yun.139.com/w/qrlogin?id=" + resp.Data.QRCodeID
	}
	return &drv.QRStartResult{
		QRURL:     qrURL,
		ExpiresIn: 180,
		Tip:       "请使用中国移动云盘 App 扫描二维码",
		State:     map[string]string{"qr_code_id": resp.Data.QRCodeID},
	}, nil
}

// PollQR checks Cloud 139 QR scan status.
func (d *Driver) PollQR(ctx context.Context, c *http.Client, state map[string]string) (*drv.QRPollResult, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/hcy/auth/qr/query", map[string]string{
		"qrCodeId": state["qr_code_id"],
	}, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("HTTP %d", status)}, nil
	}
	var resp struct {
		Data struct {
			Status        string `json:"status"` // WAITING, SCANNED, CONFIRMED, EXPIRED
			Authorization string `json:"authorization"`
			Account       string `json:"account"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "移动云盘查询扫码状态"); err != nil {
		return nil, err
	}
	switch strings.ToUpper(resp.Data.Status) {
	case "WAITING", "":
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	case "SCANNED":
		return &drv.QRPollResult{Status: drv.QRStatusScanned, Message: "已扫码，请在移动云盘 App 确认"}, nil
	case "CONFIRMED":
		if strings.TrimSpace(resp.Data.Authorization) == "" {
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: "移动云盘扫码确认成功但未返回凭据"}, nil
		}
		acct := resp.Data.Account
		if acct == "" {
			acct = "cloud139"
		}
		return &drv.QRPollResult{
			Status: drv.QRStatusConfirmed,
			Login: &drv.LoginResult{
				ServerID: "cloud139://" + acct,
				Name:     "移动云盘 (" + acct + ")",
				UserName: acct,
				Token:    resp.Data.Authorization,
				Extra: map[string]string{
					"authorization": resp.Data.Authorization,
					"account":       acct,
					"cloud_id":      "",
				},
			},
		}, nil
	default:
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "二维码已过期"}, nil
	}
}

// SendSMS sends an SMS verification code for Cloud 139 login.
func (d *Driver) SendSMS(ctx context.Context, c *http.Client, phone string) (*drv.SMSStartResult, error) {
	phone = strings.TrimSpace(phone)
	if phone == "" {
		return nil, source.Msg("请输入手机号")
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/hcy/auth/sms/send", map[string]string{
		"phone": phone,
	}, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("发送短信验证码失败 (HTTP %d)", status)
	}
	var resp struct {
		Code    string `json:"code"`
		Message string `json:"message"`
		Data    struct {
			SessionID string `json:"sessionId"`
			Cooldown  int    `json:"cooldown"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "移动云盘发送短信"); err != nil {
		return nil, err
	}
	sid := resp.Data.SessionID
	if sid == "" {
		sid = fmt.Sprintf("sms-%d", time.Now().UnixNano())
	}
	cooldown := resp.Data.Cooldown
	if cooldown <= 0 {
		cooldown = 60
	}
	return &drv.SMSStartResult{
		SessionID:    sid,
		CooldownSecs: cooldown,
		State:        map[string]string{"phone": phone, "session_id": sid},
	}, nil
}

// LoginSMS completes SMS verification code login for Cloud 139.
func (d *Driver) LoginSMS(ctx context.Context, c *http.Client, sessionID, phone, code string, _ map[string]string) (*drv.LoginResult, error) {
	phone = strings.TrimSpace(phone)
	code = strings.TrimSpace(code)
	if phone == "" || code == "" {
		return nil, source.Auth("手机号和验证码不能为空")
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/hcy/auth/sms/login", map[string]string{
		"sessionId": sessionID,
		"phone":     phone,
		"code":      code,
	}, nil)
	if err != nil {
		return nil, err
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return nil, source.Auth("短信验证码错误或已过期")
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("移动云盘短信登录服务异常 (HTTP %d)", status)
	}
	var resp struct {
		Code    string `json:"code"`
		Message string `json:"message"`
		Data    struct {
			Authorization string `json:"authorization"`
			Account       string `json:"account"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "移动云盘短信登录"); err != nil {
		return nil, err
	}
	if resp.Data.Authorization == "" {
		return nil, source.Auth("移动云盘短信登录失败: %s", resp.Message)
	}
	acct := resp.Data.Account
	if acct == "" {
		acct = phone
	}
	return &drv.LoginResult{
		ServerID: "cloud139://" + acct,
		Name:     "移动云盘 (" + acct + ")",
		UserName: acct,
		Token:    resp.Data.Authorization,
		Extra: map[string]string{
			"authorization": resp.Data.Authorization,
			"account":       acct,
			"cloud_id":      "",
		},
	}, nil
}

// LoginPassword authenticates with Cloud 139 username/password (with auto-renew support on 401).
func (d *Driver) LoginPassword(ctx context.Context, c *http.Client, _, username, password string, extra map[string]string) (*drv.LoginResult, error) {
	username = strings.TrimSpace(username)
	if username == "" || password == "" {
		return nil, source.Auth("请输入移动云盘账号和密码")
	}
	auth, err := d.passwordAuth(ctx, c, username, password)
	if err != nil {
		return nil, err
	}
	name := "移动云盘 (" + username + ")"
	if extra != nil && strings.TrimSpace(extra["name"]) != "" {
		name = strings.TrimSpace(extra["name"])
	}
	return &drv.LoginResult{
		ServerID: "cloud139://" + username,
		Name:     name,
		UserName: username,
		Password: password,
		Token:    auth,
		Extra: map[string]string{
			"authorization": auth,
			"account":       username,
			"cloud_id":      "",
		},
	}, nil
}

func (d *Driver) passwordAuth(ctx context.Context, c *http.Client, username, password string) (string, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/hcy/auth/password/login", map[string]string{
		"account":  username,
		"password": password,
	}, nil)
	if err != nil {
		return "", err
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return "", source.Auth("移动云盘账号或密码错误")
	}
	if status < 200 || status >= 300 {
		return "", source.Msg("移动云盘账密登录服务异常 (HTTP %d)", status)
	}
	var resp struct {
		Message string `json:"message"`
		Data    struct {
			Authorization string `json:"authorization"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "移动云盘账密登录"); err != nil {
		return "", err
	}
	if resp.Data.Authorization == "" {
		return "", source.Auth("移动云盘账密登录失败: %s", resp.Message)
	}
	return resp.Data.Authorization, nil
}

// LoginCookie validates an Authorization token or Cookie for Cloud 139.
func (d *Driver) LoginCookie(ctx context.Context, c *http.Client, cookie, name string, _ map[string]string) (*drv.LoginResult, error) {
	cookie = strings.TrimSpace(cookie)
	if cookie == "" {
		return nil, source.Auth("移动云盘 Authorization / Cookie 不能为空")
	}
	extra := map[string]string{"cloud_id": ""}
	if strings.HasPrefix(cookie, "Basic ") || strings.HasPrefix(cookie, "Bearer ") || !strings.Contains(cookie, "=") {
		extra["authorization"] = cookie
	} else {
		cookie = drv.SanitizeCookie(cookie)
		extra["cookie"] = cookie
		if auth := drv.ExtractCookieKey(cookie, "authorization"); auth != "" {
			extra["authorization"] = auth
		}
	}
	serverID := "cloud139://default"
	srv := &source.Server{ID: serverID, Token: &cookie, Extra: extra}
	if err := d.ProbeRoot(ctx, c, srv, ""); err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "移动云盘"
	}
	return &drv.LoginResult{
		ServerID: serverID,
		Name:     display,
		UserName: "cloud139",
		Token:    cookie,
		Extra:    extra,
	}, nil
}

// ListSpaces lists personal_new space and all family cloud spaces.
func (d *Driver) ListSpaces(ctx context.Context, c *http.Client, s *source.Server) ([]drv.Space, error) {
	spaces := []drv.Space{{ID: personalSpaceID, Name: "个人云", Type: "personal"}}
	payload := map[string]any{}
	bodyBytes, _ := json.Marshal(payload)
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.APIBase+"/hcy/family/list", payload, d.signedHeaders(s, string(bodyBytes)))
	if err != nil {
		return spaces, nil
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, err
	}
	var resp struct {
		Data struct {
			CloudList []struct {
				CloudID   string `json:"cloudID"`
				CloudName string `json:"cloudName"`
			} `json:"cloudList"`
		} `json:"data"`
	}
	if json.Unmarshal(raw, &resp) == nil {
		for _, cl := range resp.Data.CloudList {
			if cl.CloudID != "" {
				spaces = append(spaces, drv.Space{
					ID:   cl.CloudID,
					Name: cl.CloudName,
					Type: "family",
				})
			}
		}
	}
	return spaces, nil
}

// SetSpace switches between personal cloud and a family cloud.
func (d *Driver) SetSpace(_ context.Context, _ *source.Server, spaceID string) (map[string]string, error) {
	spaceID = strings.TrimSpace(spaceID)
	if spaceID == "" || spaceID == personalSpaceID {
		return map[string]string{"cloud_id": ""}, nil
	}
	return map[string]string{"cloud_id": spaceID}, nil
}

func (d *Driver) ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error {
	_, err := d.ListDir(ctx, c, s, rootID)
	return err
}

func (d *Driver) refreshForServer(ctx context.Context, c *http.Client, s *source.Server) error {
	if s.Username == nil || *s.Username == "" || s.Password == nil || *s.Password == "" {
		return source.Auth("移动云盘鉴权已失效，请重新登录")
	}
	updates, err := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
		auth, aerr := d.passwordAuth(ctx, c, *s.Username, *s.Password)
		if aerr != nil {
			return nil, aerr
		}
		return map[string]string{"authorization": auth, "access_token": auth}, nil
	})
	if err != nil {
		return err
	}
	if auth := updates["authorization"]; auth != "" {
		if s.Extra == nil {
			s.Extra = map[string]string{}
		}
		s.Extra["authorization"] = auth
		s.Token = &auth
	}
	return nil
}

func (d *Driver) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	nodes, needRenew, err := d.listDirOnce(ctx, c, s, dirID)
	if err != nil && needRenew && s.Username != nil && *s.Username != "" && s.Password != nil && *s.Password != "" {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		nodes, _, err = d.listDirOnce(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *Driver) listDirOnce(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, bool, error) {
	parentID := strings.TrimSpace(dirID)
	if parentID == "" || parentID == "0" || strings.EqualFold(parentID, "root") {
		parentID = "/"
	}
	cloudID := drv.ExtraGet(s, "cloud_id")
	endpoint := d.APIBase + "/hcy/file/list"
	if cloudID != "" {
		endpoint = d.APIBase + "/hcy/family/file/list"
	}

	const maxPages = 50
	var out []drv.FileNode
	cursor := ""
	seenCursors := map[string]bool{}

	for page := 0; page < maxPages; page++ {
		if page > 0 {
			if err := d.rl.Wait(ctx, s.ID); err != nil {
				return nil, false, err
			}
		}
		pageInfo := map[string]any{"pageSize": 200}
		if cursor != "" {
			pageInfo["pageCursor"] = cursor
		}
		payload := map[string]any{
			"parentFileId":   parentID,
			"pageInfo":       pageInfo,
			"orderBy":        "name",
			"orderDirection": "ASC",
		}
		if cloudID != "" {
			payload["cloudID"] = cloudID
		}
		bodyBytes, _ := json.Marshal(payload)
		raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, endpoint, payload, d.signedHeaders(s, string(bodyBytes)))
		if err != nil {
			return nil, false, err
		}
		if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
			return nil, status == http.StatusUnauthorized, err
		}

		var resp struct {
			Code    string `json:"code"`
			Message string `json:"message"`
			Data    struct {
				NextPageCursor string `json:"nextPageCursor"`
				Items          []struct {
					FileID    string `json:"fileId"`
					Name      string `json:"name"`
					Type      string `json:"type"` // folder / file
					Size      int64  `json:"size"`
					UpdatedAt string `json:"updatedAt"`
					MD5       string `json:"contentHash"`
				} `json:"items"`
			} `json:"data"`
		}
		if err := drv.UnmarshalJSON(raw, &resp, "移动云盘列目录"); err != nil {
			return nil, false, err
		}
		if resp.Code == "401" || resp.Code == "0001" {
			return nil, true, source.Auth("移动云盘鉴权已失效: %s", resp.Message)
		}
		if resp.Code != "" && resp.Code != "0000" {
			return nil, false, source.Msg("移动云盘列目录失败(%s): %s", resp.Code, resp.Message)
		}

		for _, item := range resp.Data.Items {
			var modUnix int64
			if item.UpdatedAt != "" {
				if t, err := time.Parse(time.RFC3339, item.UpdatedAt); err == nil {
					modUnix = t.Unix()
				}
			}
			out = append(out, drv.FileNode{
				ID:       item.FileID,
				Name:     item.Name,
				RelPath:  item.Name,
				IsDir:    item.Type == "folder",
				Size:     item.Size,
				ModTime:  modUnix,
				ETag:     item.MD5,
				ParentID: parentID,
			})
		}
		if resp.Data.NextPageCursor == "" || seenCursors[resp.Data.NextPageCursor] {
			break
		}
		seenCursors[resp.Data.NextPageCursor] = true
		cursor = resp.Data.NextPageCursor
	}
	return out, false, nil
}

func (d *Driver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	rp, needRenew, err := d.resolvePlayOnce(ctx, c, s, node)
	if err != nil && needRenew && s.Username != nil && *s.Username != "" && s.Password != nil && *s.Password != "" {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		rp, _, err = d.resolvePlayOnce(ctx, c, s, node)
	}
	return rp, err
}

func (d *Driver) resolvePlayOnce(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode) (*source.ResolvedPlay, bool, error) {
	cloudID := drv.ExtraGet(s, "cloud_id")
	payload := map[string]any{"fileId": node.ID}
	endpoint := d.APIBase + "/hcy/file/getDownloadUrl"
	if cloudID != "" {
		payload["cloudID"] = cloudID
		endpoint = d.APIBase + "/hcy/family/file/getDownloadUrl"
	}
	bodyBytes, _ := json.Marshal(payload)
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, endpoint, payload, d.signedHeaders(s, string(bodyBytes)))
	if err != nil {
		return nil, false, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status == http.StatusUnauthorized, err
	}

	var resp struct {
		Code    string `json:"code"`
		Message string `json:"message"`
		Data    struct {
			URL string `json:"url"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "移动云盘获取直链"); err != nil {
		return nil, false, err
	}
	if resp.Code == "401" || resp.Code == "0001" {
		return nil, true, source.Auth("移动云盘鉴权已失效: %s", resp.Message)
	}
	if resp.Data.URL == "" {
		return nil, false, source.Msg("移动云盘获取直链失败(%s): %s", resp.Code, resp.Message)
	}
	rp := source.Simple(resp.Data.URL, node.Name, map[string]string{
		"Referer": "https://yun.139.com/",
	})
	return &rp, false, nil
}
