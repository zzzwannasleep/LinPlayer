package quark

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"time"

	"linplayer/core/clouddrive/drv"
	"linplayer/core/source"
)

const (
	KindQuark = "quark"
	KindUC    = "uc"
)

// BrandConfig parameterizes the shared Quark / UC Cloud Drive protocol.
type BrandConfig struct {
	Kind       string
	Name       string
	APIBase    string
	QRAPIBase  string
	Referer    string
	UserAgent  string
	PRParam    string
	CookieKeys []string
}

var (
	QuarkConfig = BrandConfig{
		Kind:       KindQuark,
		Name:       "夸克网盘",
		APIBase:    "https://drive-pc.quark.cn",
		QRAPIBase:  "https://uop.quark.cn",
		Referer:    "https://pan.quark.cn/",
		UserAgent:  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch",
		PRParam:    "ucpro",
		CookieKeys: []string{"__puus", "__pus"},
	}
	UCConfig = BrandConfig{
		Kind:       KindUC,
		Name:       "UC 网盘",
		APIBase:    "https://pc-api.uc.cn",
		QRAPIBase:  "https://api-open.uc.cn",
		Referer:    "https://drive.uc.cn/",
		UserAgent:  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) uc-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch",
		PRParam:    "UCBrowser",
		CookieKeys: []string{"__puus", "__pus"},
	}
)

// Driver implements both Quark and UC Cloud Drive protocols using a shared core.
type Driver struct {
	Cfg     BrandConfig
	rl      *drv.RateLimiter
	rotator *drv.CredentialRotator
}

// NewQuark creates the Quark Cloud Drive driver.
func NewQuark(persist drv.PersistFunc) *Driver {
	return New(QuarkConfig, persist)
}

// NewUC creates the UC Cloud Drive driver.
func NewUC(persist drv.PersistFunc) *Driver {
	return New(UCConfig, persist)
}

// New creates a Quark/UC driver with the given brand config.
func New(cfg BrandConfig, persist drv.PersistFunc) *Driver {
	return &Driver{
		Cfg: cfg,
		rl: drv.NewRateLimiter(drv.RateLimitConfig{
			MinDelay:         300 * time.Millisecond,
			MaxJitter:        300 * time.Millisecond,
			CircuitThreshold: 2,
			CircuitCooldown:  60 * time.Second,
		}),
		rotator: drv.NewCredentialRotator(persist),
	}
}

func (d *Driver) Kind() string { return d.Cfg.Kind }

func (d *Driver) Meta() drv.DriverMeta {
	return drv.DriverMeta{
		Kind:               d.Cfg.Kind,
		Name:               d.Cfg.Name,
		LoginModes:         []string{drv.LoginModeQR, drv.LoginModeCookie},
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

// StartQR initiates Quark/UC QR login.
func (d *Driver) StartQR(ctx context.Context, c *http.Client, _ string) (*drv.QRStartResult, error) {
	endpoint := fmt.Sprintf("%s/cas/ajax/getTokenForQrcodeLogin?client_id=532&v=1.2", d.Cfg.QRAPIBase)
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, map[string]string{
		"User-Agent": d.Cfg.UserAgent,
		"Referer":    d.Cfg.Referer,
	})
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, source.Msg("%s获取二维码失败 (HTTP %d)", d.Cfg.Name, status)
	}
	var resp struct {
		Status  int    `json:"status"`
		Message string `json:"message"`
		Data    struct {
			Members struct {
				Token string `json:"token"`
			} `json:"members"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, d.Cfg.Name+"获取二维码"); err != nil {
		return nil, err
	}
	tok := resp.Data.Members.Token
	if tok == "" {
		return nil, source.Msg("%s获取二维码失败: %s", d.Cfg.Name, resp.Message)
	}
	qrURL := fmt.Sprintf("https://su.quark.cn/4_eMHBJ?token=%s&client_id=532&ssb=weblogin&uc_param_str=&uc_biz_str=S%%3Acustom%%7COPT%%3ASAREA%%400", url.QueryEscape(tok))
	if d.Cfg.Kind == KindUC {
		qrURL = fmt.Sprintf("https://su.uc.cn/1_n0ZCv?token=%s&client_id=532&ssb=weblogin", url.QueryEscape(tok))
	}
	return &drv.QRStartResult{
		QRURL:     qrURL,
		ExpiresIn: 180,
		Tip:       fmt.Sprintf("请使用 %s App 扫描二维码", d.Cfg.Name),
		State:     map[string]string{"token": tok},
	}, nil
}

// PollQR checks Quark/UC QR login status and extracts the returned cookies.
func (d *Driver) PollQR(ctx context.Context, c *http.Client, state map[string]string) (*drv.QRPollResult, error) {
	tok := state["token"]
	endpoint := fmt.Sprintf("%s/cas/ajax/getServiceTicketByQrcodeToken?client_id=532&v=1.2&token=%s",
		d.Cfg.QRAPIBase, url.QueryEscape(tok))
	raw, status, respHdr, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, map[string]string{
		"User-Agent": d.Cfg.UserAgent,
		"Referer":    d.Cfg.Referer,
	})
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("HTTP %d", status)}, nil
	}
	var resp struct {
		Status  int    `json:"status"`
		Message string `json:"message"`
		Data    struct {
			Members struct {
				ServiceTicket string `json:"service_ticket"`
			} `json:"members"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, d.Cfg.Name+"查询扫码状态"); err != nil {
		return nil, err
	}
	switch resp.Status {
	case 50004001:
		return &drv.QRPollResult{Status: drv.QRStatusWaiting}, nil
	case 50004002:
		return &drv.QRPollResult{Status: drv.QRStatusExpired, Message: "二维码已过期"}, nil
	case 2000000:
		cookie := drv.MergeSetCookies("", respHdr.Values("Set-Cookie"))
		nick := ""
		if resp.Data.Members.ServiceTicket != "" {
			// Exchange service_ticket at pan.quark.cn / drive.uc.cn to obtain __pus cookie.
			panBase := strings.TrimRight(d.Cfg.Referer, "/")
			stURL := fmt.Sprintf("%s/account/info?st=%s&fr=pc&platform=pc", panBase, url.QueryEscape(resp.Data.Members.ServiceTicket))
			stRaw, _, stHdr, _ := drv.DoJSON(ctx, c, http.MethodGet, stURL, nil, map[string]string{
				"User-Agent": d.Cfg.UserAgent,
				"Referer":    d.Cfg.Referer,
				"Cookie":     cookie,
			})
			if stHdr != nil {
				cookie = drv.MergeSetCookies(cookie, stHdr.Values("Set-Cookie"))
			}
			var infoResp struct {
				Data struct {
					Nickname string `json:"nickname"`
				} `json:"data"`
			}
			if len(stRaw) > 0 && json.Unmarshal(stRaw, &infoResp) == nil {
				nick = strings.TrimSpace(infoResp.Data.Nickname)
			}
		}
		if cookie == "" {
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: "未获取到有效 Cookie"}, nil
		}
		// Probe root once against APIBase so drive-pc.quark.cn issues/rotates __puus and verifies access.
		serverID := d.Cfg.Kind + "://default"
		probeSrv := &source.Server{
			ID:    serverID,
			Extra: map[string]string{"cookie": cookie},
		}
		if _, err := d.ListDir(ctx, c, probeSrv, "0"); err != nil {
			return &drv.QRPollResult{Status: drv.QRStatusError, Message: fmt.Sprintf("扫码成功但验证目录失败: %v", err)}, nil
		}
		if rotated := d.TakeRotatedCredentials(serverID); rotated != nil {
			if rc := strings.TrimSpace(rotated["cookie"]); rc != "" {
				cookie = rc
			}
		}
		display := d.Cfg.Name
		userName := d.Cfg.Kind
		if nick != "" {
			display = fmt.Sprintf("%s (%s)", d.Cfg.Name, nick)
			userName = nick
		}
		return &drv.QRPollResult{
			Status: drv.QRStatusConfirmed,
			Login: &drv.LoginResult{
				ServerID: serverID,
				Name:     display,
				UserName: userName,
				Token:    cookie,
				Extra: map[string]string{
					"cookie": cookie,
				},
			},
		}, nil
	default:
		return &drv.QRPollResult{Status: drv.QRStatusScanned, Message: resp.Message}, nil
	}
}

// LoginCookie validates a Quark/UC cookie (__puus or __pus).
func (d *Driver) LoginCookie(ctx context.Context, c *http.Client, cookie, name string, _ map[string]string) (*drv.LoginResult, error) {
	cookie = drv.SanitizeCookie(cookie)
	hasKey := false
	for _, k := range d.Cfg.CookieKeys {
		if drv.ExtractCookieKey(cookie, k) != "" {
			hasKey = true
			break
		}
	}
	if !hasKey {
		return nil, source.Auth("%s Cookie 缺少必要字段（需包含 __puus 或 __pus）", d.Cfg.Name)
	}
	serverID := d.Cfg.Kind + "://default"
	srv := &source.Server{
		ID:    serverID,
		Extra: map[string]string{"cookie": cookie},
	}
	if err := d.ProbeRoot(ctx, c, srv, ""); err != nil {
		return nil, err
	}
	if rotated := d.TakeRotatedCredentials(serverID); rotated != nil {
		if rc := strings.TrimSpace(rotated["cookie"]); rc != "" {
			cookie = rc
		}
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = d.Cfg.Name
	}
	return &drv.LoginResult{
		ServerID: serverID,
		Name:     display,
		UserName: d.Cfg.Kind,
		Token:    cookie,
		Extra:    map[string]string{"cookie": cookie},
	}, nil
}

func (d *Driver) cookieOf(s *source.Server) string {
	cookie := drv.ExtraGet(s, "cookie")
	if cookie == "" && s.Token != nil {
		cookie = *s.Token
	}
	return cookie
}

func (d *Driver) applySetCookies(s *source.Server, respHdr http.Header) string {
	cur := d.cookieOf(s)
	if respHdr == nil {
		return cur
	}
	sc := respHdr.Values("Set-Cookie")
	if len(sc) == 0 {
		return cur
	}
	updated := drv.MergeSetCookies(cur, sc)
	if updated != "" && updated != cur {
		if s.Extra == nil {
			s.Extra = map[string]string{}
		}
		s.Extra["cookie"] = updated
		t := updated
		s.Token = &t
		d.rotator.Record(s.ID, map[string]string{"cookie": updated})
		return updated
	}
	return cur
}

func (d *Driver) headersFor(s *source.Server) map[string]string {
	return map[string]string{
		"Cookie":     d.cookieOf(s),
		"User-Agent": d.Cfg.UserAgent,
		"Referer":    d.Cfg.Referer,
		"Origin":     strings.TrimRight(d.Cfg.Referer, "/"),
	}
}

func (d *Driver) ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error {
	_, err := d.ListDir(ctx, c, s, rootID)
	return err
}

func (d *Driver) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	pdir := strings.TrimSpace(dirID)
	if pdir == "" || pdir == "/" || strings.EqualFold(pdir, "root") {
		pdir = "0"
	}

	const pageSize = 200
	const maxPages = 50
	var out []drv.FileNode

	for page := 1; page <= maxPages; page++ {
		if page > 1 {
			if err := d.rl.Wait(ctx, s.ID); err != nil {
				return nil, err
			}
		}
		endpoint := fmt.Sprintf("%s/1/clouddrive/file/sort?pr=%s&fr=pc&pdir_fid=%s&_page=%d&_size=%d&_fetch_total=1&_fetch_sub_dirs=0&_sort=file_type:asc,file_name:asc",
			d.Cfg.APIBase, url.QueryEscape(d.Cfg.PRParam), url.QueryEscape(pdir), page, pageSize)
		raw, status, respHdr, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, d.headersFor(s))
		if err != nil {
			return nil, err
		}
		if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
			return nil, err
		}
		// Refresh __puus if server rotated it via Set-Cookie.
		d.applySetCookies(s, respHdr)

		var resp struct {
			Status   int    `json:"status"`
			Code     int    `json:"code"`
			Message  string `json:"message"`
			Metadata struct {
				Total int `json:"_total"`
			} `json:"metadata"`
			Data struct {
				List []struct {
					FID       string `json:"fid"`
					FileName  string `json:"file_name"`
					Size      int64  `json:"size"`
					Dir       bool   `json:"dir"`
					UpdatedAt int64  `json:"updated_at"`
					MD5       string `json:"md5"`
					BigThumb  string `json:"big_thumbnail"`
				} `json:"list"`
			} `json:"data"`
		}
		if err := drv.UnmarshalJSON(raw, &resp, d.Cfg.Name+"列目录"); err != nil {
			return nil, err
		}
		if resp.Status == 401 || resp.Code == 31001 {
			return nil, source.Auth("%s登录态已过期，请重新扫码或更新 Cookie", d.Cfg.Name)
		}
		if resp.Status != 200 && resp.Code != 0 {
			return nil, source.Msg("%s列目录失败(%d): %s", d.Cfg.Name, resp.Code, resp.Message)
		}

		for _, item := range resp.Data.List {
			modSec := item.UpdatedAt
			if modSec > 1e12 {
				modSec /= 1000
			}
			out = append(out, drv.FileNode{
				ID:       item.FID,
				Name:     item.FileName,
				RelPath:  item.FileName,
				IsDir:    item.Dir,
				Size:     item.Size,
				ModTime:  modSec,
				ETag:     item.MD5,
				ParentID: pdir,
				ThumbURL: item.BigThumb,
			})
		}

		if len(resp.Data.List) < pageSize || (resp.Metadata.Total > 0 && len(out) >= resp.Metadata.Total) {
			break
		}
	}
	return out, nil
}

func (d *Driver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	hdrs := d.headersFor(s)
	endpoint := fmt.Sprintf("%s/1/clouddrive/file/download?pr=%s&fr=pc", d.Cfg.APIBase, url.QueryEscape(d.Cfg.PRParam))
	raw, status, respHdr, err := drv.DoJSON(ctx, c, http.MethodPost, endpoint, map[string]any{
		"fids": []string{node.ID},
	}, hdrs)
	if err != nil {
		return nil, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, err
	}
	// Merge any rotated __puus Set-Cookie returned by /file/download so the CDN accepts the Cookie.
	latestCookie := d.applySetCookies(s, respHdr)

	var resp struct {
		Status  int    `json:"status"`
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    []struct {
			FID         string `json:"fid"`
			FileName    string `json:"file_name"`
			DownloadURL string `json:"download_url"`
		} `json:"data"`
	}
	if err := drv.UnmarshalJSON(raw, &resp, d.Cfg.Name+"获取直链"); err != nil {
		return nil, err
	}
	if resp.Status == 401 || resp.Code == 31001 {
		return nil, source.Auth("%s登录态已过期", d.Cfg.Name)
	}
	if len(resp.Data) == 0 || resp.Data[0].DownloadURL == "" {
		return nil, source.Msg("%s获取直链失败: %s", d.Cfg.Name, resp.Message)
	}

	// Quark/UC direct links strictly require Cookie + User-Agent + Referer.
	playHeaders := map[string]string{
		"Cookie":     latestCookie,
		"User-Agent": d.Cfg.UserAgent,
		"Referer":    d.Cfg.Referer,
	}
	ua := d.Cfg.UserAgent
	title := node.Name
	if title == "" {
		title = resp.Data[0].FileName
	}
	rp := source.Simple(resp.Data[0].DownloadURL, title, playHeaders)
	rp.UserAgentOverride = &ua
	return &rp, nil
}
