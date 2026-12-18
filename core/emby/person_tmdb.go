package emby

import (
	"context"
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"linplayer/core/httpx"
	"linplayer/core/paths"
	"linplayer/core/secrets"
)

// TMDB 人物元数据补齐：Emby 未刮削生平或 UHD 仅返回基础人物卡时，
// 用 TMDB /person/{id}（无 ID 时退回 /search/person 按姓名匹配）补齐生平、生卒、出生地、职业与头像。
var (
	tmdbPersonBase    = "https://api.themoviedb.org/3"
	tmdbPersonImgBase = "https://image.tmdb.org/t/p/w342"

	tmdbPersonMemMu sync.RWMutex
	tmdbPersonMem   = map[string]tmdbPersonCacheEntry{}
)

const tmdbPersonCacheTTL = 24 * time.Hour

type tmdbPersonData struct {
	ID         int64  `json:"id,omitempty"`
	Name       string `json:"name,omitempty"`
	Biography  string `json:"biography,omitempty"`
	Birthday   string `json:"birthday,omitempty"`
	Deathday   string `json:"deathday,omitempty"`
	BirthPlace string `json:"birth_place,omitempty"`
	KnownFor   string `json:"known_for,omitempty"`
	ImageURL   string `json:"image_url,omitempty"`
}

type tmdbPersonCacheEntry struct {
	At   int64          `json:"at"`
	Data tmdbPersonData `json:"data"`
}

func init() {
	if v := os.Getenv("LP_RANKING_BASE_TMDB"); v != "" {
		tmdbPersonBase = strings.TrimRight(v, "/")
	}
	if v := os.Getenv("LP_RANKING_BASE_TMDBIMG"); v != "" {
		tmdbPersonImgBase = strings.TrimRight(v, "/")
	}
}

// EnrichPersonFromTMDB 用 TMDB 人物信息补齐 PersonDetail 的空缺字段（不覆盖服务端已有值）。
// 任何网络/凭据错误都静默忽略，绝不拖垮主流程。
func EnrichPersonFromTMDB(ctx context.Context, pd *PersonDetail, tmdbID string) {
	if pd == nil {
		return
	}
	tmdbID = strings.TrimSpace(tmdbID)
	if pd.TMDBID == "" && tmdbID != "" {
		pd.TMDBID = tmdbID
	}
	// 已有完整生平、头像与基础信息时不再额外发请求
	needBio := strings.TrimSpace(pd.Overview) == ""
	needImg := !pd.HasPrimary && strings.TrimSpace(pd.ImageURL) == ""
	needMeta := pd.Birthday == nil || pd.BirthPlace == nil || strings.TrimSpace(pd.KnownFor) == ""
	if !needBio && !needImg && !needMeta {
		return
	}

	key := secrets.TMDBKey()
	if key == "" {
		return
	}
	enrichPersonWithKey(ctx, pd, tmdbID, key)
}

func enrichPersonWithKey(ctx context.Context, pd *PersonDetail, tmdbID, key string) {
	if key == "" || pd == nil {
		return
	}
	tctx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()

	var data *tmdbPersonData
	if tmdbID != "" {
		data = fetchTMDBPersonByID(tctx, tmdbID, key)
	}
	if data == nil && strings.TrimSpace(pd.Name) != "" {
		data = fetchTMDBPersonByName(tctx, strings.TrimSpace(pd.Name), key)
	}
	if data == nil {
		return
	}
	if pd.TMDBID == "" && data.ID > 0 {
		pd.TMDBID = fmt.Sprintf("%d", data.ID)
	}
	if strings.TrimSpace(pd.Overview) == "" && data.Biography != "" {
		pd.Overview = data.Biography
	}
	if pd.Birthday == nil && data.Birthday != "" {
		v := data.Birthday
		pd.Birthday = &v
	}
	if pd.DeathDay == nil && data.Deathday != "" {
		v := data.Deathday
		pd.DeathDay = &v
	}
	if pd.BirthPlace == nil && data.BirthPlace != "" {
		v := data.BirthPlace
		pd.BirthPlace = &v
	}
	if strings.TrimSpace(pd.KnownFor) == "" && data.KnownFor != "" {
		pd.KnownFor = data.KnownFor
	}
	if !pd.HasPrimary && strings.TrimSpace(pd.ImageURL) == "" && data.ImageURL != "" {
		pd.ImageURL = data.ImageURL
		pd.HasPrimary = true
	}
}

func tmdbRequestHeaders(u, key string) (string, map[string][]string) {
	hdr := map[string][]string{}
	if strings.Contains(key, ".") {
		hdr["Authorization"] = []string{"Bearer " + key}
	} else {
		sep := "?"
		if strings.Contains(u, "?") {
			sep = "&"
		}
		u += sep + "api_key=" + url.QueryEscape(key)
	}
	return u, hdr
}

func fetchTMDBPersonByID(ctx context.Context, tmdbID, key string) *tmdbPersonData {
	cacheKey := "id:" + tmdbID
	if cached, ok := tmdbPersonCacheGet(cacheKey); ok {
		return &cached
	}
	u := fmt.Sprintf("%s/person/%s?language=zh-CN&append_to_response=translations",
		tmdbPersonBase, url.PathEscape(tmdbID))
	u, hdr := tmdbRequestHeaders(u, key)
	body, status, err := httpx.GetJSON(ctx, httpx.Client(), u, hdr)
	if err != nil || status < 200 || status >= 300 {
		return nil
	}
	var resp struct {
		ID                 int64  `json:"id"`
		Name               string `json:"name"`
		Biography          string `json:"biography"`
		Birthday           string `json:"birthday"`
		Deathday           string `json:"deathday"`
		PlaceOfBirth       string `json:"place_of_birth"`
		KnownForDepartment string `json:"known_for_department"`
		ProfilePath        string `json:"profile_path"`
		Translations       *struct {
			Translations []struct {
				ISO639  string `json:"iso_639_1"`
				ISO3166 string `json:"iso_3166_1"`
				Data    struct {
					Biography string `json:"biography"`
				} `json:"data"`
			} `json:"translations"`
		} `json:"translations"`
	}
	if err := json.Unmarshal(body, &resp); err != nil || resp.ID == 0 {
		return nil
	}
	bio := strings.TrimSpace(resp.Biography)
	if bio == "" && resp.Translations != nil {
		// 优先繁体中文，其次英文，最后任意非空译文
		var zhTW, en, anyBio string
		for _, tr := range resp.Translations.Translations {
			b := strings.TrimSpace(tr.Data.Biography)
			if b == "" {
				continue
			}
			if anyBio == "" {
				anyBio = b
			}
			if tr.ISO639 == "zh" {
				if tr.ISO3166 == "CN" {
					bio = b
					break
				}
				if zhTW == "" {
					zhTW = b
				}
			} else if tr.ISO639 == "en" && en == "" {
				en = b
			}
		}
		if bio == "" {
			if zhTW != "" {
				bio = zhTW
			} else if en != "" {
				bio = en
			} else {
				bio = anyBio
			}
		}
	}
	img := ""
	if p := strings.TrimSpace(resp.ProfilePath); p != "" {
		img = tmdbPersonImgBase + p
	}
	out := tmdbPersonData{
		ID:         resp.ID,
		Name:       strings.TrimSpace(resp.Name),
		Biography:  bio,
		Birthday:   strings.TrimSpace(resp.Birthday),
		Deathday:   strings.TrimSpace(resp.Deathday),
		BirthPlace: strings.TrimSpace(resp.PlaceOfBirth),
		KnownFor:   localizeDepartment(resp.KnownForDepartment),
		ImageURL:   img,
	}
	tmdbPersonCachePut(cacheKey, out)
	return &out
}

func fetchTMDBPersonByName(ctx context.Context, name, key string) *tmdbPersonData {
	cacheKey := "name:" + strings.ToLower(name)
	if cached, ok := tmdbPersonCacheGet(cacheKey); ok {
		return &cached
	}
	u := fmt.Sprintf("%s/search/person?language=zh-CN&query=%s&page=1",
		tmdbPersonBase, url.QueryEscape(name))
	u, hdr := tmdbRequestHeaders(u, key)
	body, status, err := httpx.GetJSON(ctx, httpx.Client(), u, hdr)
	if err != nil || status < 200 || status >= 300 {
		return nil
	}
	var resp struct {
		Results []struct {
			ID          int64  `json:"id"`
			Name        string `json:"name"`
			ProfilePath string `json:"profile_path"`
		} `json:"results"`
	}
	if err := json.Unmarshal(body, &resp); err != nil || len(resp.Results) == 0 {
		return nil
	}
	picked := resp.Results[0]
	for _, r := range resp.Results {
		if strings.EqualFold(strings.TrimSpace(r.Name), name) {
			picked = r
			break
		}
	}
	if picked.ID == 0 {
		return nil
	}
	full := fetchTMDBPersonByID(ctx, fmt.Sprintf("%d", picked.ID), key)
	if full != nil {
		tmdbPersonCachePut(cacheKey, *full)
		return full
	}
	if p := strings.TrimSpace(picked.ProfilePath); p != "" {
		out := tmdbPersonData{
			ID:       picked.ID,
			Name:     strings.TrimSpace(picked.Name),
			ImageURL: tmdbPersonImgBase + p,
		}
		tmdbPersonCachePut(cacheKey, out)
		return &out
	}
	return nil
}

func localizeDepartment(dep string) string {
	switch strings.ToLower(strings.TrimSpace(dep)) {
	case "acting":
		return "演员"
	case "directing":
		return "导演"
	case "writing":
		return "编剧"
	case "production":
		return "制片"
	case "sound":
		return "音效"
	case "camera":
		return "摄影"
	case "editing":
		return "剪辑"
	case "art":
		return "美术"
	case "costume & make-up":
		return "服化道"
	case "visual effects":
		return "视觉特效"
	case "crew":
		return "幕后"
	case "creator":
		return "主创"
	default:
		return strings.TrimSpace(dep)
	}
}

func tmdbPersonCachePath(key string) string {
	sum := sha1.Sum([]byte(key))
	return filepath.Join(paths.CacheDir(), "tmdb_person", hex.EncodeToString(sum[:])+".json")
}

func tmdbPersonCacheGet(key string) (tmdbPersonData, bool) {
	tmdbPersonMemMu.RLock()
	e, ok := tmdbPersonMem[key]
	tmdbPersonMemMu.RUnlock()
	if ok && time.Since(time.Unix(e.At, 0)) <= tmdbPersonCacheTTL {
		return e.Data, true
	}
	raw, err := os.ReadFile(tmdbPersonCachePath(key))
	if err != nil {
		return tmdbPersonData{}, false
	}
	var disk tmdbPersonCacheEntry
	if json.Unmarshal(raw, &disk) != nil || time.Since(time.Unix(disk.At, 0)) > tmdbPersonCacheTTL {
		return tmdbPersonData{}, false
	}
	tmdbPersonMemMu.Lock()
	tmdbPersonMem[key] = disk
	tmdbPersonMemMu.Unlock()
	return disk.Data, true
}

func tmdbPersonCachePut(key string, data tmdbPersonData) {
	entry := tmdbPersonCacheEntry{At: time.Now().Unix(), Data: data}
	tmdbPersonMemMu.Lock()
	tmdbPersonMem[key] = entry
	tmdbPersonMemMu.Unlock()
	p := tmdbPersonCachePath(key)
	if os.MkdirAll(filepath.Dir(p), 0o755) != nil {
		return
	}
	if b, err := json.Marshal(entry); err == nil {
		_ = os.WriteFile(p, b, 0o644)
	}
}
