// Package uhd 实现 UHD 原生流媒体 API、弹幕代理、同看（Watch Party）与团队管理 v2。
//
// 站点地址与账号凭据全部由用户输入并持久化在配置中，代码中不硬编码任何站点域名或凭据。
package uhd

import "encoding/json"

// ---------------------------------------------------------------- 通用包络与错误

type apiEnvelope struct {
	OK   bool            `json:"ok"`
	Data json.RawMessage `json:"data,omitempty"`
	Msg  string          `json:"msg,omitempty"`
}

// APIError 表示 UHD 接口返回的业务/HTTP 错误。
type APIError struct {
	Status     int
	Msg        string
	RetryAfter int // 429 时可选的 Retry-After 秒数
}

func (e *APIError) Error() string {
	if e.Msg != "" {
		return e.Msg
	}
	return "UHD 请求失败"
}

// ---------------------------------------------------------------- 认证与线路

type LoginResponse struct {
	Token     string `json:"token"`
	ExpiresAt string `json:"expires_at"`
}

type PlaybackDomain struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Domain      string `json:"domain"`
	Description string `json:"description,omitempty"`
	SortOrder   int    `json:"sort_order"`
}

type ResolvedDomain struct {
	Domain string `json:"domain"`
}

// ---------------------------------------------------------------- 目录与媒体

type Genre struct {
	ID    int      `json:"id"`
	Name  string   `json:"name"`
	Slugs []string `json:"slugs"`
}

type UserState struct {
	Played       bool    `json:"played"`
	Favorite     bool    `json:"favorite,omitempty"`
	PositionMS   int64   `json:"position_ms"`
	ProgressPct  float64 `json:"progress_pct"`
	LastPlayedAt *string `json:"last_played_at,omitempty"`
}

type Collection struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	MediaType string `json:"media_type"`
	PosterURL string `json:"poster_url"`
	ItemCount int64  `json:"item_count"`
	SystemKey string `json:"system_key,omitempty"`
}

type CollectionsResponse struct {
	Items []Collection `json:"items"`
}

type MediaSummary struct {
	ID             string    `json:"id"`
	Type           string    `json:"type"` // "movie" | "tv"
	Title          string    `json:"title"`
	OriginTitle    string    `json:"origin_title,omitempty"`
	ReleaseDate    string    `json:"release_date,omitempty"`
	ReleaseYear    int64     `json:"release_year"`
	Rating         int32     `json:"rating"` // 十分制 × 10（如 85 = 8.5）
	PosterURL      string    `json:"poster_url,omitempty"`
	FanartURL      string    `json:"fanart_url,omitempty"`
	LogoURL        string    `json:"logo_url,omitempty"`
	Duration       int64     `json:"duration,omitempty"` // 秒
	TotalSeasons   int64     `json:"total_seasons,omitempty"`
	VersionCount   int       `json:"version_count"`
	AssetUpdatedAt string    `json:"asset_updated_at,omitempty"`
	Genres         []Genre   `json:"genres"`
	UserState      UserState `json:"user_state"`
	TMDBID         *int64    `json:"tmdb_id,omitempty"`
	IMDBID         string    `json:"imdb_id,omitempty"`
}

type MediaCursorResponse struct {
	Items      []MediaSummary `json:"items"`
	NextCursor *string        `json:"next_cursor"`
}

type SearchResult struct {
	Items     []MediaSummary `json:"items"`
	Truncated bool           `json:"truncated"`
}

type HotResult struct {
	Items []MediaSummary `json:"items"`
}

type CalendarDay struct {
	Weekday int   `json:"weekday"` // 1=周一 .. 7=周日
	Total   int64 `json:"total"`
}

type CalendarSchedule struct {
	AirDate   string `json:"air_date"`
	Estimated bool   `json:"estimated"`
}

type CalendarMediaItem struct {
	MediaSummary
	Schedule CalendarSchedule `json:"schedule"`
}

type CalendarItemsResult struct {
	Items []CalendarMediaItem `json:"items"`
}

type PersonCard struct {
	ID           string `json:"id"`
	Name         string `json:"name"`
	TMDBID       *int64 `json:"tmdb_id,omitempty"`
	IMDBID       string `json:"imdb_id,omitempty"`
	ImageURL     string `json:"image_url,omitempty"`
	Biography    string `json:"biography,omitempty"`
	Overview     string `json:"overview,omitempty"`
	Birthday     string `json:"birthday,omitempty"`
	DeathDay     string `json:"deathday,omitempty"`
	BirthPlace   string `json:"birth_place,omitempty"`
	PlaceOfBirth string `json:"place_of_birth,omitempty"`
	KnownFor     string `json:"known_for_department,omitempty"`
	Favorite     bool   `json:"favorite"`
}

type Credit struct {
	PersonID  string `json:"person_id"`
	Name      string `json:"name"`
	Role      string `json:"role"` // "director" | "actor"
	Character string `json:"character,omitempty"`
	ImageURL  string `json:"image_url,omitempty"`
}

type CreditsPage struct {
	Items      []Credit `json:"items"`
	NextCursor *string  `json:"next_cursor"`
}

type MovieDetail struct {
	ID             string    `json:"id"`
	Type           string    `json:"type"`
	Title          string    `json:"title"`
	OriginTitle    string    `json:"origin_title,omitempty"`
	Tagline        string    `json:"tagline,omitempty"`
	Description    string    `json:"description,omitempty"`
	ReleaseDate    string    `json:"release_date,omitempty"`
	ReleaseYear    int64     `json:"release_year"`
	Rating         int32     `json:"rating"`
	PosterURL      string    `json:"poster_url,omitempty"`
	FanartURL      string    `json:"fanart_url,omitempty"`
	LogoURL        string    `json:"logo_url,omitempty"`
	Duration       int64     `json:"duration,omitempty"`
	VersionCount   int       `json:"version_count"`
	AssetUpdatedAt string    `json:"asset_updated_at,omitempty"`
	Genres         []Genre   `json:"genres"`
	UserState      UserState `json:"user_state"`
	Status         string    `json:"status,omitempty"`
	TMDBID         *int64    `json:"tmdb_id,omitempty"`
	IMDBID         string    `json:"imdb_id,omitempty"`
	DoubanID       string    `json:"douban_id,omitempty"`
}

type TVDetail struct {
	ID             string    `json:"id"`
	Type           string    `json:"type"`
	Title          string    `json:"title"`
	OriginTitle    string    `json:"origin_title,omitempty"`
	Tagline        string    `json:"tagline,omitempty"`
	Description    string    `json:"description,omitempty"`
	ReleaseDate    string    `json:"release_date,omitempty"`
	ReleaseYear    int64     `json:"release_year"`
	Rating         int32     `json:"rating"`
	PosterURL      string    `json:"poster_url,omitempty"`
	FanartURL      string    `json:"fanart_url,omitempty"`
	LogoURL        string    `json:"logo_url,omitempty"`
	Duration       int64     `json:"duration,omitempty"`
	TotalSeasons   int64     `json:"total_seasons,omitempty"`
	VersionCount   int       `json:"version_count"`
	AssetUpdatedAt string    `json:"asset_updated_at,omitempty"`
	Genres         []Genre   `json:"genres"`
	UserState      UserState `json:"user_state"`
	Status         string    `json:"status,omitempty"`
	TMDBID         *int64    `json:"tmdb_id,omitempty"`
	IMDBID         string    `json:"imdb_id,omitempty"`
	DoubanID       string    `json:"douban_id,omitempty"`
	LastAirDate    string    `json:"last_air_date,omitempty"`
}

type TVPlaybackEpisode struct {
	EpisodeID     string  `json:"episode_id"`
	MediaID       string  `json:"media_id"`
	SeasonID      string  `json:"season_id"`
	SeasonNumber  int64   `json:"season_number"`
	EpisodeNumber int64   `json:"episode_number"`
	Title         string  `json:"title,omitempty"`
	ThumbURL      string  `json:"thumb_url,omitempty"`
	Duration      int64   `json:"duration"`
	PositionMS    int64   `json:"position_ms"`
	ProgressPct   float64 `json:"progress_pct"`
	LastPlayedAt  *string `json:"last_played_at,omitempty"`
}

type TVPlaybackState struct {
	Resume *TVPlaybackEpisode `json:"resume"`
	NextUp *TVPlaybackEpisode `json:"next_up"`
}

type SeasonState struct {
	Played       bool    `json:"played"`
	LastPlayedAt *string `json:"last_played_at,omitempty"`
}

type SeasonCard struct {
	ID            string      `json:"id"`
	MediaID       string      `json:"media_id"`
	SeasonNumber  int64       `json:"season_number"`
	Title         string      `json:"title,omitempty"`
	Description   string      `json:"description,omitempty"`
	PosterURL     string      `json:"poster_url,omitempty"`
	TotalEpisodes int64       `json:"total_episodes"`
	UserState     SeasonState `json:"user_state"`
}

type SeasonsResponse struct {
	Items []SeasonCard `json:"items"`
}

type EpisodeCard struct {
	ID            string    `json:"id"`
	MediaID       string    `json:"media_id"`
	SeasonID      string    `json:"season_id"`
	EpisodeNumber int64     `json:"episode_number"`
	Title         string    `json:"title,omitempty"`
	Description   string    `json:"description,omitempty"`
	AirDate       string    `json:"air_date,omitempty"`
	ThumbURL      string    `json:"thumb_url,omitempty"`
	Duration      int64     `json:"duration"`
	VersionCount  int       `json:"version_count"`
	UserState     UserState `json:"user_state"`
}

type EpisodePage struct {
	Page     int           `json:"page"`
	PageSize int           `json:"page_size"`
	Total    int64         `json:"total"`
	Items    []EpisodeCard `json:"items"`
}

type EpisodeDetailResponse struct {
	Series  MediaSummary `json:"series"`
	Season  SeasonCard   `json:"season"`
	Episode EpisodeCard  `json:"episode"`
}

// ---------------------------------------------------------------- 媒体资源（视频 / 音轨 / 字幕）

type DolbyVisionInfo struct {
	VersionMajor *int `json:"version_major,omitempty"`
	VersionMinor *int `json:"version_minor,omitempty"`
	Profile      *int `json:"profile,omitempty"`
	Level        *int `json:"level,omitempty"`
	RPUPresent   bool `json:"rpu_present"`
	ELPresent    bool `json:"el_present"`
	BLPresent    bool `json:"bl_present"`
	BLCompatID   *int `json:"bl_compat_id,omitempty"`
}

type AudioTrack struct {
	Index         int64  `json:"index"`
	Language      string `json:"language,omitempty"`
	Title         string `json:"title,omitempty"`
	CodecName     string `json:"codec_name,omitempty"`
	BitRate       int64  `json:"bit_rate,omitempty"`
	Channels      int64  `json:"channels,omitempty"`
	ChannelLayout string `json:"channel_layout,omitempty"`
	SampleRate    string `json:"sample_rate,omitempty"`
	IsDefault     bool   `json:"is_default"`
}

type SubtitleTrack struct {
	Index     int64  `json:"index"`
	Language  string `json:"language,omitempty"`
	Title     string `json:"title,omitempty"`
	CodecName string `json:"codec_name,omitempty"`
	IsDefault bool   `json:"is_default"`
	IsForced  bool   `json:"is_forced"`
}

type VideoAsset struct {
	AssetID        string           `json:"asset_id"`
	MediaID        string           `json:"media_id"`
	EpisodeID      string           `json:"episode_id,omitempty"`
	Name           string           `json:"name"`
	DisplayName    string           `json:"display_name"`
	Container      string           `json:"container"`
	Duration       int64            `json:"duration"`
	FileSize       int64            `json:"file_size"`
	BitRate        int64            `json:"bit_rate"`
	Width          int64            `json:"width"`
	Height         int64            `json:"height"`
	Resolution     int32            `json:"resolution"`
	Encoding       string           `json:"encoding"`
	Profile        string           `json:"profile,omitempty"`
	VideoBitRate   int64            `json:"video_bit_rate,omitempty"`
	PixFmt         string           `json:"pix_fmt,omitempty"`
	FrameRate      string           `json:"frame_rate,omitempty"`
	ColorSpace     string           `json:"color_space,omitempty"`
	ColorTransfer  string           `json:"color_transfer,omitempty"`
	ColorPrimaries string           `json:"color_primaries,omitempty"`
	BitDepth       int              `json:"bit_depth,omitempty"`
	VideoRange     string           `json:"video_range"`
	DolbyVision    *DolbyVisionInfo `json:"dolby_vision,omitempty"`
	AudioTracks    []AudioTrack     `json:"audio_tracks"`
	SubtitleTracks []SubtitleTrack  `json:"subtitle_tracks"`
	PlayURL        string           `json:"play_url"`
	DownloadURL    string           `json:"download_url"`
}

type SubtitleAsset struct {
	AssetID     string   `json:"asset_id"`
	MediaID     string   `json:"media_id"`
	EpisodeID   string   `json:"episode_id,omitempty"`
	Languages   []string `json:"languages"`
	DisplayName string   `json:"display_name"`
	Name        string   `json:"name"`
	Format      string   `json:"format"`
	PlayURL     string   `json:"play_url"`
	DownloadURL string   `json:"download_url"`
}

type AssetResponse struct {
	Videos    []VideoAsset    `json:"videos"`
	Subtitles []SubtitleAsset `json:"subtitles"`
}

// ---------------------------------------------------------------- 个人状态 / 馆偏好 / 流量 / 套餐

type PlaybackItem struct {
	ItemType      string  `json:"item_type"` // "movie" | "episode"
	ItemID        string  `json:"item_id"`
	MediaID       string  `json:"media_id"`
	Title         string  `json:"title"`
	SeriesTitle   string  `json:"series_title,omitempty"`
	SeasonID      string  `json:"season_id,omitempty"`
	SeasonNumber  *int64  `json:"season_number,omitempty"`
	EpisodeNumber *int64  `json:"episode_number,omitempty"`
	PosterURL     string  `json:"poster_url,omitempty"`
	FanartURL     string  `json:"fanart_url,omitempty"`
	ThumbURL      string  `json:"thumb_url,omitempty"`
	Duration      int64   `json:"duration"`
	PositionMS    int64   `json:"position_ms"`
	ProgressPct   float64 `json:"progress_pct"`
	LastPlayedAt  *string `json:"last_played_at,omitempty"`
}

type PlaybackStatesData struct {
	Resume []PlaybackItem `json:"resume"`
	NextUp []PlaybackItem `json:"next_up"`
}

type FavoriteCursorMedia struct {
	Total      int64          `json:"total"`
	Items      []MediaSummary `json:"items"`
	NextCursor *string        `json:"next_cursor"`
}

type FavoriteCursorPerson struct {
	Total      int64        `json:"total"`
	Items      []PersonCard `json:"items"`
	NextCursor *string      `json:"next_cursor"`
}

type LibraryPreferences struct {
	Mode                string   `json:"mode"` // "normal" | "anime"
	NormalCollectionIDs []string `json:"normal_collection_ids"`
	AnimeCollectionIDs  []string `json:"anime_collection_ids"`
}

type LibraryCollectionDef struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	RuleKey   string `json:"rule_key,omitempty"`
	Kind      string `json:"kind"` // "source" | "rule"
	SystemKey string `json:"system_key,omitempty"`
	MediaType string `json:"media_type"` // "movie" | "tv"
	Ord       int    `json:"ord"`
}

type LibraryOverview struct {
	Preferences LibraryPreferences     `json:"preferences"`
	Collections []LibraryCollectionDef `json:"collections"`
}

type TrafficDTO struct {
	DisplayUnlimitedTraffic bool   `json:"display_unlimited_traffic"`
	UserID                  string `json:"user_id"`
	UsedBytes               int64  `json:"used_bytes"`
	LimitBytes              int64  `json:"limit_bytes"`
	UpdatedAt               string `json:"updated_at"`
}

type SubscriptionPlan struct {
	DisplayUnlimitedTraffic  bool    `json:"display_unlimited_traffic"`
	ID                       string  `json:"id"`
	Name                     string  `json:"name"`
	Description              string  `json:"description,omitempty"`
	PlanType                 string  `json:"plan_type"`
	TrafficLimit             int64   `json:"traffic_limit"` // GB
	ActiveVideoDeliveryLimit int     `json:"active_video_delivery_limit"`
	LoginDeviceLimit         int     `json:"login_device_limit"`
	MonthlyPrice             float64 `json:"monthly_price"`
	YearlyPrice              float64 `json:"yearly_price"`
	TeamTrafficLimit         *int64  `json:"team_traffic_limit,omitempty"`
	MemberQuota              *int    `json:"member_quota,omitempty"`
	AllowDownload            bool    `json:"allow_download"`
}

type Subscription struct {
	IsTrial                  bool              `json:"is_trial"`
	AllowDownload            bool              `json:"allow_download"`
	DisplayUnlimitedTraffic  bool              `json:"display_unlimited_traffic"`
	UserID                   string            `json:"user_id"`
	PlanID                   string            `json:"plan_id"`
	Plan                     *SubscriptionPlan `json:"plan,omitempty"`
	OwnerID                  *string           `json:"owner_id,omitempty"`
	MemberUsage              *int64            `json:"member_usage,omitempty"`
	SubscribedAt             string            `json:"subscribed_at"`
	ExpiresAt                string            `json:"expires_at"`
	TrafficLimit             int64             `json:"traffic_limit"`
	TrafficLimitBytes        int64             `json:"traffic_limit_bytes"`
	ActiveVideoDeliveryLimit int               `json:"active_video_delivery_limit"`
	RenewDay                 int               `json:"renew_day"`
	AutoRenew                bool              `json:"auto_renew"`
}

// ---------------------------------------------------------------- 测速

type SpeedTestNetworkInfo struct {
	IP              string `json:"ip"`
	Country         string `json:"country"`
	CountryName     string `json:"country_name"`
	Region          string `json:"region"`
	RegionName      string `json:"region_name"`
	Province        string `json:"province"`
	ProvinceName    string `json:"province_name"`
	ISP             string `json:"isp"`
	DisplayLocation string `json:"display_location"`
}

type SpeedTestSession struct {
	SessionID   string `json:"session_id"`
	ReportToken string `json:"report_token"`
}

type SpeedTestResult struct {
	DomainID      string  `json:"domain_id"`
	DomainName    string  `json:"domain_name"`
	MediaBase     string  `json:"media_base"`
	SizeMiB       int     `json:"size_mib"`
	AverageMbps   float64 `json:"average_mbps"`
	PeakMbps      float64 `json:"peak_mbps"`
	ElapsedMS     int64   `json:"elapsed_ms"`
	Downloaded    int64   `json:"downloaded_bytes"`
	ReportedToAPI bool    `json:"reported"`
}

// ---------------------------------------------------------------- 同看（Watch Party）

type WatchPartyCreated struct {
	ID     string `json:"id"`
	Invite string `json:"invite"`
}

type WatchPartyJoined struct {
	ID string `json:"id"`
}

type WatchPartyMember struct {
	UserID string `json:"user_id"`
	Name   string `json:"name"`
	Online bool   `json:"online"`
	Status string `json:"status"`
}

type WatchPartyMedia struct {
	ItemType string `json:"item_type"`
	ItemID   string `json:"item_id"`
	AssetID  string `json:"asset_id"`
}

type WatchPartySnapshot struct {
	ID            string             `json:"id"`
	Invite        string             `json:"invite"`
	HostID        string             `json:"host_id"`
	SelfUserID    string             `json:"self_user_id,omitempty"`
	IsHost        bool               `json:"is_host"`
	MaxMembers    int                `json:"max_members"`
	Locked        bool               `json:"locked"`
	Members       []WatchPartyMember `json:"members"`
	Media         *WatchPartyMedia   `json:"media,omitempty"`
	MediaTitle    string             `json:"media_title,omitempty"`
	Phase         string             `json:"phase"`
	PositionMS    int64              `json:"position_ms"`
	ServerMS      int64              `json:"server_ms"`
	ClockOffsetMS int64              `json:"clock_offset_ms"`
	Rate          float64            `json:"rate"`
	Intent        bool               `json:"intent"`
	Control       string             `json:"control"`
	Epoch         int64              `json:"epoch"`
	Term          int64              `json:"term"`
	Revision      int64              `json:"revision"`
	Connected     bool               `json:"connected"`
	EndReason     string             `json:"end_reason,omitempty"`
}

// ---------------------------------------------------------------- 团队管理 v2

type TeamSettings struct {
	ActiveVideoDeliveryLimit int  `json:"active_video_delivery_limit"`
	AllowDownload            bool `json:"allow_download"`
}

type TeamOverview struct {
	ExpiresAt         string       `json:"expires_at"`
	MemberCount       int          `json:"member_count"`
	MemberLimit       int          `json:"member_limit"` // 0 = 不限
	TrafficLimitBytes int64        `json:"traffic_limit_bytes"`
	TrafficUsedBytes  int64        `json:"traffic_used_bytes"`
	RenewDay          int          `json:"renew_day"`
	Settings          TeamSettings `json:"settings"`
}

type TeamCollection struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	HasCustomCover bool   `json:"has_custom_cover"`
	PosterURL      string `json:"poster_url"`
}

type TeamMember struct {
	ID                       string `json:"id"`
	Username                 string `json:"username"`
	ExpiresAt                string `json:"expires_at"`
	TrafficLimitBytes        int64  `json:"traffic_limit_bytes"`
	TrafficUsedBytes         int64  `json:"traffic_used_bytes"`
	RenewDay                 int    `json:"renew_day"`
	ActiveVideoDeliveryLimit int    `json:"active_video_delivery_limit"`
	AllowDownload            bool   `json:"allow_download"`
	SessionCount             int    `json:"session_count"`
}

type TeamMemberPage struct {
	Items      []TeamMember `json:"items"`
	NextCursor *string      `json:"next_cursor"`
}

type CreateTeamMemberInput struct {
	Username                 string `json:"username"`
	Password                 string `json:"password"`
	ExpiresAt                string `json:"expires_at"`
	TrafficLimitBytes        int64  `json:"traffic_limit_bytes"`
	RenewDay                 *int   `json:"renew_day,omitempty"`
	ActiveVideoDeliveryLimit *int   `json:"active_video_delivery_limit,omitempty"`
	AllowDownload            *bool  `json:"allow_download,omitempty"`
}

type UpdateTeamMemberInput struct {
	ExpiresAt                *string `json:"expires_at,omitempty"`
	TrafficLimitBytes        *int64  `json:"traffic_limit_bytes,omitempty"`
	RenewDay                 *int    `json:"renew_day,omitempty"`
	ActiveVideoDeliveryLimit *int    `json:"active_video_delivery_limit,omitempty"`
	AllowDownload            *bool   `json:"allow_download,omitempty"`
}
