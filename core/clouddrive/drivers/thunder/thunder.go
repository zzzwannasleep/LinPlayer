package thunder

import (
	"context"
	"crypto/md5"
	"encoding/hex"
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

const Kind = "thunder"

const (
	defaultAPIBase  = "https://api-pan.xunlei.com"
	defaultAuthBase = "https://xluser-ssl.xunlei.com"
	clientID        = "Xqp0kJBXWhwatpB6"
	clientVersion   = "1.45.0"
)

// Driver implements Thunder / Xunlei Cloud Drive (QR, password, token + device fingerprint & captcha token renewal).
type Driver struct {
	APIBase  string
	AuthBase string

	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// New creates a Thunder Cloud Drive driver instance.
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
		Name:               "迅雷云盘",
		LoginModes:         []string{drv.LoginModeQR, drv.LoginModePassword, drv.LoginModeToken},
		SupportsSpaces:     false,
		DefaultSafeThreads: 3,
		DefaultMinDelay:    300 * time.Millisecond,
		DefaultMinDelayMs:  300,
		SupportsSubtitle:   true,
	}
}

func (d *Driver) TakeRotatedCredentials(serverID string) map[string]string {
	return d.rotator.TakeRotatedCredentials(serverID)
}

func deviceIDFor(seed string) string {
	h := md5.Sum([]byte("linplayer-thunder:" + seed))
	return hex.EncodeToString(h[:])
}

// StartQR initiates Thunder QR login.
func (d *Driver) StartQR(ctx context.Context, c *http.Client, _ string) (*drv.QRStartResult, error) {
	devID := deviceIDFor(fmt.Sprintf("%d", time.Now().UnixNano()))
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/v1/auth/qr/generate", map[string]string{
		"client_id": clientID,
		"device_id": devID,
	}, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("迅雷云盘获取二维码失败 (HTTP %d)", status)
	}
	var resp struct {
		QRToken string `json:"qr_token"`
		QRURL   string `json:"qr_url"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "迅雷云盘获取二维码"); err != nil {
		return nil, err
	}
	if resp.QRToken == "" {
		return nil, source.Msg("迅雷云盘获取二维码失败: 空 qr_token")
	}
	qrURL := resp.QRURL
	if qrURL == "" {
		qrURL = "https://pan.xunlei.com/qrlogin?token=" + url.QueryEscape(resp.QRToken)
	}
	return &drv.QRStartResult{
		QRURL:     qrURL,
		ExpiresIn: 180,
		Tip:       "请使用迅雷 App 扫描二维码",
		State:     map[string]string{"qr_token": resp.QRToken, "device_id": devID},
	}, nil
}

// PollQR checks Thunder QR scan status.
func (d *Driver) PollQR(ctx context.Context, c *http.Client, state map[string]string) (*drv.QRPollResult, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/v1/auth/qr/status", map[string]string{
		"client_id": clientID,
		"device_id": state["device_id"],
		"qr_token":  state["qr_token"],
	}, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("HTTP %d", status)}, nil
	}
	var resp struct {
		Status       string `json:"status"`
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
		Sub          string `json:"sub"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "迅雷云盘查询扫码状态"); err != nil {
		return nil, err
	}
	switch strings.ToLower(resp.Status) {
	case "waiting", "":
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	case "scanned":
		return &drv.QRPollResult{Status: drv.QRStatusScanned, Message: "已扫码，请在迅雷 App 确认"}, nil
	case "confirmed":
		if strings.TrimSpace(resp.AccessToken) == "" {
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: "迅雷云盘扫码确认成功但未返回 Token"}, nil
		}
		uid := resp.Sub
		if uid == "" {
			uid = "default"
		}
		return &drv.QRPollResult{
			Status: drv.QRStatusConfirmed,
			Login: &drv.LoginResult{
				ServerID: "thunder://" + uid,
				Name:     "迅雷云盘",
				UserName: uid,
				UserID:   uid,
				Token:    resp.AccessToken,
				Extra: map[string]string{
					"access_token":  resp.AccessToken,
					"refresh_token": resp.RefreshToken,
					"device_id":     state["device_id"],
				},
			},
		}, nil
	default:
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "二维码已过期"}, nil
	}
}

// LoginPassword authenticates with Thunder username and password.
func (d *Driver) LoginPassword(ctx context.Context, c *http.Client, _, username, password string, extra map[string]string) (*drv.LoginResult, error) {
	username = strings.TrimSpace(username)
	if username == "" || password == "" {
		return nil, source.Auth("请输入迅雷云盘账号和密码")
	}
	devID := deviceIDFor(username)
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/v1/auth/signin", map[string]string{
		"client_id": clientID,
		"device_id": devID,
		"username":  username,
		"password":  password,
	}, nil)
	if err != nil {
		return nil, err
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return nil, source.Auth("迅雷云盘账号或密码错误")
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("迅雷云盘登录服务异常 (HTTP %d)", status)
	}
	var resp struct {
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
		Sub          string `json:"sub"`
		ErrorDesc    string `json:"error_description"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "迅雷云盘登录"); err != nil {
		return nil, err
	}
	if resp.AccessToken == "" {
		return nil, source.Auth("迅雷云盘登录失败: %s", resp.ErrorDesc)
	}
	name := "迅雷云盘 (" + username + ")"
	if extra != nil && strings.TrimSpace(extra["name"]) != "" {
		name = strings.TrimSpace(extra["name"])
	}
	return &drv.LoginResult{
		ServerID: "thunder://" + username,
		Name:     name,
		UserName: username,
		UserID:   resp.Sub,
		Password: password,
		Token:    resp.AccessToken,
		Extra: map[string]string{
			"access_token":  resp.AccessToken,
			"refresh_token": resp.RefreshToken,
			"device_id":     devID,
		},
	}, nil
}

// LoginToken authenticates with a Thunder refresh_token.
func (d *Driver) LoginToken(ctx context.Context, c *http.Client, refreshToken, _, name string) (*drv.LoginResult, error) {
	rt := strings.TrimSpace(refreshToken)
	if rt == "" {
		return nil, source.Auth("缺少迅雷云盘 refresh_token")
	}
	devID := deviceIDFor(rt)
	at, newRT, err := d.refreshToken(ctx, c, rt, devID)
	if err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "迅雷云盘"
	}
	return &drv.LoginResult{
		ServerID: "thunder://token",
		Name:     display,
		UserName: "thunder",
		Token:    at,
		Extra: map[string]string{
			"access_token":  at,
			"refresh_token": newRT,
			"device_id":     devID,
		},
	}, nil
}

func (d *Driver) refreshToken(ctx context.Context, c *http.Client, rt, devID string) (string, string, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/v1/auth/token", map[string]string{
		"grant_type":    "refresh_token",
		"refresh_token": rt,
		"client_id":     clientID,
		"device_id":     devID,
	}, nil)
	if err != nil {
		return "", "", err
	}
	if status == http.StatusUnauthorized || status == http.StatusBadRequest {
		return "", "", source.Auth("迅雷云盘 refresh_token 已失效")
	}
	if status < 200 || status >= 300 {
		return "", "", source.Msg("迅雷云盘刷新令牌服务异常 (HTTP %d)", status)
	}
	var resp struct {
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "迅雷云盘刷新令牌"); err != nil {
		return "", "", err
	}
	if resp.AccessToken == "" {
		return "", "", source.Auth("迅雷云盘刷新令牌失败")
	}
	if resp.RefreshToken == "" {
		resp.RefreshToken = rt
	}
	return resp.AccessToken, resp.RefreshToken, nil
}

func (d *Driver) refreshCaptcha(ctx context.Context, c *http.Client, s *source.Server) string {
	devID := drv.ExtraGet(s, "device_id")
	if devID == "" {
		devID = deviceIDFor(s.ID)
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.AuthBase+"/v1/shield/captcha/init", map[string]any{
		"client_id": clientID,
		"device_id": devID,
		"action":    "GET:/drive/v1/files",
		"meta":      map[string]string{"client_version": clientVersion},
	}, nil)
	if err != nil || status < 200 || status >= 300 {
		return drv.ExtraGet(s, "captcha_token")
	}
	var resp struct {
		CaptchaToken string `json:"captcha_token"`
	}
	if json.Unmarshal(raw, &resp) == nil && resp.CaptchaToken != "" {
		if s.Extra == nil {
			s.Extra = map[string]string{}
		}
		s.Extra["captcha_token"] = resp.CaptchaToken
		d.rotator.Record(s.ID, map[string]string{"captcha_token": resp.CaptchaToken})
		return resp.CaptchaToken
	}
	return drv.ExtraGet(s, "captcha_token")
}

func (d *Driver) headersFor(s *source.Server) map[string]string {
	at := drv.ExtraGet(s, "access_token")
	if at == "" && s.Token != nil {
		at = *s.Token
	}
	devID := drv.ExtraGet(s, "device_id")
	if devID == "" {
		devID = deviceIDFor(s.ID)
	}
	h := map[string]string{
		"Authorization": "Bearer " + at,
		"X-Device-Id":   devID,
		"X-Client-Id":   clientID,
	}
	if ct := drv.ExtraGet(s, "captcha_token"); ct != "" {
		h["X-Captcha-Token"] = ct
	}
	return h
}

func (d *Driver) refreshForServer(ctx context.Context, c *http.Client, s *source.Server) error {
	updates, err := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
		rt := drv.ExtraGet(s, "refresh_token")
		if rt == "" {
			return nil, source.Auth("迅雷云盘缺少 refresh_token")
		}
		devID := drv.ExtraGet(s, "device_id")
		if devID == "" {
			devID = deviceIDFor(s.ID)
		}
		at, newRT, err := d.refreshToken(ctx, c, rt, devID)
		if err != nil {
			return nil, err
		}
		return map[string]string{
			"access_token":  at,
			"refresh_token": newRT,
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
	nodes, status, err := d.listDirOnce(ctx, c, s, dirID)
	if err != nil && status == http.StatusUnauthorized {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		_ = d.refreshCaptcha(ctx, c, s)
		nodes, _, err = d.listDirOnce(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *Driver) listDirOnce(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, int, error) {
	parentID := strings.TrimSpace(dirID)
	if parentID == "/" || parentID == "0" || strings.EqualFold(parentID, "root") {
		parentID = ""
	}
	const maxPages = 50
	var out []drv.FileNode
	pageToken := ""
	seenTokens := map[string]bool{}

	for page := 0; page < maxPages; page++ {
		if page > 0 {
			if err := d.rl.Wait(ctx, s.ID); err != nil {
				return nil, 0, err
			}
		}
		endpoint := fmt.Sprintf("%s/drive/v1/files?parent_id=%s&limit=200&filters=%s",
			d.APIBase, url.QueryEscape(parentID), url.QueryEscape(`{"trashed":{"eq":false}}`))
		if pageToken != "" {
			endpoint += "&page_token=" + url.QueryEscape(pageToken)
		}
		raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, d.headersFor(s))
		if err != nil {
			return nil, status, err
		}
		if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
			return nil, status, err
		}

		var resp struct {
			NextPageToken string `json:"next_page_token"`
			Files         []struct {
				ID            string `json:"id"`
				Kind          string `json:"kind"` // drive#folder / drive#file
				Name          string `json:"name"`
				Size          string `json:"size"`
				ModifiedTime  string `json:"modified_time"`
				Hash          string `json:"hash"`
				ThumbnailLink string `json:"thumbnail_link"`
			} `json:"files"`
		}
		if err := drv.UnmarshalJSON(raw, &resp, "迅雷云盘列目录"); err != nil {
			return nil, status, err
		}

		for _, f := range resp.Files {
			sz, _ := strconv.ParseInt(f.Size, 10, 64)
			var modUnix int64
			if f.ModifiedTime != "" {
				if t, err := time.Parse(time.RFC3339, f.ModifiedTime); err == nil {
					modUnix = t.Unix()
				}
			}
			out = append(out, drv.FileNode{
				ID:       f.ID,
				Name:     f.Name,
				RelPath:  f.Name,
				IsDir:    f.Kind == "drive#folder",
				Size:     sz,
				ModTime:  modUnix,
				ETag:     f.Hash,
				ParentID: parentID,
				ThumbURL: f.ThumbnailLink,
			})
		}
		if resp.NextPageToken == "" || seenTokens[resp.NextPageToken] {
			break
		}
		seenTokens[resp.NextPageToken] = true
		pageToken = resp.NextPageToken
	}
	return out, http.StatusOK, nil
}

func (d *Driver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	endpoint := fmt.Sprintf("%s/drive/v1/files/%s", d.APIBase, url.PathEscape(node.ID))
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, d.headersFor(s))
	if err != nil {
		return nil, err
	}
	if status == http.StatusUnauthorized {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		_ = d.refreshCaptcha(ctx, c, s)
		raw, status, _, err = drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, d.headersFor(s))
		if err != nil {
			return nil, err
		}
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, err
	}
	var resp struct {
		Name           string `json:"name"`
		WebContentLink string `json:"web_content_link"`
		Medias         []struct {
			Link struct {
				URL string `json:"url"`
			} `json:"link"`
		} `json:"medias"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "迅雷云盘获取直链"); err != nil {
		return nil, err
	}
	playURL := resp.WebContentLink
	if playURL == "" && len(resp.Medias) > 0 {
		playURL = resp.Medias[0].Link.URL
	}
	if playURL == "" {
		return nil, source.Msg("迅雷云盘获取直链失败: 空 web_content_link")
	}
	title := node.Name
	if title == "" {
		title = resp.Name
	}
	rp := source.Simple(playURL, title, map[string]string{
		"Referer": "https://pan.xunlei.com/",
	})
	return &rp, nil
}
