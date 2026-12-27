package overseas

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

const (
	KindOneDrive = "onedrive"
	KindGDrive   = "gdrive"

	defaultGraphBase  = "https://graph.microsoft.com/v1.0"
	defaultGDriveBase = "https://www.googleapis.com"
)

// ---------------------------------------------------------------------------
// OneDrive Driver (Microsoft Graph API + api.oplist.org refresh_token)
// ---------------------------------------------------------------------------

// OneDriveDriver implements OneDrive read-only access via Microsoft Graph API.
type OneDriveDriver struct {
	GraphBase string
	rl        *drv.RateLimiter
	rotator   *drv.CredentialRotator
}

// NewOneDrive creates a OneDrive driver instance.
func NewOneDrive(persist drv.PersistFunc) *OneDriveDriver {
	return &OneDriveDriver{
		GraphBase: defaultGraphBase,
		rl: drv.NewRateLimiter(drv.RateLimitConfig{
			MinDelay:         150 * time.Millisecond,
			MaxJitter:        150 * time.Millisecond,
			CircuitThreshold: 2,
			CircuitCooldown:  60 * time.Second,
		}),
		rotator: drv.NewCredentialRotator(persist),
	}
}

func (d *OneDriveDriver) Kind() string { return KindOneDrive }

func (d *OneDriveDriver) Meta() drv.DriverMeta {
	return drv.DriverMeta{
		Kind:               KindOneDrive,
		Name:               "OneDrive",
		LoginModes:         []string{drv.LoginModeToken},
		SupportsSpaces:     false,
		DefaultSafeThreads: 4,
		DefaultMinDelay:    200 * time.Millisecond,
		DefaultMinDelayMs:  200,
		SupportsSubtitle:   true,
	}
}

func (d *OneDriveDriver) TakeRotatedCredentials(serverID string) map[string]string {
	return d.rotator.TakeRotatedCredentials(serverID)
}

func (d *OneDriveDriver) LoginToken(ctx context.Context, c *http.Client, refreshToken, authProxyBase, name string) (*drv.LoginResult, error) {
	proxy := drv.NewAuthProxy(authProxyBase)
	tok, err := proxy.RefreshToken(ctx, c, KindOneDrive, refreshToken)
	if err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "OneDrive"
	}
	return &drv.LoginResult{
		ServerID: "onedrive://default",
		Name:     display,
		UserName: "onedrive",
		Token:    tok.AccessToken,
		Extra: map[string]string{
			"access_token":    tok.AccessToken,
			"refresh_token":   tok.RefreshToken,
			"auth_proxy_base": proxy.BaseURL,
		},
	}, nil
}

func (d *OneDriveDriver) refreshForServer(ctx context.Context, c *http.Client, s *source.Server) error {
	updates, err := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
		proxy := drv.NewAuthProxy(drv.ExtraGet(s, "auth_proxy_base"))
		tok, err := proxy.RefreshToken(ctx, c, KindOneDrive, drv.ExtraGet(s, "refresh_token"))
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

func (d *OneDriveDriver) accessTokenOf(s *source.Server) string {
	if at := drv.ExtraGet(s, "access_token"); at != "" {
		return at
	}
	if s.Token != nil {
		return *s.Token
	}
	return ""
}

func (d *OneDriveDriver) ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error {
	_, err := d.ListDir(ctx, c, s, rootID)
	return err
}

func (d *OneDriveDriver) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	nodes, status, err := d.listDirOnce(ctx, c, s, dirID)
	if err != nil && status == http.StatusUnauthorized {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		nodes, _, err = d.listDirOnce(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *OneDriveDriver) listDirOnce(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, int, error) {
	id := strings.TrimSpace(dirID)
	var endpoint string
	if id == "" || id == "/" || id == "root" {
		endpoint = d.GraphBase + "/me/drive/root/children?$top=200"
	} else {
		endpoint = fmt.Sprintf("%s/me/drive/items/%s/children?$top=200", d.GraphBase, url.PathEscape(id))
	}
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, map[string]string{
		"Authorization": "Bearer " + d.accessTokenOf(s),
	})
	if err != nil {
		return nil, status, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status, err
	}
	var resp struct {
		Value []struct {
			ID                   string `json:"id"`
			Name                 string `json:"name"`
			Size                 int64  `json:"size"`
			LastModifiedDateTime string `json:"lastModifiedDateTime"`
			ETag                 string `json:"eTag"`
			Folder               *struct {
				ChildCount int `json:"childCount"`
			} `json:"folder"`
			DownloadURL string `json:"@microsoft.graph.downloadUrl"`
		} `json:"value"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, status, err
	}
	out := make([]drv.FileNode, 0, len(resp.Value))
	for _, item := range resp.Value {
		var modUnix int64
		if item.LastModifiedDateTime != "" {
			if t, err := time.Parse(time.RFC3339, item.LastModifiedDateTime); err == nil {
				modUnix = t.Unix()
			}
		}
		out = append(out, drv.FileNode{
			ID:       item.ID,
			Name:     item.Name,
			RelPath:  item.Name,
			IsDir:    item.Folder != nil,
			Size:     item.Size,
			ModTime:  modUnix,
			ETag:     item.ETag,
			ParentID: id,
		})
	}
	return out, status, nil
}

func (d *OneDriveDriver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	endpoint := fmt.Sprintf("%s/me/drive/items/%s", d.GraphBase, url.PathEscape(node.ID))
	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, map[string]string{
		"Authorization": "Bearer " + d.accessTokenOf(s),
	})
	if err != nil {
		return nil, err
	}
	if status == http.StatusUnauthorized {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		raw, status, _, err = drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, map[string]string{
			"Authorization": "Bearer " + d.accessTokenOf(s),
		})
		if err != nil {
			return nil, err
		}
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, err
	}
	var resp struct {
		Name        string `json:"name"`
		DownloadURL string `json:"@microsoft.graph.downloadUrl"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	if resp.DownloadURL == "" {
		return nil, source.Msg("OneDrive 获取直链失败: 缺少 downloadUrl")
	}
	title := node.Name
	if title == "" {
		title = resp.Name
	}
	rp := source.Simple(resp.DownloadURL, title, map[string]string{})
	return &rp, nil
}

// ---------------------------------------------------------------------------
// Google Drive Driver (Drive v3 API + api.oplist.org refresh_token)
// ---------------------------------------------------------------------------

// GDriveDriver implements Google Drive v3 read-only access.
type GDriveDriver struct {
	GDriveBase string
	rl         *drv.RateLimiter
	rotator    *drv.CredentialRotator
}

// NewGDrive creates a Google Drive driver instance.
func NewGDrive(persist drv.PersistFunc) *GDriveDriver {
	return &GDriveDriver{
		GDriveBase: defaultGDriveBase,
		rl: drv.NewRateLimiter(drv.RateLimitConfig{
			MinDelay:         150 * time.Millisecond,
			MaxJitter:        150 * time.Millisecond,
			CircuitThreshold: 2,
			CircuitCooldown:  60 * time.Second,
		}),
		rotator: drv.NewCredentialRotator(persist),
	}
}

func (d *GDriveDriver) Kind() string { return KindGDrive }

func (d *GDriveDriver) Meta() drv.DriverMeta {
	return drv.DriverMeta{
		Kind:               KindGDrive,
		Name:               "Google Drive",
		LoginModes:         []string{drv.LoginModeToken},
		SupportsSpaces:     false,
		DefaultSafeThreads: 4,
		DefaultMinDelay:    200 * time.Millisecond,
		DefaultMinDelayMs:  200,
		SupportsSubtitle:   true,
	}
}

func (d *GDriveDriver) TakeRotatedCredentials(serverID string) map[string]string {
	return d.rotator.TakeRotatedCredentials(serverID)
}

func (d *GDriveDriver) LoginToken(ctx context.Context, c *http.Client, refreshToken, authProxyBase, name string) (*drv.LoginResult, error) {
	proxy := drv.NewAuthProxy(authProxyBase)
	tok, err := proxy.RefreshToken(ctx, c, KindGDrive, refreshToken)
	if err != nil {
		return nil, err
	}
	display := strings.TrimSpace(name)
	if display == "" {
		display = "Google Drive"
	}
	return &drv.LoginResult{
		ServerID: "gdrive://default",
		Name:     display,
		UserName: "gdrive",
		Token:    tok.AccessToken,
		Extra: map[string]string{
			"access_token":    tok.AccessToken,
			"refresh_token":   tok.RefreshToken,
			"auth_proxy_base": proxy.BaseURL,
		},
	}, nil
}

func (d *GDriveDriver) refreshForServer(ctx context.Context, c *http.Client, s *source.Server) error {
	updates, err := d.rotator.Refresh(s.ID, func() (map[string]string, error) {
		proxy := drv.NewAuthProxy(drv.ExtraGet(s, "auth_proxy_base"))
		tok, err := proxy.RefreshToken(ctx, c, KindGDrive, drv.ExtraGet(s, "refresh_token"))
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

func (d *GDriveDriver) accessTokenOf(s *source.Server) string {
	if at := drv.ExtraGet(s, "access_token"); at != "" {
		return at
	}
	if s.Token != nil {
		return *s.Token
	}
	return ""
}

func (d *GDriveDriver) ProbeRoot(ctx context.Context, c *http.Client, s *source.Server, rootID string) error {
	_, err := d.ListDir(ctx, c, s, rootID)
	return err
}

func (d *GDriveDriver) ListDir(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	nodes, status, err := d.listDirOnce(ctx, c, s, dirID)
	if err != nil && status == http.StatusUnauthorized {
		if rerr := d.refreshForServer(ctx, c, s); rerr != nil {
			return nil, rerr
		}
		nodes, _, err = d.listDirOnce(ctx, c, s, dirID)
	}
	return nodes, err
}

func (d *GDriveDriver) listDirOnce(ctx context.Context, c *http.Client, s *source.Server, dirID string) ([]drv.FileNode, int, error) {
	parentID := strings.TrimSpace(dirID)
	if parentID == "" || parentID == "/" {
		parentID = "root"
	}
	q := fmt.Sprintf("'%s' in parents and trashed = false", strings.ReplaceAll(parentID, "'", `\'`))
	fields := "files(id,name,mimeType,size,modifiedTime,md5Checksum,thumbnailLink)"
	endpoint := fmt.Sprintf("%s/drive/v3/files?q=%s&fields=%s&pageSize=200&supportsAllDrives=true&includeItemsFromAllDrives=true",
		d.GDriveBase, url.QueryEscape(q), url.QueryEscape(fields))

	raw, status, _, err := drv.DoJSON(ctx, c, http.MethodGet, endpoint, nil, map[string]string{
		"Authorization": "Bearer " + d.accessTokenOf(s),
	})
	if err != nil {
		return nil, status, err
	}
	if err := drv.CheckStatus(d.rl, s.ID, status, raw); err != nil {
		return nil, status, err
	}
	var resp struct {
		Files []struct {
			ID            string `json:"id"`
			Name          string `json:"name"`
			MimeType      string `json:"mimeType"`
			Size          string `json:"size"`
			ModifiedTime  string `json:"modifiedTime"`
			MD5Checksum   string `json:"md5Checksum"`
			ThumbnailLink string `json:"thumbnailLink"`
		} `json:"files"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, status, err
	}
	out := make([]drv.FileNode, 0, len(resp.Files))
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
			IsDir:    f.MimeType == "application/vnd.google-apps.folder",
			Size:     sz,
			ModTime:  modUnix,
			ETag:     f.MD5Checksum,
			ParentID: parentID,
			ThumbURL: f.ThumbnailLink,
		})
	}
	return out, status, nil
}

func (d *GDriveDriver) ResolvePlay(ctx context.Context, c *http.Client, s *source.Server, node drv.FileNode, _ string) (*source.ResolvedPlay, error) {
	if err := d.rl.Wait(ctx, s.ID); err != nil {
		return nil, err
	}
	at := d.accessTokenOf(s)
	if at == "" {
		if err := d.refreshForServer(ctx, c, s); err != nil {
			return nil, err
		}
		at = d.accessTokenOf(s)
	}
	playURL := fmt.Sprintf("%s/drive/v3/files/%s?alt=media&supportsAllDrives=true",
		d.GDriveBase, url.PathEscape(node.ID))
	rp := source.Simple(playURL, node.Name, map[string]string{
		"Authorization": "Bearer " + at,
	})
	return &rp, nil
}
