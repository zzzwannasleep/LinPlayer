package emby

import (
	"context"
	"sync"

	"linplayer/core/config"
)

// Backend 允许非 Emby 的原生流媒体后端（例如 UHD）复用全套 Emby 媒体浏览、详情、播放与下载链路。
// 通过 RegisterBackend 按 source_kind 注册，避免 core/emby 反向依赖具体后端包。
type Backend interface {
	Views(ctx context.Context, s *Session) ([]Item, error)
	Latest(ctx context.Context, s *Session, parentID string, limit int) ([]Item, error)
	Resume(ctx context.Context, s *Session, limit int) ([]Item, error)
	NextUp(ctx context.Context, s *Session, limit int) ([]Item, error)
	Favorites(ctx context.Context, s *Session) ([]Item, error)
	Collections(ctx context.Context, s *Session) ([]Item, error)
	Collection(ctx context.Context, s *Session, boxsetID string) (*CollectionItems, error)
	Items(ctx context.Context, s *Session, parentID string, q *ItemQuery) (*Page, error)
	RandomPicks(ctx context.Context, s *Session, limit int) ([]Item, error)
	FiltersOf(ctx context.Context, s *Session, parentID string) (*Filters, error)
	CountsOf(ctx context.Context, s *Session) (*Counts, error)

	Detail(ctx context.Context, s *Session, itemID string, withChildren bool) (*ItemDetail, error)
	Seasons(ctx context.Context, s *Session, seriesID string) ([]SeasonInfo, error)
	SeasonEpisodes(ctx context.Context, s *Session, parentID string, start, limit int) (*Page, error)
	MediaVersions(ctx context.Context, s *Session, itemID, versionRegex string) ([]MediaVersion, error)
	SeriesProviders(ctx context.Context, s *Session, itemID string) map[string]string
	ItemForHistory(ctx context.Context, s *Session, itemID string) (*Item, error)

	Search(ctx context.Context, s *Session, query string, types []string, limit int, parentID string) ([]Item, error)
	Similar(ctx context.Context, s *Session, itemID string, limit int) ([]Item, error)
	Person(ctx context.Context, s *Session, personID string) (*PersonDetail, error)
	PersonItems(ctx context.Context, s *Session, personID string, limit int) ([]Item, error)

	SetFavorite(ctx context.Context, s *Session, itemID string, fav bool) error
	SetPlayed(ctx context.Context, s *Session, itemID string, played bool) error
	HideResume(ctx context.Context, s *Session, itemID, seriesID string, hide bool) error
	Permissions(ctx context.Context, s *Session) (map[string]any, error)

	Relogin(ctx context.Context, acc *config.Account, username, password string) (string, error)
	Logout(ctx context.Context, s *Session) error

	ResolveStream(ctx context.Context, s *Session, itemID, mediaSourceID, versionRegex string) (*PlaybackTarget, error)
	ReportStart(ctx context.Context, s *Session, target *PlaybackTarget, posSecs float64) error
	ReportProgress(ctx context.Context, s *Session, target *PlaybackTarget, posSecs float64, paused bool) error
	ReportStopped(ctx context.Context, s *Session, target *PlaybackTarget, posSecs float64, finished bool) error
	ResolveDownloadURL(ctx context.Context, acc *config.Account, itemID, assetID string) (dlURL, container string, err error)
}

var (
	backendMu sync.RWMutex
	backends  = map[string]Backend{}
)

// RegisterBackend 按 source_kind（如 "uhd"）注册原生流媒体适配后端。
func RegisterBackend(kind string, b Backend) {
	backendMu.Lock()
	defer backendMu.Unlock()
	backends[kind] = b
}

// BackendOf 返回指定 source_kind 的后端；"emby" 或未注册时返回 nil。
func BackendOf(kind string) Backend {
	if kind == "" || kind == "emby" {
		return nil
	}
	backendMu.RLock()
	defer backendMu.RUnlock()
	return backends[kind]
}

// BackendForSession 根据 Session 对应的账号判断其所属后端。
func BackendForSession(s *Session) Backend {
	if s == nil {
		return nil
	}
	if s.SourceKind != "" && s.SourceKind != "emby" {
		return BackendOf(s.SourceKind)
	}
	if acc := config.Current().Resolve(s.Server); acc != nil {
		return BackendOf(acc.SourceKind())
	}
	return nil
}
