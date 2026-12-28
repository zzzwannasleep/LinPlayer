package localmedia

import (
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/fsx"
	"linplayer/core/paths"
)

const IndexSchemaVersion int64 = 1

// GlobalSettings 全局刮削设置（持久化于 userdata/local_media/settings.json）。
type GlobalSettings struct {
	Threads         int    `json:"threads"`                     // 2..12，默认 2
	AIMode          string `json:"ai_mode"`                     // off | fallback | always
	AIModelOverride string `json:"ai_model_override,omitempty"` // 可选覆写翻译模型名
	RulesURL        string `json:"rules_url,omitempty"`         // 云端规则包 URL
}

// DefaultGlobalSettings 返回默认全局刮削设置。
func DefaultGlobalSettings() GlobalSettings {
	return GlobalSettings{
		Threads: DefaultScanThreads,
		AIMode:  AIModeFallback,
	}
}

// Normalized 返回校验与钳制后的副本。
func (g GlobalSettings) Normalized() GlobalSettings {
	out := g
	out.Threads = ClampThreads(out.Threads)
	switch strings.ToLower(strings.TrimSpace(out.AIMode)) {
	case AIModeOff:
		out.AIMode = AIModeOff
	case AIModeAlways:
		out.AIMode = AIModeAlways
	default:
		out.AIMode = AIModeFallback
	}
	out.AIModelOverride = strings.TrimSpace(out.AIModelOverride)
	out.RulesURL = strings.TrimSpace(out.RulesURL)
	return out
}

// SourceScrapeConfig 单个源的刮削开关与扫描目录配置（SPEC §6.2）。
type SourceScrapeConfig struct {
	Enabled       bool              `json:"enabled"`
	ScanRoots     []string          `json:"scan_roots"`
	ScanRootNames map[string]string `json:"scan_root_names,omitempty"`
	DefaultView   string            `json:"default_view"` // "library" | "folder"
}

// DefaultSourceScrapeConfig 返回默认源刮削配置。
func DefaultSourceScrapeConfig() SourceScrapeConfig {
	return SourceScrapeConfig{
		Enabled:       false,
		ScanRoots:     []string{},
		ScanRootNames: map[string]string{},
		DefaultView:   "folder",
	}
}

// Normalized 返回规范化副本。
func (c SourceScrapeConfig) Normalized() SourceScrapeConfig {
	out := c
	if out.ScanRoots == nil {
		out.ScanRoots = []string{}
	}
	if out.ScanRootNames == nil {
		out.ScanRootNames = map[string]string{}
	}
	switch strings.ToLower(strings.TrimSpace(out.DefaultView)) {
	case "library":
		out.DefaultView = "library"
	case "folder":
		out.DefaultView = "folder"
	default:
		if out.Enabled {
			out.DefaultView = "library"
		} else {
			out.DefaultView = "folder"
		}
	}
	return out
}

// MediaIndex 每个源独立的纯应用内媒体库索引（SPEC §6.2）。
type MediaIndex struct {
	SchemaVersion int64                   `json:"schema_version"`
	SourceID      string                  `json:"source_id"`
	UpdatedAt     int64                   `json:"updated_at"`
	Movies        map[string]*MovieItem   `json:"movies"`       // key: "tmdb:movie:<id>"
	Series        map[string]*SeriesItem  `json:"series"`       // key: "tmdb:tv:<id>"
	Unmatched     map[string]*FileBinding `json:"unmatched"`    // key: file_id
	FileMap       map[string]string       `json:"file_map"`     // file_id -> item_id
	WatchStates   map[string]*WatchState  `json:"watch_states"` // item_id -> 进度/已看/收藏
	OfflineRoots  map[string]int64        `json:"offline_roots,omitempty"`
}

// MovieItem 电影条目（可挂载多个 FileBinding 版本）。
type MovieItem struct {
	ID            string         `json:"id"`
	TMDBID        int64          `json:"tmdb_id"`
	IMDBID        string         `json:"imdb_id,omitempty"`
	Title         string         `json:"title"`
	OriginalTitle string         `json:"original_title,omitempty"`
	Overview      string         `json:"overview,omitempty"`
	Tagline       string         `json:"tagline,omitempty"`
	Year          int            `json:"year,omitempty"`
	PremiereDate  string         `json:"premiere_date,omitempty"`
	Rating        float64        `json:"rating,omitempty"`
	RuntimeSecs   float64        `json:"runtime_secs,omitempty"`
	Genres        []string       `json:"genres,omitempty"`
	Tags          []string       `json:"tags,omitempty"`
	Studios       []StudioInfo   `json:"studios,omitempty"`
	People        []PersonCredit `json:"people,omitempty"`
	PosterURL     string         `json:"poster_url,omitempty"`
	BackdropURL   string         `json:"backdrop_url,omitempty"`
	LocalPoster   string         `json:"local_poster,omitempty"`
	LocalBackdrop string         `json:"local_backdrop,omitempty"`
	AddedAt       int64          `json:"added_at"`
	UpdatedAt     int64          `json:"updated_at"`
	Versions      []FileBinding  `json:"versions"`
}

// SeriesItem 剧集条目。
type SeriesItem struct {
	ID            string              `json:"id"`
	TMDBID        int64               `json:"tmdb_id"`
	IMDBID        string              `json:"imdb_id,omitempty"`
	Title         string              `json:"title"`
	OriginalTitle string              `json:"original_title,omitempty"`
	Overview      string              `json:"overview,omitempty"`
	Tagline       string              `json:"tagline,omitempty"`
	Year          int                 `json:"year,omitempty"`
	PremiereDate  string              `json:"premiere_date,omitempty"`
	Status        string              `json:"status,omitempty"`
	Rating        float64             `json:"rating,omitempty"`
	RuntimeSecs   float64             `json:"runtime_secs,omitempty"`
	Genres        []string            `json:"genres,omitempty"`
	Tags          []string            `json:"tags,omitempty"`
	Studios       []StudioInfo        `json:"studios,omitempty"`
	People        []PersonCredit      `json:"people,omitempty"`
	PosterURL     string              `json:"poster_url,omitempty"`
	BackdropURL   string              `json:"backdrop_url,omitempty"`
	LocalPoster   string              `json:"local_poster,omitempty"`
	LocalBackdrop string              `json:"local_backdrop,omitempty"`
	AddedAt       int64               `json:"added_at"`
	UpdatedAt     int64               `json:"updated_at"`
	Seasons       map[int]*SeasonItem `json:"seasons"`
}

// SeasonItem 单季条目。
type SeasonItem struct {
	ID           string               `json:"id"` // "tmdb:tv:<id>:s:<n>"
	SeriesID     string               `json:"series_id"`
	SeasonNumber int                  `json:"season_number"`
	Name         string               `json:"name"`
	Overview     string               `json:"overview,omitempty"`
	PosterURL    string               `json:"poster_url,omitempty"`
	Episodes     map[int]*EpisodeItem `json:"episodes"`
}

// EpisodeItem 单集条目（可挂载多个 FileBinding 版本）。
type EpisodeItem struct {
	ID            string        `json:"id"` // "tmdb:tv:<id>:s:<n>:e:<m>"
	SeriesID      string        `json:"series_id"`
	SeasonID      string        `json:"season_id"`
	SeasonNumber  int           `json:"season_number"`
	EpisodeNumber int           `json:"episode_number"`
	Name          string        `json:"name"`
	Overview      string        `json:"overview,omitempty"`
	AirDate       string        `json:"air_date,omitempty"`
	RuntimeSecs   float64       `json:"runtime_secs,omitempty"`
	Rating        float64       `json:"rating,omitempty"`
	StillURL      string        `json:"still_url,omitempty"`
	AddedAt       int64         `json:"added_at"`
	Versions      []FileBinding `json:"versions"`
}

// StudioInfo 出品方。
type StudioInfo struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// PersonCredit 演职人员信息。
type PersonCredit struct {
	ID       string `json:"id"`
	TMDBID   int64  `json:"tmdb_id,omitempty"`
	Name     string `json:"name"`
	Role     string `json:"role,omitempty"`
	Type     string `json:"type_"` // Actor | Director | Writer
	ImageURL string `json:"image_url,omitempty"`
}

// FileBinding 文件与媒体条目的绑定关系（SPEC §6.2）。
type FileBinding struct {
	FileID       string           `json:"file_id"`
	RootID       string           `json:"root_id"`
	RelPath      string           `json:"rel_path"`
	FileName     string           `json:"file_name"`
	SizeBytes    int64            `json:"size_bytes"`
	ModTime      int64            `json:"mod_time"`
	Fingerprint  string           `json:"fingerprint"`
	AddedAt      int64            `json:"added_at"`
	ExternalSubs []string         `json:"external_subs,omitempty"`
	ParsedHeight *int64           `json:"parsed_height,omitempty"`
	ParsedRange  *string          `json:"parsed_range,omitempty"`
	ParsedCodec  *string          `json:"parsed_codec,omitempty"`
	Probed       *ProbedMediaInfo `json:"probed,omitempty"`
}

// ProbedMediaInfo 播放期由播放器回填的真实元信息（SPEC §6.2）。
type ProbedMediaInfo struct {
	ProbedAt     int64         `json:"probed_at"`
	Fingerprint  string        `json:"fingerprint,omitempty"`
	DurationSecs float64       `json:"duration_secs"`
	VideoWidth   int64         `json:"video_width"`
	VideoHeight  int64         `json:"video_height"`
	VideoCodec   string        `json:"video_codec"`
	VideoRange   string        `json:"video_range"` // SDR / HDR10 / HDR10+ / DV / HLG
	Bitrate      int64         `json:"bitrate"`
	Container    string        `json:"container"`
	AudioTracks  []ProbedTrack `json:"audio_tracks,omitempty"`
	SubTracks    []ProbedTrack `json:"sub_tracks,omitempty"`
}

// ProbedTrack 轨道元信息（音轨或内封字幕轨）。
type ProbedTrack struct {
	Index    int    `json:"index"`
	Codec    string `json:"codec"`
	Language string `json:"language,omitempty"`
	Title    string `json:"title,omitempty"`
	Channels int    `json:"channels,omitempty"`
}

// WatchState 观看进度、已看、收藏与隐藏继续观看状态。
type WatchState struct {
	ItemID       string  `json:"item_id"`
	ResumeSecs   float64 `json:"resume_secs"`
	Played       bool    `json:"played"`
	IsFavorite   bool    `json:"is_favorite"`
	HiddenResume bool    `json:"hidden_resume,omitempty"`
	LastPlayedAt int64   `json:"last_played_at,omitempty"`
	UpdatedAt    int64   `json:"updated_at"`
}

// ID 构造辅助函数。
func MovieItemID(tmdbID int64) string  { return fmt.Sprintf("tmdb:movie:%d", tmdbID) }
func SeriesItemID(tmdbID int64) string { return fmt.Sprintf("tmdb:tv:%d", tmdbID) }
func SeasonItemID(tmdbID int64, season int) string {
	return fmt.Sprintf("tmdb:tv:%d:s:%d", tmdbID, season)
}
func EpisodeItemID(tmdbID int64, season, ep int) string {
	return fmt.Sprintf("tmdb:tv:%d:s:%d:e:%d", tmdbID, season, ep)
}
func UnmatchedItemID(fileID string) string { return "unmatched:" + fileID }

// NewMediaIndex 初始化一个空的 MediaIndex。
func NewMediaIndex(sourceID string) *MediaIndex {
	return &MediaIndex{
		SchemaVersion: IndexSchemaVersion,
		SourceID:      sourceID,
		UpdatedAt:     time.Now().Unix(),
		Movies:        map[string]*MovieItem{},
		Series:        map[string]*SeriesItem{},
		Unmatched:     map[string]*FileBinding{},
		FileMap:       map[string]string{},
		WatchStates:   map[string]*WatchState{},
		OfflineRoots:  map[string]int64{},
	}
}

func (idx *MediaIndex) ensureMaps() {
	if idx.SchemaVersion == 0 {
		idx.SchemaVersion = IndexSchemaVersion
	}
	if idx.Movies == nil {
		idx.Movies = map[string]*MovieItem{}
	}
	if idx.Series == nil {
		idx.Series = map[string]*SeriesItem{}
	}
	if idx.Unmatched == nil {
		idx.Unmatched = map[string]*FileBinding{}
	}
	if idx.FileMap == nil {
		idx.FileMap = map[string]string{}
	}
	if idx.WatchStates == nil {
		idx.WatchStates = map[string]*WatchState{}
	}
	if idx.OfflineRoots == nil {
		idx.OfflineRoots = map[string]int64{}
	}
}

// invertedSearchIndex 内存倒排索引，支撑毫秒级本地搜索。
type invertedSearchIndex struct {
	docs map[string]string // itemID -> lowercased searchable text
}

func buildInvertedIndex(idx *MediaIndex) *invertedSearchIndex {
	inv := &invertedSearchIndex{docs: map[string]string{}}
	if idx == nil {
		return inv
	}
	for id, m := range idx.Movies {
		var parts []string
		parts = append(parts, m.Title, m.OriginalTitle, strconv.Itoa(m.Year))
		parts = append(parts, m.Genres...)
		for _, p := range m.People {
			parts = append(parts, p.Name)
		}
		for _, s := range m.Studios {
			parts = append(parts, s.Name)
		}
		inv.docs[id] = strings.ToLower(strings.Join(parts, " "))
	}
	for id, s := range idx.Series {
		var parts []string
		parts = append(parts, s.Title, s.OriginalTitle, strconv.Itoa(s.Year))
		parts = append(parts, s.Genres...)
		for _, p := range s.People {
			parts = append(parts, p.Name)
		}
		for _, st := range s.Studios {
			parts = append(parts, st.Name)
		}
		inv.docs[id] = strings.ToLower(strings.Join(parts, " "))
	}
	for fileID, f := range idx.Unmatched {
		inv.docs[UnmatchedItemID(fileID)] = strings.ToLower(f.FileName + " " + f.RelPath)
	}
	return inv
}

func (inv *invertedSearchIndex) matchIDs(query string) []string {
	if inv == nil {
		return nil
	}
	tokens := strings.Fields(strings.ToLower(strings.TrimSpace(query)))
	if len(tokens) == 0 {
		return nil
	}
	var matched []string
	for id, text := range inv.docs {
		ok := true
		for _, tok := range tokens {
			if !strings.Contains(text, tok) {
				ok = false
				break
			}
		}
		if ok {
			matched = append(matched, id)
		}
	}
	return matched
}

// Store 纯应用内持久化管理器（userdata/local_media/）。
type Store struct {
	writeMu sync.Mutex // 串行化索引磁盘原子写，确保锁序恒为 writeMu -> mu
	mu      sync.RWMutex
	baseDir string // 为空时动态取 filepath.Join(paths.Root(), "local_media")

	settings *GlobalSettings
	configs  map[string]SourceScrapeConfig
	indexes  map[string]*MediaIndex
	search   map[string]*invertedSearchIndex
}

var (
	defaultStoreMu sync.Mutex
	defaultStore   *Store
)

// DefaultStore 返回全局 Store 单例。
func DefaultStore() *Store {
	defaultStoreMu.Lock()
	defer defaultStoreMu.Unlock()
	if defaultStore == nil {
		defaultStore = NewStore("")
	}
	return defaultStore
}

// NewStore 创建 Store（baseDir 为空时使用 paths.Root()/local_media）。
func NewStore(baseDir string) *Store {
	return &Store{
		baseDir: baseDir,
		configs: map[string]SourceScrapeConfig{},
		indexes: map[string]*MediaIndex{},
		search:  map[string]*invertedSearchIndex{},
	}
}

func (s *Store) rootDir() string {
	if s.baseDir != "" {
		return s.baseDir
	}
	return filepath.Join(paths.Root(), "local_media")
}

// SourceHash 将 serverID 映射为安全的磁盘目录名。
func SourceHash(sourceID string) string {
	h := sha1.Sum([]byte(strings.TrimSpace(sourceID)))
	return hex.EncodeToString(h[:])[:16]
}

func (s *Store) settingsPath() string {
	return filepath.Join(s.rootDir(), "settings.json")
}

func (s *Store) sourceConfigPath(sourceID string) string {
	return filepath.Join(s.rootDir(), SourceHash(sourceID), "config.json")
}

func (s *Store) indexPath(sourceID string) string {
	return filepath.Join(s.rootDir(), SourceHash(sourceID), "index.json")
}

// GetSettings 读取全局刮削设置。
func (s *Store) GetSettings() GlobalSettings {
	s.mu.RLock()
	if s.settings != nil {
		v := *s.settings
		s.mu.RUnlock()
		return v
	}
	s.mu.RUnlock()

	s.mu.Lock()
	defer s.mu.Unlock()
	if s.settings != nil {
		return *s.settings
	}
	def := DefaultGlobalSettings()
	p := s.settingsPath()
	b, err := os.ReadFile(p)
	if err == nil {
		var loaded GlobalSettings
		if json.Unmarshal(b, &loaded) == nil {
			def = loaded.Normalized()
		} else {
			_, _ = fsx.BackupCorruptFile(p)
		}
	}
	s.settings = &def
	return def
}

// SaveSettings 原子落盘全局刮削设置。
func (s *Store) SaveSettings(g GlobalSettings) (GlobalSettings, error) {
	norm := g.Normalized()
	b, err := json.MarshalIndent(norm, "", "  ")
	if err != nil {
		return norm, err
	}
	if err := fsx.WriteFileAtomic(s.settingsPath(), b, 0o644); err != nil {
		return norm, err
	}
	s.mu.Lock()
	s.settings = &norm
	s.mu.Unlock()
	return norm, nil
}

// GetSourceConfig 读取指定源的刮削配置。
func (s *Store) GetSourceConfig(sourceID string) SourceScrapeConfig {
	s.mu.RLock()
	if cfg, ok := s.configs[sourceID]; ok {
		s.mu.RUnlock()
		return cfg
	}
	s.mu.RUnlock()

	s.mu.Lock()
	defer s.mu.Unlock()
	if cfg, ok := s.configs[sourceID]; ok {
		return cfg
	}
	cfg := DefaultSourceScrapeConfig()
	p := s.sourceConfigPath(sourceID)
	if b, err := os.ReadFile(p); err == nil {
		var loaded SourceScrapeConfig
		if json.Unmarshal(b, &loaded) == nil {
			cfg = loaded.Normalized()
		} else {
			_, _ = fsx.BackupCorruptFile(p)
		}
	}
	s.configs[sourceID] = cfg
	return cfg
}

// SaveSourceConfig 原子落盘指定源的刮削配置。
func (s *Store) SaveSourceConfig(sourceID string, cfg SourceScrapeConfig) (SourceScrapeConfig, error) {
	norm := cfg.Normalized()
	b, err := json.MarshalIndent(norm, "", "  ")
	if err != nil {
		return norm, err
	}
	if err := fsx.WriteFileAtomic(s.sourceConfigPath(sourceID), b, 0o644); err != nil {
		return norm, err
	}
	s.mu.Lock()
	s.configs[sourceID] = norm
	s.mu.Unlock()
	return norm, nil
}

// LoadIndex 读取指定源的媒体库索引；若 JSON 损坏则自动备份为 .bad.<ts> 并返回全新空索引。
func (s *Store) LoadIndex(sourceID string) *MediaIndex {
	s.mu.RLock()
	if idx, ok := s.indexes[sourceID]; ok {
		s.mu.RUnlock()
		return idx
	}
	s.mu.RUnlock()

	s.mu.Lock()
	defer s.mu.Unlock()
	if idx, ok := s.indexes[sourceID]; ok {
		return idx
	}
	p := s.indexPath(sourceID)
	var idx *MediaIndex
	if b, err := os.ReadFile(p); err == nil {
		var loaded MediaIndex
		if json.Unmarshal(b, &loaded) == nil {
			loaded.ensureMaps()
			if loaded.SourceID == "" {
				loaded.SourceID = sourceID
			}
			idx = &loaded
		} else {
			_, _ = fsx.BackupCorruptFile(p)
		}
	}
	if idx == nil {
		idx = NewMediaIndex(sourceID)
	}
	s.indexes[sourceID] = idx
	s.search[sourceID] = buildInvertedIndex(idx)
	return idx
}

// WithReadIndex 在读锁保护下访问指定源的内存索引，防止与实时刮削并发读写 map。
func (s *Store) WithReadIndex(sourceID string, fn func(idx *MediaIndex)) {
	_ = s.LoadIndex(sourceID)
	s.mu.RLock()
	idx := s.indexes[sourceID]
	if idx == nil {
		idx = NewMediaIndex(sourceID)
	}
	fn(idx)
	s.mu.RUnlock()
}

// MutateIndex 在写锁保护下修改指定源的内存索引（不立即落盘，配合 SaveIndex 批量刷盘）。
func (s *Store) MutateIndex(sourceID string, fn func(idx *MediaIndex)) {
	_ = s.LoadIndex(sourceID)
	s.mu.Lock()
	idx := s.indexes[sourceID]
	if idx == nil {
		idx = NewMediaIndex(sourceID)
		s.indexes[sourceID] = idx
	}
	fn(idx)
	s.mu.Unlock()
}

// SaveIndex 原子写入指定源的媒体库索引并刷新内存倒排搜索索引（并发安全、无乱序覆盖）。
func (s *Store) SaveIndex(sourceID string, idx *MediaIndex) error {
	if idx == nil {
		return fmt.Errorf("localmedia: nil index")
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()

	s.mu.Lock()
	idx.ensureMaps()
	idx.SourceID = sourceID
	idx.UpdatedAt = time.Now().Unix()
	b, err := json.Marshal(idx)
	if err != nil {
		s.mu.Unlock()
		return err
	}
	s.indexes[sourceID] = idx
	s.search[sourceID] = buildInvertedIndex(idx)
	p := s.indexPath(sourceID)
	s.mu.Unlock()

	return fsx.WriteFileAtomic(p, b, 0o644)
}

// UpdateIndex 串行化读取-修改-原子落盘指定源的索引。
func (s *Store) UpdateIndex(sourceID string, fn func(idx *MediaIndex) (changed bool, err error)) error {
	_ = s.LoadIndex(sourceID)
	s.writeMu.Lock()
	defer s.writeMu.Unlock()

	s.mu.Lock()
	idx := s.indexes[sourceID]
	if idx == nil {
		idx = NewMediaIndex(sourceID)
		s.indexes[sourceID] = idx
	}
	changed, err := fn(idx)
	if err != nil {
		s.mu.Unlock()
		return err
	}
	if !changed {
		s.mu.Unlock()
		return nil
	}
	idx.UpdatedAt = time.Now().Unix()
	b, mErr := json.Marshal(idx)
	if mErr != nil {
		s.mu.Unlock()
		return mErr
	}
	s.search[sourceID] = buildInvertedIndex(idx)
	p := s.indexPath(sourceID)
	s.mu.Unlock()

	return fsx.WriteFileAtomic(p, b, 0o644)
}

// SearchIDs 使用内存倒排索引按关键字检索匹配条目 ID。
func (s *Store) SearchIDs(sourceID, query string) []string {
	_ = s.LoadIndex(sourceID)
	s.mu.RLock()
	inv := s.search[sourceID]
	s.mu.RUnlock()
	return inv.matchIDs(query)
}

// ComputeFingerprint 计算文件增量指纹：sha1(rel_path + "|" + size + "|" + mod_time + "|" + etag)。
func ComputeFingerprint(relPath string, size, modTime int64, etag string) string {
	raw := fmt.Sprintf("%s|%d|%d|%s", relPath, size, modTime, etag)
	h := sha1.Sum([]byte(raw))
	return hex.EncodeToString(h[:])
}

func itoa64(v int64) string { return strconv.FormatInt(v, 10) }
