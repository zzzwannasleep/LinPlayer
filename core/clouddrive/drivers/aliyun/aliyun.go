package aliyun

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"

	"linplayer/core/clouddrive/drv"
	"linplayer/core/source"
)

const Kind = "aliyun"

const (
	defaultAPIBase     = "https://api.alipan.com"
	defaultOpenAPIBase = "https://openapi.alipan.com"
	defaultAuthBase    = "https://auth.alipan.com"
)

// Driver implements Aliyun Drive (TV QR unthrottled SVIP token + api.oplist.org + manual refresh_token).
type Driver struct {
	APIBase     string
	OpenAPIBase string
	AuthBase    string
	TVQRBase    string

	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// New creates an Aliyun Drive driver instance with singleflight one-time token rotation.
func New(persist drv.PersistFunc) *Driver {
	return &Driver{
		APIBase:     defaultAPIBase,
		OpenAPIBase: defaultOpenAPIBase,
		AuthBase:    defaultAuthBase,
		TVQRBase:    "https://passport.aliyundrive.com",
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
		Name:               "阿里云盘",
		LoginModes:         []string{drv.LoginModeQR, drv.LoginModeToken},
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

// StartQR initiates Aliyun Drive TV QR login (unthrottled SVIP TV token).
func (d *Driver) StartQR(ctx context.Context, c *http.Client, _ string) (*drv.QRStartResult, error) {
	endpoint := d.TVQRBase + "/newlogin/qrcode/generate.do?appName=aliyun_drive&fromSite=52&appEntrance=web"
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("阿里云盘获取二维码失败 (HTTP %d)", status)
	}
	var resp struct {
		Content struct {
			Data struct {
				CodeContent string `json:"codeContent"`
				CK          string `json:"ck"`
				T           int64  `json:"t"`
			} `json:"data"`
		} `json:"content"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "阿里云盘获取二维码"); err != nil {
		return nil, err
	}
	if resp.Content.Data.CodeContent == "" || resp.Content.Data.CK == "" {
		return nil, source.Msg("阿里云盘获取二维码失败: 空二维码内容")
	}
	return &drv.QRStartResult{
		QRURL:     resp.Content.Data.CodeContent,
		ExpiresIn: 300,
		Tip:       "请使用阿里云盘 App 扫码登录（TV 端通道）",
		State: map[string]string{
			"ck": resp.Content.Data.CK,
			"t":  fmt.Sprintf("%d", resp.Content.Data.T),
		},
	}, nil
}

// PollQR checks Aliyun Drive TV QR scan status.
func (d *Driver) PollQR(ctx context.Context, c *http.Client, state map[string]string) (*drv.QRPollResult, error) {
	endpoint := d.TVQRBase + "/newlogin/qrcode/query.do?appName=aliyun_drive&fromSite=52"
	raw, status, _, err := drv.DoForm(ctx, c, endpoint, url.Values{
		"t":  {state["t"]},
		"ck": {state["ck"]},
	}, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("HTTP %d", status)}, nil
	}
	var resp struct {
		Content struct {
			Data struct {
				QRCodeStatus string `json:"qrCodeStatus"`
				BizExt       string `json:"bizExt"`
				RefreshToken string `json:"refresh_token"`
				AccessToken  string `json:"access_token"`
				UserID       string `json:"user_id"`
				NickName     string `json:"nick_name"`
			} `json:"data"`
		} `json:"content"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "阿里云盘查询扫码状态"); err != nil {
		return nil, err
	}
	switch resp.Content.Data.QRCodeStatus {
	case "NEW":
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	case "SCANED":
		return &drv.QRPollResult{Status: drv.QRStatusScanned, Message: "已扫码，请在阿里云盘 App 确认"}, nil
	case "EXPIRED", "CANCELED":
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "二维码已过期或已取消"}, nil
	case "CONFIRMED":
		rt := resp.Content.Data.RefreshToken
		at := resp.Content.Data.AccessToken
		if rt == "" && at == "" && strings.TrimSpace(resp.Content.Data.BizExt) != "" {
			rt, at = extractTokensFromBizExt(resp.Content.Data.BizExt)
		}
		if rt == "" && at == "" {
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: "确认成功但未返回 token"}, nil
		}
		res, err := d.finalizeTokenLogin(ctx, c, at, rt, "tv", "", "")
		if err != nil {
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: err.Error()}, nil
		}
		return &drv.QRPollResult{Status: drv.QRStatusConfirmed, Login: res}, nil
	default:
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	}
}

var (
	reBizRefreshToken = regexp.MustCompile(`"refreshToken"\s*:\s*"([^"]+)"`)
	reBizAccessToken  = regexp.MustCompile(`"accessToken"\s*:\s*"([^"]+)"`)
)

// extractTokensFromBizExt decodes Aliyun passport's base64-encoded (or raw JSON) bizExt payload
// and extracts pds_login_result.refreshToken / accessToken. Falls back to regex extraction in case
// the decoded payload contains non-UTF-8 (GBK) Chinese nickname bytes.
func extractTokensFromBizExt(bizExt string) (refreshToken, accessToken string) {
	raw := strings.TrimSpace(bizExt)
	if raw == "" {
		return "", ""
	}
	var decoded []byte
	if strings.HasPrefix(raw, "{") {
		decoded = []byte(raw)
	} else {
		if b, err := base64.StdEncoding.DecodeString(raw); err == nil {
			decoded = b
		} else if b, err := base64.RawStdEncoding.DecodeString(raw); err == nil {
			decoded = b
		} else {
			decoded = []byte(raw)
		}
	}
	var payload struct {
		PDSLoginResult struct {
			RefreshToken string `json:"refreshToken"`
			AccessToken  string `json:"accessToken"`
		} `json:"pds_login_result"`
	}
	if json.Unmarshal(decoded, &payload) == nil {
		refreshToken = strings.TrimSpace(payload.PDSLoginResult.RefreshToken)
		accessToken = strings.TrimSpace(payload.PDSLoginResult.AccessToken)
		if refreshToken != "" || accessToken != "" {
			return refreshToken, accessToken
		}
	}
	text := string(decoded)
	if m := reBizRefreshToken.FindStringSubmatch(text); len(m) > 1 {
		refreshToken = strings.TrimSpace(m[1])
	}
	if m := reBizAccessToken.FindStringSubmatch(text); len(m) > 1 {
		accessToken = strings.TrimSpace(m[1])
	}
	return refreshToken, accessToken
}

// LoginToken authenticates using a refresh_token (via api.oplist.org or direct Aliyun token endpoint).
func (d *Driver) LoginToken(ctx context.Context, c *http.Client, refreshToken, authProxyBase, name string) (*drv.LoginResult, error) {
	refreshToken = strings.TrimSpace(refreshToken)
	if refreshToken == "" {
		return nil, source.Auth("缺少 refresh_token")
	}
	mode := "oplist"
	var at, rt string
	if authProxyBase != "" || len(refreshToken) > 64 {
		proxy := drv.NewAuthProxy(authProxyBase)
		tok, err := proxy.RefreshToken(ctx, c, Kind, refreshToken)
		if err != nil {
			return nil, err
		}
		at = tok.AccessToken
		rt = tok.RefreshToken
	} else {
		mode = "tv"
		tok, err := d.refreshDirect(ctx, c, refreshToken)
		if err != nil {
			return nil, err
		}
		at = tok.AccessToken
		rt = tok.RefreshToken
	}
	return d.finalizeTokenLogin(ctx, c, at, rt, mode, authProxyBase, name)
}

func (d *Driver) finalizeTokenLogin(ctx context.Context, c *http.Client, accessToken, refreshToken, mode, authProxyBase, name string) (*drv.LoginResult, error) {
	if accessToken == "" && refreshToken != "" {
		tok, err := d.refreshDirect(ctx, c, refreshToken)
		if err != nil {
			return nil, err
		}
		accessToken = tok.AccessToken
		refreshToken = tok.RefreshToken
	}
	driveInfo, err := d.fetchDriveInfo(ctx, c, accessToken, mode)
	if err != nil {
		return nil, err
	}
	spaceID := driveInfo.ResourceDriveID
	if spaceID == "" {
		spaceID = driveInfo.DefaultDriveID
	}
	serverID := "aliyun://" + driveInfo.UserID
	if driveInfo.UserID == "" {
		serverID = "aliyun://default"
	}
	display := strings.TrimSpace(name)
	if display == "" {
		if driveInfo.NickName != "" {
			display = "阿里云盘 (" + driveInfo.NickName + ")"
		} else {
			display = "阿里云盘"
		}
	}
	userName := driveInfo.NickName
	if userName == "" {
		userName = driveInfo.UserID
	}
	extra := map[string]string{
		"access_token":      accessToken,
		"refresh_token":     refreshToken,
		"auth_mode":         mode,
		"auth_proxy_base":   authProxyBase,
		"drive_id":          spaceID,
		"resource_drive_id": driveInfo.ResourceDriveID,
		"backup_drive_id":   driveInfo.BackupDriveID,
		"default_drive_id":  driveInfo.DefaultDriveID,
	}
	return &drv.LoginResult{
		ServerID: serverID,
		Name:     display,
		UserName: userName,
		UserID:   driveInfo.UserID,
		Token:    accessToken,
		Extra:    extra,
	}, nil
}

type driveInfoResp struct {
	UserID          string `json:"user_id"`
	NickName        string `json:"nick_name"`
	DefaultDriveID  string `json:"default_drive_id"`
	ResourceDriveID string `json:"resource_drive_id"`
	BackupDriveID   string `json:"backup_drive_id"`
}

func (d *Driver) fetchDriveInfo(ctx context.Context, c *http.Client, accessToken, mode string) (*driveInfoResp, error) {
	endpoint := d.APIBase + "/v2/user/get"
	if mode == "oplist" {
		endpoint = d.OpenAPIBase + "/adrive/v1.0/user/getDriveInfo"
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, endpoint, map[string]any{}, map[string]string{
		"Authorization": "Bearer " + accessToken,
	})
	if err != nil {
		return nil, err
	}
	if status == http.StatusUnauthorized {
		return nil, source.Auth("阿里云盘访问令牌无效或已过期")
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("阿里云盘获取用户信息失败 (HTTP %d)", status)
	}
	var info driveInfoResp
	if err := drv.UnmarshalJSON(raw, &info, "阿里云盘用户信息"); err != nil {
		return nil, err
	}
	return &info, nil
}

func (d *Driver) refreshDirect(ctx context.Context, c *http.Client, refreshToken string) (*drv.AuthProxyToken, error) {
	endpoint := d.AuthBase + "/v2/account/token"
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, endpoint, map[string]string{
		"grant_type":    "refresh_token",
		"refresh_token": refreshToken,
	}, nil)
	if err != nil {
		return nil, err
	}
	if status == http.StatusUnauthorized || status == http.StatusBadRequest {
		return nil, source.Auth("阿里云盘 refresh_token 已失效，请重新登录")
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("阿里云盘刷新令牌服务异常 (HTTP %d)", status)
	}
	var tok drv.AuthProxyToken
	if err := drv.UnmarshalJSON(raw, &tok, "阿里云盘刷新令牌"); err != nil {
		return nil, err
	}
	if tok.AccessToken == "" {
		return nil, source.Auth("阿里云盘刷新令牌失败: 空 access_token")
	}
	if tok.RefreshToken == "" {
		tok.RefreshToken = refreshToken
	}
	return &tok, nil
}

func (d *Driver) refreshForServer(ctx context.Context, c *http.Client, s *source.Server) (string, error) {
	updates, err := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
		rt := drv.ExtraGet(s, "refresh_token")
		if rt == "" {
			return nil, source.Auth("阿里云盘缺少 refresh_token，请重新登录")
		}
		var tok *drv.AuthProxyToken
		var err error
		if drv.ExtraGet(s, "auth_mode") == "oplist" {
			proxy := drv.NewAuthProxy(drv.ExtraGet(s, "auth_proxy_base"))
			tok, err = proxy.RefreshToken(ctx, c, Kind, rt)
		} else {
			tok, err = d.refreshDirect(ctx, c, rt)
		}
		if err != nil {
			return nil, err
		}
		return map[string]string{
			"access_token":  tok.AccessToken,
			"refresh_token": tok.RefreshToken,
		}, nil
	})
	if err != nil {
		return "", err
	}
	if s.Extra == nil {
		s.Extra = map[string]string{}
	}
	for k, v := range updates {
		s.Extra[k] = v
	}
	if at := updates["access_token"]; at != "" {
		s.Token = &at
		return at, nil
	}
	return drv.ExtraGet(s, "access_token"), nil
}

// ListSpaces returns the resource and backup drives for this Aliyun account.
func (d *Driver) ListSpaces(ctx context.Context, c *http.Client, s *source.Server) ([]drv.Space, error) {
	resID := drv.ExtraGet(s, "resource_drive_id")
	bakID := drv.ExtraGet(s, "backup_drive_id")
	if resID == "" && bakID == "" {
		at := d.accessTokenOf(s)
		if info, err := d.fetchDriveInfo(ctx, c, at, drv.ExtraGet(s, "auth_mode")); err == nil {
			resID = info.ResourceDriveID
			bakID = info.BackupDriveID
			if resID == "" {
				resID = info.DefaultDriveID
			}
		}
	}
	var spaces []drv.Space
	if resID != "" {
		spaces = append(spaces, drv.Space{ID: resID, Name: "资源库", Type: "resource"})
	}
	if bakID != "" && bakID != resID {
		spaces = append(spaces, drv.Space{ID: bakID, Name: "备份盘", Type: "backup"})
	}
	return spaces, nil
}

// SetSpace switches the active drive_id (resource or backup).
func (d *Driver) SetSpace(_ context.Context, _ *source.Server, spaceID string) (map[string]string, error) {
	spaceID = strings.TrimSpace(spaceID)
	if spaceID == "" {
		return nil, source.Msg("space_id 不能为空")
	}
	return map[string]string{"drive_id": spaceID}, nil
}

func (d *Driver) accessTokenOf(s *source.Server) string {
	if at := drv.ExtraGet(s, "access_token"); at != "" {
		return at
	}
	if s.Token != nil {
		return *s.Token
	}
	return ""
}

func (d *Driver) driveIDOf(s *source.Server) string {
	for _, k := range []string{"drive_id", "resource_drive_id", "default_drive_id", "backup_drive_id"} {
		if v := drv.ExtraGet(s, k); v != "" {
			return v
		}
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
	nodes, status, err := d.listDirOnce(ctx, c, s, dirID)
	if err != nil && status == http.StatusUnauthorized {
		if _, rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		nodes, _, err = d.listDirOnce(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *Driver) listDirOnce(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, int, error) {
	parentID := strings.TrimSpace(dirID)
	if parentID == "" || parentID == "/" || parentID == "0" {
		parentID = "root"
	}
	endpoint := d.APIBase + "/adrive/v3/file/list"
	if drv.ExtraGet(s, "auth_mode") == "oplist" {
		endpoint = d.OpenAPIBase + "/adrive/v1.0/openFile/list"
	}

	const maxPages = 100
	var out []drv.FileNode
	marker := ""
	seenMarkers := map[string]bool{}

	for page := 0; page < maxPages; page++ {
		if page > 0 {
			if err := d.rl.Wait(ctx, s.ID); err != nil {
				return nil, 0, err
			}
		}
		payload := map[string]any{
			"drive_id":        d.driveIDOf(s),
			"parent_file_id":  parentID,
			"limit":           200,
			"order_by":        "name",
			"order_direction": "ASC",
		}
		if marker != "" {
			payload["marker"] = marker
		}
		raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, endpoint, payload, map[string]string{
			"Authorization": "Bearer " + d.accessTokenOf(s),
		})
		if err != nil {
			return nil, status, err
		}
		if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
			return nil, status, err
		}
		var resp struct {
			NextMarker string `json:"next_marker"`
			Items      []struct {
				FileID      string `json:"file_id"`
				Name        string `json:"name"`
				Type        string `json:"type"`
				Size        int64  `json:"size"`
				UpdatedAt   string `json:"updated_at"`
				ContentHash string `json:"content_hash"`
				Thumbnail   string `json:"thumbnail"`
			} `json:"items"`
		}
		if err := drv.UnmarshalJSON(raw, &resp, "阿里云盘列目录"); err != nil {
			return nil, status, err
		}
		for _, item := range resp.Items {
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
				ETag:     item.ContentHash,
				ParentID: parentID,
				ThumbURL: item.Thumbnail,
			})
		}
		if resp.NextMarker == "" || seenMarkers[resp.NextMarker] {
			break
		}
		seenMarkers[resp.NextMarker] = true
		marker = resp.NextMarker
	}
	return out, http.StatusOK, nil
}

func (d *Driver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	rp, status, err := d.resolvePlayOnce(ctx, c, s, node)
	if err != nil && status == http.StatusUnauthorized {
		if _, rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		rp, _, err = d.resolvePlayOnce(ctx, c, s, node)
	}
	return rp, err
}

func (d *Driver) resolvePlayOnce(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode) (*source.ResolvedPlay, int, error) {
	endpoint := d.APIBase + "/v2/file/get_download_url"
	if drv.ExtraGet(s, "auth_mode") == "oplist" {
		endpoint = d.OpenAPIBase + "/adrive/v1.0/openFile/getDownloadUrl"
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodPost, endpoint, map[string]any{
		"drive_id":   d.driveIDOf(s),
		"file_id":    node.ID,
		"expire_sec": 14400,
	}, map[string]string{
		"Authorization": "Bearer " + d.accessTokenOf(s),
	})
	if err != nil {
		return nil, status, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status, err
	}
	var resp struct {
		URL         string `json:"url"`
		InternalURL string `json:"internal_url"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "阿里云盘获取直链"); err != nil {
		return nil, status, err
	}
	playURL := resp.URL
	if playURL == "" {
		playURL = resp.InternalURL
	}
	if playURL == "" {
		return nil, status, source.Msg("阿里云盘获取直链失败: 空 URL")
	}
	rp := source.Simple(playURL, node.Name, map[string]string{
		"Referer": "https://www.alipan.com/",
	})
	return &rp, status, nil
}
