package uhd

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/httpx"
)

// Client 封装 UHD 全套 HTTP API（流媒体 / 测速 / 同看 HTTP / 团队管理 v2）。
type Client struct {
	httpClient *http.Client // 可在测试中注入；nil 时使用 httpx.EmbyClient()
}

func NewClient() *Client { return &Client{} }

func (c *Client) hc() *http.Client {
	if c != nil && c.httpClient != nil {
		return c.httpClient
	}
	return httpx.EmbyClient()
}

// DefaultBaseURL 是 UHDNow 官方公开登录与网页授权入口（用户未手动指定自定义地址时默认使用）。
const DefaultBaseURL = "https://www.uhdnow.com"

// NormBase 归一化 UHD 基础地址（留空默认官方地址、补 https://、去尾斜杠、去空白）。
func NormBase(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return DefaultBaseURL, nil
	}
	if !strings.Contains(s, "://") {
		s = "https://" + s
	}
	s = strings.TrimRight(s, "/")
	u, err := url.Parse(s)
	if err != nil || u.Host == "" {
		return "", fmt.Errorf("UHD 服务器地址格式无效: %s", raw)
	}
	return s, nil
}

// ResolveImageURL 将 UHD 返回的相对图片路径（/img/...）拼到 API_BASE；完整 URL 原样返回。
func ResolveImageURL(apiBase, raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	if strings.HasPrefix(s, "http://") || strings.HasPrefix(s, "https://") {
		return s
	}
	base := strings.TrimRight(strings.TrimSpace(apiBase), "/")
	if base == "" {
		return ""
	}
	if !strings.HasPrefix(s, "/") {
		s = "/" + s
	}
	return base + s
}

// doJSON 发送带裸 Authorization token 的 JSON 请求并解包 {"ok":true,"data":...}。
func (c *Client) doJSON(ctx context.Context, method, fullURL, token string, reqBody any, out any) error {
	var bodyReader io.Reader
	if reqBody != nil {
		b, err := json.Marshal(reqBody)
		if err != nil {
			return fmt.Errorf("序列化请求失败: %w", err)
		}
		bodyReader = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, fullURL, bodyReader)
	if err != nil {
		return fmt.Errorf("构造请求失败: %w", err)
	}
	req.Header.Set("User-Agent", httpx.UA())
	if reqBody != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if token != "" {
		// ★ UHD 规范：Authorization 为裸 token，不带 Bearer 前缀
		req.Header.Set("Authorization", token)
	}
	resp, err := c.hc().Do(req)
	if err != nil {
		return fmt.Errorf("网络请求失败: %w", err)
	}
	defer resp.Body.Close()

	raw, err := io.ReadAll(io.LimitReader(resp.Body, 16<<20))
	if err != nil {
		return fmt.Errorf("读取响应失败: %w", err)
	}

	var env apiEnvelope
	parsed := json.Unmarshal(raw, &env) == nil

	if resp.StatusCode < 200 || resp.StatusCode >= 300 || (parsed && !env.OK) {
		ae := &APIError{Status: resp.StatusCode}
		if parsed && env.Msg != "" {
			ae.Msg = env.Msg
		} else {
			ae.Msg = fmt.Sprintf("HTTP %d", resp.StatusCode)
		}
		if ra := strings.TrimSpace(resp.Header.Get("Retry-After")); ra != "" {
			if n, err := strconv.Atoi(ra); err == nil {
				ae.RetryAfter = n
			}
		}
		return ae
	}
	if out == nil || len(env.Data) == 0 || string(env.Data) == "null" {
		return nil
	}
	if err := json.Unmarshal(env.Data, out); err != nil {
		return fmt.Errorf("解析响应数据失败: %w", err)
	}
	return nil
}

// ---------------------------------------------------------------- 1. 认证与授权

func (c *Client) Login(ctx context.Context, uhdBase, username, password string) (*LoginResponse, error) {
	base, err := NormBase(uhdBase)
	if err != nil {
		return nil, err
	}
	var out LoginResponse
	err = c.doJSON(ctx, http.MethodPost, base+"/api/v1/stream/login", "", map[string]string{
		"username": strings.TrimSpace(username),
		"password": password,
	}, &out)
	if err != nil {
		return nil, err
	}
	if out.Token == "" {
		return nil, &APIError{Status: 401, Msg: "服务端未返回登录令牌"}
	}
	return &out, nil
}

func (c *Client) LoginCode(ctx context.Context, uhdBase, code string) (*LoginResponse, error) {
	base, err := NormBase(uhdBase)
	if err != nil {
		return nil, err
	}
	clean := strings.ReplaceAll(strings.TrimSpace(code), " ", "")
	if len(clean) != 8 {
		return nil, errors.New("登录码需为 8 位数字（请保留前导 0）")
	}
	var out LoginResponse
	err = c.doJSON(ctx, http.MethodPost, base+"/api/v1/stream/login/code", "", map[string]string{
		"code": clean,
	}, &out)
	if err != nil {
		return nil, err
	}
	if out.Token == "" {
		return nil, &APIError{Status: 401, Msg: "服务端未返回登录令牌"}
	}
	return &out, nil
}

// BuildAuthorizeURL 构造浏览器授权登录地址（GET /authorize?callback=...&state=...&client=LinPlayer）。
func BuildAuthorizeURL(webBase, callback, clientName string) (authURL, state string, err error) {
	base, err := NormBase(webBase)
	if err != nil {
		return "", "", err
	}
	if strings.TrimSpace(callback) == "" {
		callback = "uhdnow://linplayer/auth"
	}
	if strings.TrimSpace(clientName) == "" {
		clientName = "LinPlayer"
	}
	var rnd [16]byte
	if _, err := rand.Read(rnd[:]); err != nil {
		return "", "", err
	}
	state = hex.EncodeToString(rnd[:])
	q := url.Values{}
	q.Set("callback", callback)
	q.Set("state", state)
	q.Set("client", clientName)
	return base + "/authorize?" + q.Encode(), state, nil
}

func (c *Client) Logout(ctx context.Context, apiBase, token string) error {
	base := strings.TrimRight(strings.TrimSpace(apiBase), "/")
	if base == "" || token == "" {
		return nil
	}
	return c.doJSON(ctx, http.MethodPost, base+"/api/v1/stream/logout", token, nil, nil)
}

// ---------------------------------------------------------------- 2. 播放线路（UHD_BASE -> API_BASE -> MEDIA_BASE）

func (c *Client) PlaybackDomains(ctx context.Context, uhdBase, token string) ([]PlaybackDomain, error) {
	base := strings.TrimRight(strings.TrimSpace(uhdBase), "/")
	var out []PlaybackDomain
	if err := c.doJSON(ctx, http.MethodGet, base+"/api/v1/stream/playback/domains", token, nil, &out); err != nil {
		return nil, err
	}
	for i := range out {
		out[i].Domain = strings.TrimRight(strings.TrimSpace(out[i].Domain), "/")
		out[i].Name = strings.TrimSpace(out[i].Name)
	}
	return out, nil
}

func (c *Client) ResolveDomain(ctx context.Context, apiBase, token, domainID string) (string, error) {
	base := strings.TrimRight(strings.TrimSpace(apiBase), "/")
	u := base + "/api/v1/stream/playback/domains/" + url.PathEscape(domainID) + "/resolve"
	var out ResolvedDomain
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return "", err
	}
	res := strings.TrimRight(strings.TrimSpace(out.Domain), "/")
	if res == "" {
		return base, nil
	}
	return res, nil
}

// ---------------------------------------------------------------- 3. 目录与发现

func (c *Client) Collections(ctx context.Context, apiBase, token, mode string) ([]Collection, error) {
	q := url.Values{}
	if mode == "anime" || mode == "normal" {
		q.Set("mode", mode)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/collections"
	if enc := q.Encode(); enc != "" {
		u += "?" + enc
	}
	var out CollectionsResponse
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return out.Items, nil
}

func (c *Client) CollectionItems(ctx context.Context, apiBase, token, collectionID, mediaType, sortBy, sortOrder string, limit int, cursor string) (*MediaCursorResponse, error) {
	q := url.Values{}
	if mediaType == "movie" || mediaType == "tv" {
		q.Set("type", mediaType)
	}
	if sortBy != "" {
		q.Set("sort_by", sortBy)
	}
	if sortOrder == "asc" || sortOrder == "desc" {
		q.Set("sort_order", sortOrder)
	}
	if limit > 0 {
		if limit > 100 {
			limit = 100
		}
		q.Set("limit", strconv.Itoa(limit))
	}
	if cursor != "" {
		q.Set("cursor", cursor)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/collections/" + url.PathEscape(collectionID) + "/items"
	if enc := q.Encode(); enc != "" {
		u += "?" + enc
	}
	var out MediaCursorResponse
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) Search(ctx context.Context, apiBase, token, mode, query string, tmdbID int64, mediaType string, limit int) (*SearchResult, error) {
	q := url.Values{}
	if tmdbID > 0 {
		q.Set("tmdb_id", strconv.FormatInt(tmdbID, 10))
	} else {
		q.Set("q", query)
		if mode == "anime" || mode == "normal" {
			q.Set("mode", mode)
		}
		if limit > 0 {
			if limit > 100 {
				limit = 100
			}
			q.Set("limit", strconv.Itoa(limit))
		}
	}
	if mediaType == "movie" || mediaType == "tv" {
		q.Set("type", mediaType)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/search?" + q.Encode()
	var out SearchResult
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) Hot(ctx context.Context, apiBase, token, mode, mediaType string, limit int) ([]MediaSummary, error) {
	q := url.Values{}
	if mode == "anime" || mode == "normal" {
		q.Set("mode", mode)
	}
	if mediaType == "movie" || mediaType == "tv" {
		q.Set("type", mediaType)
	}
	if limit > 0 {
		if limit > 100 {
			limit = 100
		}
		q.Set("limit", strconv.Itoa(limit))
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/hot"
	if enc := q.Encode(); enc != "" {
		u += "?" + enc
	}
	var out HotResult
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return out.Items, nil
}

func (c *Client) CalendarDays(ctx context.Context, apiBase, token, mode string) ([]CalendarDay, error) {
	q := url.Values{}
	if mode == "anime" || mode == "normal" {
		q.Set("mode", mode)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/calendar/days"
	if enc := q.Encode(); enc != "" {
		u += "?" + enc
	}
	var out []CalendarDay
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

func (c *Client) CalendarItems(ctx context.Context, apiBase, token, mode string, weekday int) ([]CalendarMediaItem, error) {
	if weekday < 1 || weekday > 7 {
		return nil, errors.New("weekday 须在 1..7 之间")
	}
	q := url.Values{}
	q.Set("weekday", strconv.Itoa(weekday))
	if mode == "anime" || mode == "normal" {
		q.Set("mode", mode)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/calendar/items?" + q.Encode()
	var out CalendarItemsResult
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return out.Items, nil
}

func (c *Client) Genres(ctx context.Context, apiBase, token string) ([]Genre, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/genres"
	var out []Genre
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

func (c *Client) PersonDetail(ctx context.Context, apiBase, token, personID string) (*PersonCard, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/persons/" + url.PathEscape(personID)
	var out PersonCard
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) PersonWorks(ctx context.Context, apiBase, token, personID, mediaType, sortBy, sortOrder string, limit int, cursor string) (*MediaCursorResponse, error) {
	q := url.Values{}
	if mediaType == "movie" || mediaType == "tv" {
		q.Set("type", mediaType)
	}
	if sortBy != "" {
		q.Set("sort_by", sortBy)
	}
	if sortOrder == "asc" || sortOrder == "desc" {
		q.Set("sort_order", sortOrder)
	}
	if limit > 0 {
		if limit > 100 {
			limit = 100
		}
		q.Set("limit", strconv.Itoa(limit))
	}
	if cursor != "" {
		q.Set("cursor", cursor)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/library/persons/" + url.PathEscape(personID) + "/works"
	if enc := q.Encode(); enc != "" {
		u += "?" + enc
	}
	var out MediaCursorResponse
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// ---------------------------------------------------------------- 4. 媒体详情与资源

func (c *Client) Credits(ctx context.Context, apiBase, token, mediaID, role string, limit int, cursor string) (*CreditsPage, error) {
	q := url.Values{}
	if role == "director" || role == "actor" {
		q.Set("role", role)
	}
	if limit > 0 {
		if limit > 100 {
			limit = 100
		}
		q.Set("limit", strconv.Itoa(limit))
	}
	if cursor != "" {
		q.Set("cursor", cursor)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/media/" + url.PathEscape(mediaID) + "/credits"
	if enc := q.Encode(); enc != "" {
		u += "?" + enc
	}
	var out CreditsPage
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) MovieDetail(ctx context.Context, apiBase, token, id string) (*MovieDetail, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/movies/" + url.PathEscape(id)
	var out MovieDetail
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) MovieAssets(ctx context.Context, apiBase, token, id string) (*AssetResponse, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/movies/" + url.PathEscape(id) + "/assets"
	var out AssetResponse
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TVDetail(ctx context.Context, apiBase, token, id string) (*TVDetail, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/tv/" + url.PathEscape(id)
	var out TVDetail
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TVPlaybackState(ctx context.Context, apiBase, token, id string) (*TVPlaybackState, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/tv/" + url.PathEscape(id) + "/playback-state"
	var out TVPlaybackState
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TVSeasons(ctx context.Context, apiBase, token, id string) ([]SeasonCard, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/tv/" + url.PathEscape(id) + "/seasons"
	var out SeasonsResponse
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return out.Items, nil
}

func (c *Client) SeasonEpisodes(ctx context.Context, apiBase, token, tvID, seasonID string, page, pageSize int) (*EpisodePage, error) {
	if page < 1 {
		page = 1
	}
	if pageSize < 1 {
		pageSize = 50
	}
	if pageSize > 100 {
		pageSize = 100
	}
	u := fmt.Sprintf("%s/api/v1/stream/tv/%s/seasons/%s/episodes?page=%d&page_size=%d",
		strings.TrimRight(apiBase, "/"), url.PathEscape(tvID), url.PathEscape(seasonID), page, pageSize)
	var out EpisodePage
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) EpisodeDetail(ctx context.Context, apiBase, token, episodeID string) (*EpisodeDetailResponse, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/episodes/" + url.PathEscape(episodeID)
	var out EpisodeDetailResponse
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) EpisodeAssets(ctx context.Context, apiBase, token, episodeID string) (*AssetResponse, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/episodes/" + url.PathEscape(episodeID) + "/assets"
	var out AssetResponse
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// ---------------------------------------------------------------- 5. 播放进度上报

func (c *Client) ReportPlayback(ctx context.Context, apiBase, token, action, itemType, itemID, assetID string, positionMS int64) (*UserState, error) {
	if positionMS < 0 {
		positionMS = 0
	}
	if positionMS > 604800000 {
		positionMS = 604800000
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/playback/" + action
	var out struct {
		UserState UserState `json:"user_state"`
	}
	err := c.doJSON(ctx, http.MethodPost, u, token, map[string]any{
		"item_type":   itemType,
		"item_id":     itemID,
		"asset_id":    assetID,
		"position_ms": positionMS,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out.UserState, nil
}

// ---------------------------------------------------------------- 6. 个人状态与馆偏好

func (c *Client) PlaybackStates(ctx context.Context, apiBase, token string, limit int) (*PlaybackStatesData, error) {
	if limit <= 0 {
		limit = 20
	}
	if limit > 100 {
		limit = 100
	}
	u := fmt.Sprintf("%s/api/v1/stream/me/playback-states?limit=%d", strings.TrimRight(apiBase, "/"), limit)
	var out PlaybackStatesData
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) FavoritesMedia(ctx context.Context, apiBase, token, itemType string, limit int, cursor string) (*FavoriteCursorMedia, error) {
	q := url.Values{}
	q.Set("type", itemType)
	if limit > 0 {
		if limit > 100 {
			limit = 100
		}
		q.Set("limit", strconv.Itoa(limit))
	}
	if cursor != "" {
		q.Set("cursor", cursor)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/me/favorites?" + q.Encode()
	var out FavoriteCursorMedia
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) FavoritesPerson(ctx context.Context, apiBase, token string, limit int, cursor string) (*FavoriteCursorPerson, error) {
	q := url.Values{}
	q.Set("type", "person")
	if limit > 0 {
		if limit > 100 {
			limit = 100
		}
		q.Set("limit", strconv.Itoa(limit))
	}
	if cursor != "" {
		q.Set("cursor", cursor)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/me/favorites?" + q.Encode()
	var out FavoriteCursorPerson
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) SetFavorite(ctx context.Context, apiBase, token, itemType, itemID string, fav bool) error {
	base := strings.TrimRight(apiBase, "/")
	if fav {
		return c.doJSON(ctx, http.MethodPost, base+"/api/v1/stream/me/favorites", token, map[string]string{
			"item_type": itemType,
			"item_id":   itemID,
		}, nil)
	}
	u := fmt.Sprintf("%s/api/v1/stream/me/favorites/%s/%s", base, url.PathEscape(itemType), url.PathEscape(itemID))
	return c.doJSON(ctx, http.MethodDelete, u, token, nil, nil)
}

func (c *Client) SetPlayed(ctx context.Context, apiBase, token, itemType, itemID string, played bool) error {
	base := strings.TrimRight(apiBase, "/")
	if played {
		return c.doJSON(ctx, http.MethodPost, base+"/api/v1/stream/me/played", token, map[string]string{
			"item_type": itemType,
			"item_id":   itemID,
		}, nil)
	}
	u := fmt.Sprintf("%s/api/v1/stream/me/played/%s/%s", base, url.PathEscape(itemType), url.PathEscape(itemID))
	return c.doJSON(ctx, http.MethodDelete, u, token, nil, nil)
}

func (c *Client) LibraryPrefs(ctx context.Context, apiBase, token string) (*LibraryOverview, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/me/library"
	var out LibraryOverview
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) UpdateLibraryPrefs(ctx context.Context, apiBase, token, mode string, collectionIDs []string, includeIDs bool) (*LibraryPreferences, error) {
	body := map[string]any{"mode": mode}
	if includeIDs {
		body["collection_ids"] = collectionIDs
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/me/library"
	var out LibraryPreferences
	if err := c.doJSON(ctx, http.MethodPut, u, token, body, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// ---------------------------------------------------------------- 7. 流量与套餐

func (c *Client) Traffic(ctx context.Context, apiBase, token string) (*TrafficDTO, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/traffic/me"
	var out TrafficDTO
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) Subscription(ctx context.Context, apiBase, token string) (*Subscription, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/subscriptions/me"
	var out Subscription
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// ---------------------------------------------------------------- 8. 线路测速（MEDIA_BASE）

func (c *Client) SpeedTestNetworkInfo(ctx context.Context, mediaBase, token string) (*SpeedTestNetworkInfo, error) {
	u := strings.TrimRight(mediaBase, "/") + "/api/v1/stream/speed-test/network-info"
	var out SpeedTestNetworkInfo
	if err := c.doJSON(ctx, http.MethodGet, u, token, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// RunSpeedTest 完整执行 4 步测速：建会话 -> 下载 32/64/100 MiB（实时进度回调）-> 上报结果。
func (c *Client) RunSpeedTest(
	ctx context.Context,
	mediaBase, token, parentDomainID, domainName string,
	sizeMiB int,
	onProgress func(downloaded, total int64, instMbps float64),
) (*SpeedTestResult, error) {
	if sizeMiB != 32 && sizeMiB != 64 && sizeMiB != 100 {
		sizeMiB = 32
	}
	base := strings.TrimRight(mediaBase, "/")
	var sess SpeedTestSession
	if err := c.doJSON(ctx, http.MethodPost, base+"/api/v1/stream/speed-test/session", token, map[string]any{
		"parent_domain_id": parentDomainID,
		"size_mib":         sizeMiB,
	}, &sess); err != nil {
		return nil, err
	}
	if sess.SessionID == "" || sess.ReportToken == "" {
		return nil, errors.New("测速会话创建失败")
	}

	dlURL := fmt.Sprintf("%s/api/v1/stream/speed-test/download?session_id=%s&size_mb=%d",
		base, url.QueryEscape(sess.SessionID), sizeMiB)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, dlURL, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", token)
	req.Header.Set("User-Agent", httpx.UA())

	resp, err := c.hc().Do(req)
	if err != nil {
		return nil, fmt.Errorf("测速下载失败: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, &APIError{Status: resp.StatusCode, Msg: fmt.Sprintf("测速下载被拒绝 (HTTP %d)", resp.StatusCode)}
	}

	totalBytes := resp.ContentLength
	if totalBytes <= 0 {
		totalBytes = int64(sizeMiB) * 1024 * 1024
	}

	buf := make([]byte, 64*1024)
	t0 := time.Now()
	var downloaded, warmBytes, lastPeakBytes, lastUIBytes int64
	var warmAt time.Time
	lastPeakAt := t0
	lastUIAt := t0
	var peakMbps, smoothMbps float64
	sampleCount := 0

	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			downloaded += int64(n)
			now := time.Now()
			// 前 300ms / 1 MiB 视为热身，不计入平均速率
			if warmAt.IsZero() && now.Sub(t0) >= 300*time.Millisecond && downloaded > 1024*1024 {
				warmAt = now
				warmBytes = downloaded
			}
			// 250ms 窗口统计真实峰值与上报采样数（避免短窗口抖动虚高）
			if dt := now.Sub(lastPeakAt); dt >= 250*time.Millisecond {
				instPeak := float64(downloaded-lastPeakBytes) * 8.0 / dt.Seconds() / 1e6
				if instPeak > peakMbps {
					peakMbps = instPeak
				}
				sampleCount++
				lastPeakAt = now
				lastPeakBytes = downloaded
			}
			// 40ms (~25Hz) 高频 EMA 平滑推送前端，进度条与仪表盘指针如丝顺滑不卡顿
			if dtUI := now.Sub(lastUIAt); dtUI >= 40*time.Millisecond {
				rawInst := float64(downloaded-lastUIBytes) * 8.0 / dtUI.Seconds() / 1e6
				if smoothMbps <= 0 {
					smoothMbps = rawInst
				} else {
					smoothMbps = smoothMbps*0.72 + rawInst*0.28
				}
				lastUIAt = now
				lastUIBytes = downloaded
				if onProgress != nil {
					onProgress(downloaded, totalBytes, smoothMbps)
				}
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			return nil, fmt.Errorf("测速中断: %w", rerr)
		}
	}

	elapsed := time.Since(t0)
	if elapsed < time.Millisecond {
		elapsed = time.Millisecond
	}
	avgDur := elapsed
	avgBytes := downloaded
	if !warmAt.IsZero() && time.Since(warmAt) >= 250*time.Millisecond {
		avgDur = time.Since(warmAt)
		avgBytes = downloaded - warmBytes
	}
	avgMbps := float64(avgBytes) * 8.0 / avgDur.Seconds() / 1e6
	if peakMbps < avgMbps {
		peakMbps = avgMbps
	}
	if sampleCount < 1 {
		sampleCount = 1
	}

	// 上报统计（失败不影响展示本地测速结果）
	reportErr := c.doJSON(ctx, http.MethodPost, base+"/api/v1/stream/speed-test/report", token, map[string]any{
		"session_id":              sess.SessionID,
		"report_token":            sess.ReportToken,
		"average_mbps":            avgMbps,
		"peak_mbps":               peakMbps,
		"elapsed_ms":              elapsed.Milliseconds(),
		"sample_count":            sampleCount,
		"server_downloaded_bytes": downloaded,
	}, nil)

	return &SpeedTestResult{
		DomainID:      parentDomainID,
		DomainName:    domainName,
		MediaBase:     base,
		SizeMiB:       sizeMiB,
		AverageMbps:   avgMbps,
		PeakMbps:      peakMbps,
		ElapsedMS:     elapsed.Milliseconds(),
		Downloaded:    downloaded,
		ReportedToAPI: reportErr == nil,
	}, nil
}

// ---------------------------------------------------------------- 9. 同看 HTTP 接口

func (c *Client) WatchPartyCreate(ctx context.Context, apiBase, token, assetID string, maxMembers int) (*WatchPartyCreated, error) {
	body := map[string]any{"asset_id": assetID}
	if maxMembers >= 1 && maxMembers <= 10 {
		body["max_members"] = maxMembers
	}
	var out WatchPartyCreated
	err := c.doJSON(ctx, http.MethodPost, strings.TrimRight(apiBase, "/")+"/api/v1/stream/watch-parties", token, body, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) WatchPartyJoin(ctx context.Context, apiBase, token, invite string) (*WatchPartyJoined, error) {
	clean := strings.ReplaceAll(strings.TrimSpace(invite), " ", "")
	var out WatchPartyJoined
	err := c.doJSON(ctx, http.MethodPost, strings.TrimRight(apiBase, "/")+"/api/v1/stream/watch-parties/join", token, map[string]string{
		"invite": clean,
	}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) WatchPartyLeave(ctx context.Context, apiBase, token, roomID string) error {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/watch-parties/" + url.PathEscape(roomID) + "/membership"
	return c.doJSON(ctx, http.MethodDelete, u, token, nil, nil)
}

func (c *Client) WatchPartyKick(ctx context.Context, apiBase, token, roomID, userID string) error {
	u := fmt.Sprintf("%s/api/v1/stream/watch-parties/%s/members/%s",
		strings.TrimRight(apiBase, "/"), url.PathEscape(roomID), url.PathEscape(userID))
	return c.doJSON(ctx, http.MethodDelete, u, token, nil, nil)
}

func (c *Client) WatchPartySetLocked(ctx context.Context, apiBase, token, roomID string, locked bool) error {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/watch-parties/" + url.PathEscape(roomID)
	return c.doJSON(ctx, http.MethodPatch, u, token, map[string]bool{"locked": locked}, nil)
}

func (c *Client) WatchPartyTransferHost(ctx context.Context, apiBase, token, roomID, userID string) error {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/watch-parties/" + url.PathEscape(roomID) + "/host"
	return c.doJSON(ctx, http.MethodPut, u, token, map[string]string{"user_id": userID}, nil)
}

func (c *Client) WatchPartyClose(ctx context.Context, apiBase, token, roomID string) error {
	u := strings.TrimRight(apiBase, "/") + "/api/v1/stream/watch-parties/" + url.PathEscape(roomID)
	return c.doJSON(ctx, http.MethodDelete, u, token, nil, nil)
}

// ---------------------------------------------------------------- 10. 团队管理 v2（/api/v2/team/*）

func (c *Client) TeamOverview(ctx context.Context, apiBase, apiKey string) (*TeamOverview, error) {
	var out TeamOverview
	if err := c.doJSON(ctx, http.MethodGet, strings.TrimRight(apiBase, "/")+"/api/v2/team", apiKey, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TeamUpdateSettings(ctx context.Context, apiBase, apiKey string, deliveryLimit *int, allowDownload *bool) (*TeamSettings, error) {
	body := map[string]any{}
	if deliveryLimit != nil {
		body["active_video_delivery_limit"] = *deliveryLimit
	}
	if allowDownload != nil {
		body["allow_download"] = *allowDownload
	}
	var out TeamSettings
	if err := c.doJSON(ctx, http.MethodPatch, strings.TrimRight(apiBase, "/")+"/api/v2/team/settings", apiKey, body, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TeamCollections(ctx context.Context, apiBase, apiKey string) ([]TeamCollection, error) {
	var out []TeamCollection
	if err := c.doJSON(ctx, http.MethodGet, strings.TrimRight(apiBase, "/")+"/api/v2/team/collections", apiKey, nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

func (c *Client) TeamUploadCollectionCover(ctx context.Context, apiBase, apiKey, collectionID, filePath string) (string, error) {
	f, err := os.Open(filePath)
	if err != nil {
		return "", fmt.Errorf("打开封面文件失败: %w", err)
	}
	defer f.Close()

	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	part, err := mw.CreateFormFile("file", filepath.Base(filePath))
	if err != nil {
		return "", err
	}
	if _, err := io.Copy(part, io.LimitReader(f, 3*1024*1024+1)); err != nil {
		return "", err
	}
	if err := mw.Close(); err != nil {
		return "", err
	}

	u := fmt.Sprintf("%s/api/v2/team/collections/%s/cover", strings.TrimRight(apiBase, "/"), url.PathEscape(collectionID))
	req, err := http.NewRequestWithContext(ctx, http.MethodPut, u, &body)
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", mw.FormDataContentType())
	req.Header.Set("Authorization", apiKey)
	req.Header.Set("User-Agent", httpx.UA())

	resp, err := c.hc().Do(req)
	if err != nil {
		return "", fmt.Errorf("上传封面失败: %w", err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	var env apiEnvelope
	if json.Unmarshal(raw, &env) != nil || resp.StatusCode < 200 || resp.StatusCode >= 300 || !env.OK {
		msg := env.Msg
		if msg == "" {
			msg = fmt.Sprintf("HTTP %d", resp.StatusCode)
		}
		return "", &APIError{Status: resp.StatusCode, Msg: msg}
	}
	var res struct {
		PosterURL string `json:"poster_url"`
	}
	_ = json.Unmarshal(env.Data, &res)
	return res.PosterURL, nil
}

func (c *Client) TeamDeleteCollectionCover(ctx context.Context, apiBase, apiKey, collectionID string) error {
	u := fmt.Sprintf("%s/api/v2/team/collections/%s/cover", strings.TrimRight(apiBase, "/"), url.PathEscape(collectionID))
	return c.doJSON(ctx, http.MethodDelete, u, apiKey, nil, nil)
}

func (c *Client) TeamMembers(ctx context.Context, apiBase, apiKey, q string, expired *bool, sortBy, sortOrder string, limit int, cursor string) (*TeamMemberPage, error) {
	vals := url.Values{}
	if q != "" {
		vals.Set("q", q)
	}
	if expired != nil {
		vals.Set("expired", strconv.FormatBool(*expired))
	}
	if sortBy != "" {
		vals.Set("sort_by", sortBy)
	}
	if sortOrder == "asc" || sortOrder == "desc" {
		vals.Set("sort_order", sortOrder)
	}
	if limit > 0 {
		if limit > 100 {
			limit = 100
		}
		vals.Set("limit", strconv.Itoa(limit))
	}
	if cursor != "" {
		vals.Set("cursor", cursor)
	}
	u := strings.TrimRight(apiBase, "/") + "/api/v2/team/members"
	if enc := vals.Encode(); enc != "" {
		u += "?" + enc
	}
	var out TeamMemberPage
	if err := c.doJSON(ctx, http.MethodGet, u, apiKey, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TeamCreateMember(ctx context.Context, apiBase, apiKey string, in CreateTeamMemberInput) (*TeamMember, error) {
	var out TeamMember
	if err := c.doJSON(ctx, http.MethodPost, strings.TrimRight(apiBase, "/")+"/api/v2/team/members", apiKey, in, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TeamGetMember(ctx context.Context, apiBase, apiKey, memberID string) (*TeamMember, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v2/team/members/" + url.PathEscape(memberID)
	var out TeamMember
	if err := c.doJSON(ctx, http.MethodGet, u, apiKey, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TeamUpdateMember(ctx context.Context, apiBase, apiKey, memberID string, in UpdateTeamMemberInput) (*TeamMember, error) {
	u := strings.TrimRight(apiBase, "/") + "/api/v2/team/members/" + url.PathEscape(memberID)
	var out TeamMember
	if err := c.doJSON(ctx, http.MethodPatch, u, apiKey, in, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) TeamDeleteMember(ctx context.Context, apiBase, apiKey, memberID string) error {
	u := strings.TrimRight(apiBase, "/") + "/api/v2/team/members/" + url.PathEscape(memberID)
	return c.doJSON(ctx, http.MethodDelete, u, apiKey, nil, nil)
}

func (c *Client) TeamSetMemberPassword(ctx context.Context, apiBase, apiKey, memberID, password string) error {
	u := strings.TrimRight(apiBase, "/") + "/api/v2/team/members/" + url.PathEscape(memberID) + "/password"
	return c.doJSON(ctx, http.MethodPut, u, apiKey, map[string]string{"password": password}, nil)
}

func (c *Client) TeamSetMemberTraffic(ctx context.Context, apiBase, apiKey, memberID string, bytes int64) error {
	u := strings.TrimRight(apiBase, "/") + "/api/v2/team/members/" + url.PathEscape(memberID) + "/traffic-usage"
	return c.doJSON(ctx, http.MethodPut, u, apiKey, map[string]int64{"traffic_used_bytes": bytes}, nil)
}

// ---------------------------------------------------------------- 11. 弹幕代理限流器（10 次桶容 / 每 6 秒补 1）

type DanmuRateLimiter struct {
	mu       sync.Mutex
	tokens   float64
	capacity float64
	refillPS float64
	last     time.Time
}

var defaultDanmuLimiter = &DanmuRateLimiter{
	tokens:   10,
	capacity: 10,
	refillPS: 1.0 / 6.0,
	last:     time.Now(),
}

// AllowDanmu 检查 UHD 弹幕令牌桶（10 次容量，每 6 秒恢复 1 次）。
func AllowDanmu() bool {
	l := defaultDanmuLimiter
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	l.tokens += now.Sub(l.last).Seconds() * l.refillPS
	if l.tokens > l.capacity {
		l.tokens = l.capacity
	}
	l.last = now
	if l.tokens < 1.0 {
		return false
	}
	l.tokens -= 1.0
	return true
}
