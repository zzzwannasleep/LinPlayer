package cloud189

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

const Kind = "cloud189"

const (
	defaultAPIBase  = "https://cloud.189.cn"
	defaultAuthBase = "https://open.e.189.cn"
	personalSpaceID = "personal"
)

// Driver implements China Telecom Cloud 189 (QR, password, SSON cookie + personal & family cloud spaces).
type Driver struct {
	APIBase  string
	AuthBase string

	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// New creates a Cloud 189 driver instance.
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
		Name:               "天翼云盘 (189)",
		LoginModes:         []string{drv.LoginModeQR, drv.LoginModePassword, drv.LoginModeCookie},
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

// StartQR initiates Cloud 189 QR login.
func (d *Driver) StartQR(ctx context.Context, c *http.Client, _ string) (*drv.QRStartResult, error) {
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, d.AuthBase+"/api/logbox/oauth2/getUUID.do", nil, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("天翼云盘获取二维码失败 (HTTP %d)", status)
	}
	var resp struct {
		UUID      string `json:"uuid"`
		EncodeURL string `json:"encodeuuid"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "天翼云盘获取二维码"); err != nil {
		return nil, err
	}
	if resp.UUID == "" {
		return nil, source.Msg("天翼云盘获取二维码失败: 空 uuid")
	}
	qrURL := "https://open.e.189.cn/api/logbox/oauth2/image.do?uuid=" + url.QueryEscape(resp.UUID)
	if resp.EncodeURL != "" {
		qrURL = "https://h5.cloud.189.cn/qrlogin?uuid=" + url.QueryEscape(resp.EncodeURL)
	}
	return &drv.QRStartResult{
		QRURL:     qrURL,
		ExpiresIn: 180,
		Tip:       "请使用天翼云盘 App 扫描二维码",
		State:     map[string]string{"uuid": resp.UUID},
	}, nil
}

// PollQR checks Cloud 189 QR login status.
func (d *Driver) PollQR(ctx context.Context, c *http.Client, state map[string]string) (*drv.QRPollResult, error) {
	uuid := state["uuid"]
	raw, status, respHdr, err := drv.DoForm(ctx, c, d.AuthBase+"/api/logbox/oauth2/qrcodeLoginState.do", url.Values{
		"uuid": {uuid},
	}, nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("HTTP %d", status)}, nil
	}
	var resp struct {
		Status      int    `json:"status"` // -106=waiting, -11002=scanned, 0=confirmed, -11001=expired
		RedirectURL string `json:"redirectUrl"`
		SSON        string `json:"sson"`
		Msg         string `json:"msg"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "天翼云盘查询扫码状态"); err != nil {
		return nil, err
	}
	switch resp.Status {
	case -106:
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	case -11002:
		return &drv.QRPollResult{Status: drv.QRStatusScanned, Message: "已扫码，请在天翼云盘 App 确认"}, nil
	case 0:
		cookie := drv.MergeSetCookies("", respHdr.Values("Set-Cookie"))
		if resp.SSON != "" {
			cookie = drv.MergeSetCookies(cookie, []string{"SSON=" + resp.SSON})
		}
		if cookie == "" {
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: "未获取到 SSON Cookie"}, nil
		}
		return &drv.QRPollResult{
			Status: drv.QRStatusConfirmed,
			Login: &drv.LoginResult{
				ServerID: "cloud189://default",
				Name:     "天翼云盘",
				UserName: "cloud189",
				Token:    cookie,
				Extra: map[string]string{
					"cookie":    cookie,
					"family_id": "",
				},
			},
		}, nil
	default:
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "二维码已过期"}, nil
	}
}

// LoginPassword authenticates with Cloud 189 username & password.
func (d *Driver) LoginPassword(ctx context.Context, c *http.Client, _, username, password string, extra map[string]string) (*drv.LoginResult, error) {
	username = strings.TrimSpace(username)
	if username == "" || password == "" {
		return nil, source.Auth("请输入天翼云盘账号和密码")
	}
	cookie, err := d.passwordAuth(ctx, c, username, password)
	if err != nil {
		return nil, err
	}
	name := "天翼云盘 (" + username + ")"
	if extra != nil && strings.TrimSpace(extra["name"]) != "" {
		name = strings.TrimSpace(extra["name"])
	}
	return &drv.LoginResult{
		ServerID: "cloud189://" + username,
		Name:     name,
		UserName: username,
		Password: password,
		Token:    cookie,
		Extra: map[string]string{
			"cookie":    cookie,
			"family_id": "",
		},
	}, nil
}

func (d *Driver) passwordAuth(ctx context.Context, c *http.Client, username, password string) (string, error) {
	raw, status, respHdr, err := drv.DoForm(ctx, c, d.AuthBase+"/api/logbox/oauth2/loginSubmit.do", url.Values{
		"userName": {username},
		"password": {password},
	}, nil)
	if err != nil {
		return "", err
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return "", source.Auth("天翼云盘账号或密码错误")
	}
	if status < 200 || status >= 300 {
		return "", source.Msg("天翼云盘登录服务异常 (HTTP %d)", status)
	}
	var resp struct {
		Result int    `json:"result"`
		Msg    string `json:"msg"`
		SSON   string `json:"sson"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "天翼云盘登录"); err != nil {
		return "", err
	}
	if resp.Result != 0 {
		return "", source.Auth("天翼云盘登录失败(%d): %s", resp.Result, resp.Msg)
	}
	cookie := drv.MergeSetCookies("", respHdr.Values("Set-Cookie"))
	if resp.SSON != "" {
		cookie = drv.MergeSetCookies(cookie, []string{"SSON=" + resp.SSON})
	}
	if cookie == "" {
		return "", source.Auth("天翼云盘登录成功但未返回有效会话 Cookie")
	}
	return cookie, nil
}

// LoginCookie validates a Cloud 189 SSON cookie.
func (d *Driver) LoginCookie(ctx context.Context, c *http.Client, cookie, name string, _ map[string]string) (*drv.LoginResult, error) {
	cookie = strings.TrimSpace(cookie)
	if cookie != "" && !strings.Contains(cookie, "=") {
		cookie = "SSON=" + cookie
	} else {
		cookie = drv.SanitizeCookie(cookie)
	}
	if drv.ExtractCookieKey(cookie, "SSON") == "" && drv.ExtractCookieKey(cookie, "COOKIE_LOGIN_USER") == "" {
		return nil, source.Auth("天翼云盘 Cookie 缺少 SSON 字段")
	}
	serverID := "cloud189://default"
	srv := &source.Server{
		ID:    serverID,
		Extra: map[string]string{"cookie": cookie},
	}
	if err := d.ProbeRoot(ctx, c, srv, ""); err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "天翼云盘"
	}
	return &drv.LoginResult{
		ServerID: serverID,
		Name:     display,
		UserName: "cloud189",
		Token:    cookie,
		Extra:    map[string]string{"cookie": cookie, "family_id": ""},
	}, nil
}

func (d *Driver) headersFor(s *source.Server) map[string]string {
	cookie := drv.ExtraGet(s, "cookie")
	if cookie == "" && s.Token != nil {
		cookie = *s.Token
	}
	return map[string]string{
		"Cookie":  cookie,
		"Accept":  "application/json;charset=UTF-8",
		"Referer": "https://cloud.189.cn/",
	}
}

// ListSpaces returns the Personal Cloud plus all Family Clouds for this account.
func (d *Driver) ListSpaces(ctx context.Context, c *http.Client, s *source.Server) ([]drv.Space, error) {
	spaces := []drv.Space{{ID: personalSpaceID, Name: "个人云", Type: "personal"}}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet,
		d.APIBase+"/api/open/family/manage/getFamilyList.action", nil, d.headersFor(s))
	if err != nil {
		return spaces, nil
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, err
	}
	var resp struct {
		FamilyInfoResp []struct {
			FamilyID int64  `json:"familyId"`
			Remark   string `json:"remarkName"`
		} `json:"familyInfoResp"`
	}
	if json.Unmarshal(raw, &resp) == nil {
		for _, f := range resp.FamilyInfoResp {
			name := strings.TrimSpace(f.Remark)
			if name == "" {
				name = fmt.Sprintf("家庭云 (%d)", f.FamilyID)
			}
			spaces = append(spaces, drv.Space{
				ID:   strconv.FormatInt(f.FamilyID, 10),
				Name: name,
				Type: "family",
			})
		}
	}
	return spaces, nil
}

// SetSpace switches between personal cloud ("personal" or "") and a family cloud (familyId).
func (d *Driver) SetSpace(_ context.Context, _ *source.Server, spaceID string) (map[string]string, error) {
	spaceID = strings.TrimSpace(spaceID)
	if spaceID == "" || spaceID == personalSpaceID {
		return map[string]string{"family_id": ""}, nil
	}
	return map[string]string{"family_id": spaceID}, nil
}

func (d *Driver) ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error {
	_, err := d.ListDir(ctx, c, s, rootID)
	return err
}

func (d *Driver) refreshForServer(ctx context.Context, c *http.Client, s *source.Server) error {
	if s.Username == nil || *s.Username == "" || s.Password == nil || *s.Password == "" {
		return source.Auth("天翼云盘会话已失效，请重新登录")
	}
	updates, err := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
		cookie, aerr := d.passwordAuth(ctx, c, *s.Username, *s.Password)
		if aerr != nil {
			return nil, aerr
		}
		return map[string]string{"cookie": cookie}, nil
	})
	if err != nil {
		return err
	}
	if cookie := updates["cookie"]; cookie != "" {
		if s.Extra == nil {
			s.Extra = map[string]string{}
		}
		s.Extra["cookie"] = cookie
		s.Token = &cookie
	}
	return nil
}

func (d *Driver) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	nodes, needRenew, err := d.listDirAll(ctx, c, s, dirID)
	if err != nil && needRenew && s.Username != nil && *s.Username != "" && s.Password != nil && *s.Password != "" {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		nodes, _, err = d.listDirAll(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *Driver) listDirAll(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, bool, error) {
	folderID := strings.TrimSpace(dirID)
	familyID := drv.ExtraGet(s, "family_id")
	if folderID == "" || folderID == "/" || folderID == "0" || strings.EqualFold(folderID, "root") {
		if familyID != "" {
			folderID = ""
		} else {
			folderID = "-11"
		}
	}

	const pageSize = 200
	const maxPages = 50
	var out []drv.FileNode

	for pageNum := 1; pageNum <= maxPages; pageNum++ {
		if pageNum > 1 {
			if err := d.rl.Wait(ctx, s.ID); err != nil {
				return nil, false, err
			}
		}
		var endpoint string
		if familyID != "" {
			endpoint = fmt.Sprintf("%s/api/open/family/file/listFiles.action?familyId=%s&folderId=%s&pageNum=%d&pageSize=%d&mediaType=0&orderBy=filename&descending=false",
				d.APIBase, url.QueryEscape(familyID), url.QueryEscape(folderID), pageNum, pageSize)
		} else {
			endpoint = fmt.Sprintf("%s/api/open/file/listFiles.action?folderId=%s&pageNum=%d&pageSize=%d&mediaType=0&orderBy=filename&descending=false",
				d.APIBase, url.QueryEscape(folderID), pageNum, pageSize)
		}

		raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, d.headersFor(s))
		if err != nil {
			return nil, false, err
		}
		if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
			return nil, status == http.StatusUnauthorized || status == http.StatusForbidden, err
		}

		var resp struct {
			ResCode    int    `json:"res_code"`
			ResMessage string `json:"res_message"`
			FileListAO struct {
				Count      int `json:"count"`
				FolderList []struct {
					ID         json.RawMessage `json:"id"`
					Name       string          `json:"name"`
					LastOpTime string          `json:"lastOpTime"`
				} `json:"folderList"`
				FileList []struct {
					ID         json.RawMessage `json:"id"`
					Name       string          `json:"name"`
					Size       int64           `json:"size"`
					MD5        string          `json:"md5"`
					LastOpTime string          `json:"lastOpTime"`
				} `json:"fileList"`
			} `json:"fileListAO"`
		}
		if err := drv.UnmarshalJSON(raw, &resp, "天翼云盘列目录"); err != nil {
			return nil, false, err
		}
		if resp.ResCode != 0 {
			if strings.Contains(resp.ResMessage, "InvalidSessionKey") || resp.ResCode == 401 {
				return nil, true, source.Auth("天翼云盘会话已失效: %s", resp.ResMessage)
			}
			return nil, false, source.Msg("天翼云盘列目录失败(%d): %s", resp.ResCode, resp.ResMessage)
		}

		for _, f := range resp.FileListAO.FolderList {
			out = append(out, drv.FileNode{
				ID:       cleanJSONID(f.ID),
				Name:     f.Name,
				RelPath:  f.Name,
				IsDir:    true,
				ModTime:  parseCloud189Time(f.LastOpTime),
				ParentID: folderID,
			})
		}
		for _, f := range resp.FileListAO.FileList {
			out = append(out, drv.FileNode{
				ID:       cleanJSONID(f.ID),
				Name:     f.Name,
				RelPath:  f.Name,
				IsDir:    false,
				Size:     f.Size,
				ModTime:  parseCloud189Time(f.LastOpTime),
				ETag:     f.MD5,
				ParentID: folderID,
			})
		}
		pageItems := len(resp.FileListAO.FolderList) + len(resp.FileListAO.FileList)
		if pageItems < pageSize || (resp.FileListAO.Count > 0 && len(out) >= resp.FileListAO.Count) {
			break
		}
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
	familyID := drv.ExtraGet(s, "family_id")
	var endpoint string
	if familyID != "" {
		endpoint = fmt.Sprintf("%s/api/open/family/file/getFileDownloadUrl.action?familyId=%s&fileId=%s",
			d.APIBase, url.QueryEscape(familyID), url.QueryEscape(node.ID))
	} else {
		endpoint = fmt.Sprintf("%s/api/open/file/getFileDownloadUrl.action?fileId=%s",
			d.APIBase, url.QueryEscape(node.ID))
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, d.headersFor(s))
	if err != nil {
		return nil, false, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status == http.StatusUnauthorized || status == http.StatusForbidden, err
	}

	var resp struct {
		ResCode         int    `json:"res_code"`
		ResMessage      string `json:"res_message"`
		FileDownloadURL string `json:"fileDownloadUrl"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, "天翼云盘获取直链"); err != nil {
		return nil, false, err
	}
	if resp.ResCode != 0 {
		if strings.Contains(resp.ResMessage, "InvalidSessionKey") || resp.ResCode == 401 {
			return nil, true, source.Auth("天翼云盘会话已失效: %s", resp.ResMessage)
		}
		return nil, false, source.Msg("天翼云盘获取直链失败(%d): %s", resp.ResCode, resp.ResMessage)
	}
	if resp.FileDownloadURL == "" {
		return nil, false, source.Msg("天翼云盘获取直链失败: 空链接")
	}
	rp := source.Simple(resp.FileDownloadURL, node.Name, map[string]string{
		"Referer": "https://cloud.189.cn/",
	})
	return &rp, false, nil
}

func parseCloud189Time(s string) int64 {
	s = strings.TrimSpace(s)
	if s == "" {
		return 0
	}
	for _, layout := range []string{"2006-01-02 15:04:05", time.RFC3339} {
		if t, err := time.ParseInLocation(layout, s, time.Local); err == nil {
			return t.Unix()
		}
	}
	return 0
}

func cleanJSONID(raw json.RawMessage) string {
	s := strings.TrimSpace(string(raw))
	return strings.Trim(s, `"`)
}
