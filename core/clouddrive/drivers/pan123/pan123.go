package pan123

import (
	"context"
	"encoding/json"
	"fmt"
	"hash/crc32"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"linplayer/core/clouddrive/drv"
	"linplayer/core/source"
)

const Kind = "123pan"

const (
	defaultAPIBase = "https://www.123pan.com"
	appVersion     = "3"
	platform       = "web"
)

// Driver implements 123 Cloud Drive (password, QR, token login + dynamic request signing).
type Driver struct {
	APIBase string
	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// New creates a 123pan driver instance.
func New(persist drv.PersistFunc) *Driver {
	return &Driver{
		APIBase: defaultAPIBase,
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
		Name:               "123 云盘",
		LoginModes:         []string{drv.LoginModePassword, drv.LoginModeQR, drv.LoginModeToken},
		SupportsSpaces:     false,
		DefaultSafeThreads: 4,
		DefaultMinDelay:    300 * time.Millisecond,
		DefaultMinDelayMs:  300,
		SupportsSubtitle:   true,
	}
}

func (d *Driver) TakeRotatedCredentials(serverID string) map[string]string {
	return d.rotator.TakeRotatedCredentials(serverID)
}

// signPath computes the 123pan dynamic request signature parameter (CRC32-based timestamp signature).
func signPath(apiPath string, now time.Time) (string, string) {
	ts := strconv.FormatInt(now.Unix(), 10)
	randStr := strconv.FormatInt(now.UnixNano()%1000000, 10)
	// Standard 123pan web signature key + path hash.
	raw := fmt.Sprintf("%s|%s|%s|%s|%s", ts, randStr, apiPath, platform, appVersion)
	c1 := crc32.ChecksumIEEE([]byte(raw))
	sigVal := fmt.Sprintf("%s-%s-%d", ts, randStr, c1)
	key := strconv.FormatUint(uint64(crc32.ChecksumIEEE([]byte(ts+platform))), 10)
	return key, sigVal
}

// LoginPassword authenticates with 123pan using phone/email and password.
func (d *Driver) LoginPassword(ctx context.Context, c *http.Client, _, username, password string, extra map[string]string) (*drv.LoginResult, error) {
	username = strings.TrimSpace(username)
	if username == "" || password == "" {
		return nil, source.Auth("请输入 123 云盘账号和密码")
	}
	tok, err := d.signIn(ctx, c, username, password)
	if err != nil {
		return nil, err
	}
	name := "123 云盘 (" + username + ")"
	if extra != nil && strings.TrimSpace(extra["name"]) != "" {
		name = strings.TrimSpace(extra["name"])
	}
	return &drv.LoginResult{
		ServerID: "123pan://" + username,
		Name:     name,
		UserName: username,
		Password: password,
		Token:    tok,
		Extra: map[string]string{
			"access_token": tok,
		},
	}, nil
}

func (d *Driver) signIn(ctx context.Context, c *http.Client, username, password string) (string, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, d.APIBase+"/b/api/user/sign_in", map[string]any{
		"passport": username,
		"password": password,
		"remember": true,
	}, map[string]string{
		"Platform":    platform,
		"App-Version": appVersion,
	})
	if err != nil {
		return "", err
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return "", source.Auth("123 云盘账号或密码错误")
	}
	var resp struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    struct {
			Token string `json:"token"`
		} `json:"data"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return "", err
	}
	if resp.Code != 200 || resp.Data.Token == "" {
		return "", source.Auth("123 云盘登录失败(%d): %s", resp.Code, resp.Message)
	}
	return resp.Data.Token, nil
}

// StartQR initiates 123pan App QR login.
func (d *Driver) StartQR(ctx context.Context, c *http.Client, _ string) (*drv.QRStartResult, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, d.APIBase+"/b/api/user/qrcode/generate", nil, map[string]string{
		"Platform":    platform,
		"App-Version": appVersion,
	})
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("123 云盘获取二维码失败 (HTTP %d)", status)
	}
	var resp struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    struct {
			QRCodeID  string `json:"qrcode_id"`
			QRCodeURL string `json:"qrcode_url"`
		} `json:"data"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	if resp.Code != 0 && resp.Code != 200 {
		return nil, source.Msg("123 云盘获取二维码失败: %s", resp.Message)
	}
	qrURL := resp.Data.QRCodeURL
	if qrURL == "" && resp.Data.QRCodeID != "" {
		qrURL = "https://www.123pan.com/qrlogin?id=" + url.QueryEscape(resp.Data.QRCodeID)
	}
	return &drv.QRStartResult{
		QRURL:     qrURL,
		ExpiresIn: 180,
		Tip:       "请使用 123 云盘 App 扫描二维码",
		State:     map[string]string{"qrcode_id": resp.Data.QRCodeID},
	}, nil
}

// PollQR checks 123pan QR scan status.
func (d *Driver) PollQR(ctx context.Context, c *http.Client, state map[string]string) (*drv.QRPollResult, error) {
	qid := state["qrcode_id"]
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet,
		d.APIBase+"/b/api/user/qrcode/status?qrcode_id="+url.QueryEscape(qid), nil, map[string]string{
			"Platform":    platform,
			"App-Version": appVersion,
		})
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("HTTP %d", status)}, nil
	}
	var resp struct {
		Code int `json:"code"`
		Data struct {
			Status   int    `json:"status"` // 0=waiting, 1=scanned, 2=confirmed, 3=expired
			Token    string `json:"token"`
			UserName string `json:"username"`
		} `json:"data"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	switch resp.Data.Status {
	case 0:
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	case 1:
		return &drv.QRPollResult{Status: drv.QRStatusScanned, Message: "已扫码，请在 123 云盘 App 确认"}, nil
	case 2:
		user := resp.Data.UserName
		if user == "" {
			user = "123pan"
		}
		return &drv.QRPollResult{
			Status: drv.QRStatusConfirmed,
			Login: &drv.LoginResult{
				ServerID: "123pan://" + user,
				Name:     "123 云盘 (" + user + ")",
				UserName: user,
				Token:    resp.Data.Token,
				Extra:    map[string]string{"access_token": resp.Data.Token},
			},
		}, nil
	default:
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "二维码已过期"}, nil
	}
}

// LoginToken authenticates with a 123pan JWT access token.
func (d *Driver) LoginToken(ctx context.Context, c *http.Client, refreshToken, _, name string) (*drv.LoginResult, error) {
	tok := strings.TrimSpace(refreshToken)
	if tok == "" {
		return nil, source.Auth("缺少 123 云盘 Token")
	}
	srv := &source.Server{
		ID:    "123pan://token",
		Token: &tok,
		Extra: map[string]string{"access_token": tok},
	}
	if err := d.ProbeRoot(ctx, c, srv, ""); err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "123 云盘"
	}
	return &drv.LoginResult{
		ServerID: "123pan://token",
		Name:     display,
		UserName: "123pan",
		Token:    tok,
		Extra:    map[string]string{"access_token": tok},
	}, nil
}

func (d *Driver) tokenOf(s *source.Server) string {
	if t := drv.ExtraGet(s, "access_token"); t != "" {
		return t
	}
	if s.Token != nil {
		return *s.Token
	}
	return ""
}

func (d *Driver) ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error {
	_, err := d.ListDir(ctx, c, s, rootID)
	return err
}

func (d *Driver) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	nodes, needRenew, err := d.listDirOnce(ctx, c, s, dirID)
	if err != nil && needRenew && s.Username != nil && *s.Username != "" && s.Password != nil && *s.Password != "" {
		updates, rerr := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
			tok, aerr := d.signIn(ctx, c, *s.Username, *s.Password)
			if aerr != nil {
				return nil, aerr
			}
			return map[string]string{"access_token": tok}, nil
		})
		if rerr != nil {
			return nil, rerr
		}
		if tok := updates["access_token"]; tok != "" {
			if s.Extra == nil {
				s.Extra = map[string]string{}
			}
			s.Extra["access_token"] = tok
			s.Token = &tok
		}
		nodes, _, err = d.listDirOnce(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *Driver) listDirOnce(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, bool, error) {
	parentID := strings.TrimSpace(dirID)
	if parentID == "" || parentID == "/" {
		parentID = "0"
	}
	apiPath := "/b/api/file/list/new"
	sk, sv := signPath(apiPath, time.Now())
	endpoint := fmt.Sprintf("%s%s?driveId=0&limit=100&next=0&orderBy=file_name&orderDirection=asc&parentFileId=%s&trashed=false&Page=1&%s=%s",
		d.APIBase, apiPath, url.QueryEscape(parentID), url.QueryEscape(sk), url.QueryEscape(sv))

	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, map[string]string{
		"Authorization": "Bearer " + d.tokenOf(s),
		"Platform":      platform,
		"App-Version":   appVersion,
	})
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
			InfoList []struct {
				FileId     int64  `json:"FileId"`
				FileName   string `json:"FileName"`
				Type       int    `json:"Type"` // 1=folder, 0=file
				Size       int64  `json:"Size"`
				Etag       string `json:"Etag"`
				S3KeyFlag  string `json:"S3KeyFlag"`
				UpdateAt   string `json:"UpdateAt"`
				DownloadUrl string `json:"DownloadUrl"`
			} `json:"InfoList"`
		} `json:"data"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, false, err
	}
	if resp.Code == 401 {
		return nil, true, source.Auth("123 云盘 Token 已过期")
	}
	if resp.Code != 0 {
		return nil, false, source.Msg("123 云盘列目录失败(%d): %s", resp.Code, resp.Message)
	}

	out := make([]drv.FileNode, 0, len(resp.Data.InfoList))
	for _, item := range resp.Data.InfoList {
		var modUnix int64
		if item.UpdateAt != "" {
			if t, err := time.Parse(time.RFC3339, item.UpdateAt); err == nil {
				modUnix = t.Unix()
			}
		}
		metaRaw, _ := json.Marshal(map[string]any{
			"file_id":     item.FileId,
			"etag":        item.Etag,
			"s3_key_flag": item.S3KeyFlag,
			"size":        item.Size,
		})
		out = append(out, drv.FileNode{
			ID:       strconv.FormatInt(item.FileId, 10),
			Name:     item.FileName,
			RelPath:  item.FileName,
			IsDir:    item.Type == 1,
			Size:     item.Size,
			ModTime:  modUnix,
			ETag:     item.Etag,
			ParentID: parentID,
			Raw:      metaRaw,
		})
	}
	return out, false, nil
}

func (d *Driver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	var meta struct {
		FileID    int64  `json:"file_id"`
		Etag      string `json:"etag"`
		S3KeyFlag string `json:"s3_key_flag"`
		Size      int64  `json:"size"`
	}
	_ = json.Unmarshal(node.Raw, &meta)
	if meta.FileID == 0 {
		meta.FileID, _ = strconv.ParseInt(node.ID, 10, 64)
	}

	apiPath := "/b/api/file/download_info"
	sk, sv := signPath(apiPath, time.Now())
	endpoint := fmt.Sprintf("%s%s?%s=%s", d.APIBase, apiPath, url.QueryEscape(sk), url.QueryEscape(sv))

	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, endpoint, map[string]any{
		"driveId":   0,
		"etag":      meta.Etag,
		"fileId":    meta.FileID,
		"s3keyFlag": meta.S3KeyFlag,
		"type":      0,
		"fileName":  node.Name,
		"size":      meta.Size,
	}, map[string]string{
		"Authorization": "Bearer " + d.tokenOf(s),
		"Platform":      platform,
		"App-Version":   appVersion,
	})
	if err != nil {
		return nil, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, err
	}

	var resp struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    struct {
			DownloadURL string `json:"DownloadUrl"`
		} `json:"data"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	if resp.Code == 401 {
		return nil, source.Auth("123 云盘 Token 已过期")
	}
	if resp.Code != 0 || resp.Data.DownloadURL == "" {
		return nil, source.Msg("123 云盘获取直链失败(%d): %s", resp.Code, resp.Message)
	}
	rp := source.Simple(resp.Data.DownloadURL, node.Name, map[string]string{
		"Referer": "https://www.123pan.com/",
	})
	return &rp, nil
}
