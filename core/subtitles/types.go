// Package subtitles 是 LinPlayer 在线字幕核心引擎（L2 业务层）。
//
// 负责 6 大在线字幕源（迅雷、伪射手 Assrt、OpenSubtitles、射手哈希、SubHD、字幕库 Zimuku）的
// 搜索、展开、安全解包（ZIP/RAR4/RAR5/7z）、内容校验、季集/时长/语种匹配、Cookie 持久化与
// 临时文件生命周期管理。三端外壳统一通过 subtitles.* 跨端命令接入。
package subtitles

import "linplayer/core/config"

const (
	SourceAll           = "all"
	SourceXunlei        = "xunlei"
	SourceAssrt         = "assrt"
	SourceOpenSubtitles = "opensubtitles"
	SourceShooter       = "shooter"
	SourceSubHD         = "subhd"
	SourceZimuku        = "zimuku"

	ActionDownload = "download"
	ActionExpand   = "expand"
	ActionWeb      = "web"

	ChallengeKindWechatQR     = "wechat_qr_code"
	ChallengeKindImageCaptcha = "image_captcha"

	VerifyStateNone       = "none"
	VerifyStateVerified   = "verified"
	VerifyStateUnverified = "unverified"
	VerifyStateExpired    = "expired"

	DefaultAssrtToken   = "tNjXZUnOJWcHznHDyalNMYqqP6IdDdpQ"
	AssrtTokenURL       = "https://assrt.net/usercp.php"
	OpenSubtitlesKeyURL = "https://www.opensubtitles.com/en/consumers"

	// MaxSubtitleFileBytes 单个字幕文件体积上限（5 MiB）。
	MaxSubtitleFileBytes = 5 * 1024 * 1024
	// MaxArchiveBytes 压缩包体积上限（20 MiB）。
	MaxArchiveBytes = 20 * 1024 * 1024
	// MaxRarDictionarySize RAR 解压最大字典尺寸（32 MiB），防止恶意压缩包 OOM。
	MaxRarDictionarySize = 32 * 1024 * 1024
)

// SearchRequest 在线字幕搜索入参。
type SearchRequest struct {
	Source     string   `json:"source"`
	Query      string   `json:"query"`
	Aliases    []string `json:"aliases,omitempty"`
	FileName   string   `json:"file_name,omitempty"`
	LocalPath  string   `json:"local_path,omitempty"`
	TMDBID     string   `json:"tmdb_id,omitempty"`
	IMDBID     string   `json:"imdb_id,omitempty"`
	IsMovie    bool     `json:"is_movie"`
	Season     int      `json:"season,omitempty"`
	Episode    int      `json:"episode,omitempty"`
	DurationMs int64    `json:"duration_ms,omitempty"`
	SessionID  string   `json:"session_id,omitempty"`
}

// SearchResponse 在线字幕搜索返回。
type SearchResponse struct {
	Hits      []SubtitleHit      `json:"hits"`
	Challenge *SubtitleChallenge `json:"challenge,omitempty"`
	Message   string             `json:"message,omitempty"`
}

// ExpandRequest 展开影片页 / Assrt filelist / 多文件压缩包的入参。
type ExpandRequest struct {
	Source    string `json:"source"`
	HitID     string `json:"hit_id"`
	SessionID string `json:"session_id,omitempty"`
}

// ExpandResponse 展开结果。
type ExpandResponse struct {
	Hits      []SubtitleHit      `json:"hits"`
	Challenge *SubtitleChallenge `json:"challenge,omitempty"`
	Message   string             `json:"message,omitempty"`
}

// DownloadRequest 下载并落盘指定字幕条目的入参。
type DownloadRequest struct {
	Source    string `json:"source"`
	HitID     string `json:"hit_id"`
	SessionID string `json:"session_id,omitempty"`
}

// DownloadResult 下载结果（status: "ok" | "challenge" | "duplicate"）。
type DownloadResult struct {
	Status       string             `json:"status"`
	LocalPath    string             `json:"local_path,omitempty"`
	Ext          string             `json:"ext,omitempty"`
	Title        string             `json:"title,omitempty"`
	Lang         string             `json:"lang,omitempty"`
	SHA256       string             `json:"sha256,omitempty"`
	Challenge    *SubtitleChallenge `json:"challenge,omitempty"`
	ArchiveFiles []SubtitleHit      `json:"archive_files,omitempty"`
	Message      string             `json:"message,omitempty"`
}

// BeginVerifyRequest 设置页提前验证 SubHD / Zimuku 或刷新验证码的入参。
type BeginVerifyRequest struct {
	Source  string `json:"source"`
	Refresh bool   `json:"refresh,omitempty"`
}

// BeginVerifyResponse 提前验证返回。
type BeginVerifyResponse struct {
	Verified  bool               `json:"verified"`
	Challenge *SubtitleChallenge `json:"challenge,omitempty"`
	Status    SourceStatus       `json:"status"`
	Message   string             `json:"message,omitempty"`
}

// VerifyRequest 提交人工验证码的入参。
type VerifyRequest struct {
	ChallengeID string `json:"challenge_id"`
	Code        string `json:"code"`
}

// VerifyResult 验证结果。若原动作是下载，验证成功后直接续跑并返回 local_path。
type VerifyResult struct {
	OK         bool               `json:"ok"`
	RetryReady bool               `json:"retry_ready"`
	LocalPath  string             `json:"local_path,omitempty"`
	Ext        string             `json:"ext,omitempty"`
	Title      string             `json:"title,omitempty"`
	Lang       string             `json:"lang,omitempty"`
	SHA256     string             `json:"sha256,omitempty"`
	Challenge  *SubtitleChallenge `json:"challenge,omitempty"`
	Message    string             `json:"message,omitempty"`
}

// CleanupRequest 清理会话或过期缓存入参。
type CleanupRequest struct {
	SessionID string `json:"session_id,omitempty"`
}

// CleanupResponse 清理结果。
type CleanupResponse struct {
	RemovedFiles int `json:"removed_files"`
}

// SuggestZhRequest 无中文字幕轨时静默匹配高置信度中文字幕的入参。
type SuggestZhRequest struct {
	Query      string   `json:"query"`
	Aliases    []string `json:"aliases,omitempty"`
	FileName   string   `json:"file_name,omitempty"`
	LocalPath  string   `json:"local_path,omitempty"`
	TMDBID     string   `json:"tmdb_id,omitempty"`
	IMDBID     string   `json:"imdb_id,omitempty"`
	IsMovie    bool     `json:"is_movie"`
	Season     int      `json:"season,omitempty"`
	Episode    int      `json:"episode,omitempty"`
	DurationMs int64    `json:"duration_ms,omitempty"`
	SessionID  string   `json:"session_id,omitempty"`
}

// SuggestZhResponse 静默匹配返回。
type SuggestZhResponse struct {
	Found bool         `json:"found"`
	Hit   *SubtitleHit `json:"hit,omitempty"`
}

// SubtitleHit 统一的在线字幕候选项结构。
type SubtitleHit struct {
	ID              string   `json:"id"`
	Source          string   `json:"source"`
	Title           string   `json:"title"`
	Heading         string   `json:"heading,omitempty"`
	Summary         string   `json:"summary,omitempty"`
	Lang            string   `json:"lang,omitempty"`
	LangLabel       string   `json:"lang_label,omitempty"`
	LangFilters     [8]bool  `json:"lang_filters"`
	LangTags        []string `json:"lang_tags,omitempty"`
	Ext             string   `json:"ext,omitempty"`
	Action          string   `json:"action"`
	DurationMs      int64    `json:"duration_ms,omitempty"`
	DurationUnknown bool     `json:"duration_unknown,omitempty"`
	ExactMatch      bool     `json:"exact_match,omitempty"`
	Downloads       int      `json:"downloads,omitempty"`
	Group           string   `json:"group,omitempty"`
	Score           float64  `json:"score,omitempty"`
	WebURL          string   `json:"web_url,omitempty"`

	// 内部字段：不序列化给前端，由会话缓存按 ID 持有。
	rawURL       string
	referer      string
	fileID       int64
	subID        string
	archivePath  string
	archiveEntry string
	season       int
	episode      int
	titles       string
	fileName     string
}

// SubtitleChallenge 统一的人机验证交互结构（SubHD 公众号二维码 / Zimuku WAF 图形验证码）。
type SubtitleChallenge struct {
	ChallengeID      string `json:"challenge_id"`
	Source           string `json:"source"`
	Kind             string `json:"kind"`
	Title            string `json:"title"`
	Hint             string `json:"hint"`
	ImageDataURI     string `json:"image_data_uri,omitempty"`
	InputPlaceholder string `json:"input_placeholder"`
	FallbackURL      string `json:"fallback_url,omitempty"`
	CanRefresh       bool   `json:"can_refresh"`
}

// SourceStatus 单个字幕源的状态与验证状态（供设置页展示）。
type SourceStatus struct {
	Source         string `json:"source"`
	Name           string `json:"name"`
	Enabled        bool   `json:"enabled"`
	RequiresVerify bool   `json:"requires_verify"`
	VerifyState    string `json:"verify_state"`
	VerifiedAt     int64  `json:"verified_at,omitempty"`
	Configured     bool   `json:"configured"`
	ActiveMirror   string `json:"active_mirror,omitempty"`
	Message        string `json:"message,omitempty"`
}

// ConfigResponse subtitles.getConfig 返回的完整配置与状态载荷。
type ConfigResponse struct {
	EnabledSources         []string       `json:"enabled_sources"`
	AssrtToken             string         `json:"assrt_token"`
	OpenSubtitlesAPIKey    string         `json:"opensubtitles_api_key"`
	OpenSubtitlesUser      string         `json:"opensubtitles_user"`
	OpenSubtitlesPass      string         `json:"opensubtitles_pass"`
	ZimukuMirror           string         `json:"zimuku_mirror"`
	SubHDMirror            string         `json:"subhd_mirror"`
	AutoSuggestZh          bool           `json:"auto_suggest_zh"`
	UsingDefaultAssrtToken bool           `json:"using_default_assrt_token"`
	AssrtTokenURL          string         `json:"assrt_token_url"`
	OpenSubtitlesKeyURL    string         `json:"opensubtitles_key_url"`
	SourceStatuses         []SourceStatus `json:"source_statuses"`
}

// Config 对 config.OnlineSubPrefs 的别名，便于包内使用。
type Config = config.OnlineSubPrefs

// ArchiveEntry 压缩包内解出的单个有效字幕条目。
type ArchiveEntry struct {
	Name string
	Ext  string
	Data []byte
}
