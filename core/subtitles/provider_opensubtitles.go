package subtitles

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

const (
	defaultOpenSubtitlesBase = "https://api.opensubtitles.com/api/v1"
	openSubtitlesUA          = "LinPlayer v1.0"
)

type osSearchResp struct {
	Data []struct {
		ID         string `json:"id"`
		Attributes struct {
			Language      string `json:"language"`
			DownloadCount int    `json:"download_count"`
			Release       string `json:"release"`
			Uploader      struct {
				Name string `json:"name"`
			} `json:"uploader"`
			Files []struct {
				FileID   int64  `json:"file_id"`
				FileName string `json:"file_name"`
			} `json:"files"`
		} `json:"attributes"`
	} `json:"data"`
}

type osLoginResp struct {
	Token  string `json:"token"`
	Status int    `json:"status"`
}

type osDownloadResp struct {
	Link      string `json:"link"`
	FileName  string `json:"file_name"`
	Remaining int    `json:"remaining"`
	Message   string `json:"message"`
}

func (s *Service) openSubtitlesHeaders(cfg Config, withAuth bool) http.Header {
	hdr := make(http.Header)
	hdr.Set("Api-Key", strings.TrimSpace(cfg.OpenSubtitlesAPIKey))
	hdr.Set("User-Agent", openSubtitlesUA)
	hdr.Set("Accept", "application/json")
	if withAuth {
		s.mu.RLock()
		jwt := s.osJWT
		exp := s.osJWTExp
		s.mu.RUnlock()
		if jwt != "" && time.Now().Before(exp) {
			hdr.Set("Authorization", "Bearer "+jwt)
		}
	}
	return hdr
}

func (s *Service) ensureOpenSubtitlesLogin(ctx context.Context, cfg Config) {
	user := strings.TrimSpace(cfg.OpenSubtitlesUser)
	pass := strings.TrimSpace(cfg.OpenSubtitlesPass)
	if user == "" || pass == "" || strings.TrimSpace(cfg.OpenSubtitlesAPIKey) == "" {
		return
	}
	s.mu.RLock()
	valid := s.osJWT != "" && time.Now().Before(s.osJWTExp) && s.osJWTUser == user
	s.mu.RUnlock()
	if valid {
		return
	}

	base := s.openSubtitlesBase
	if base == "" {
		base = defaultOpenSubtitlesBase
	}
	payload, _ := json.Marshal(map[string]string{
		"username": user,
		"password": pass,
	})
	hdr := s.openSubtitlesHeaders(cfg, false)
	hdr.Set("Content-Type", "application/json")
	body, status, _, err := s.httpPostBytes(ctx, s.apiClient, strings.TrimRight(base, "/")+"/login", bytes.NewReader(payload), hdr, 512*1024)
	if err != nil || status < 200 || status >= 300 {
		return
	}
	var resp osLoginResp
	if json.Unmarshal(body, &resp) == nil && resp.Token != "" {
		s.mu.Lock()
		s.osJWT = resp.Token
		s.osJWTUser = user
		s.osJWTExp = time.Now().Add(12 * time.Hour)
		s.mu.Unlock()
	}
}

func (s *Service) searchOpenSubtitles(ctx context.Context, cfg Config, req SearchRequest, query string) ([]SubtitleHit, error) {
	if strings.TrimSpace(cfg.OpenSubtitlesAPIKey) == "" {
		return nil, errors.New("请先在设置中配置 OpenSubtitles Api-Key")
	}
	base := s.openSubtitlesBase
	if base == "" {
		base = defaultOpenSubtitlesBase
	}
	u, err := url.Parse(strings.TrimRight(base, "/") + "/subtitles")
	if err != nil {
		return nil, err
	}
	params := u.Query()
	hasID := false
	if tmdb := strings.TrimSpace(req.TMDBID); tmdb != "" {
		params.Set("tmdb_id", tmdb)
		hasID = true
	} else if imdb := strings.TrimSpace(req.IMDBID); imdb != "" {
		params.Set("imdb_id", strings.TrimPrefix(strings.ToLower(imdb), "tt"))
		hasID = true
	}
	if !hasID {
		q := strings.TrimSpace(query)
		if q == "" {
			return nil, errors.New("请填写有效片名")
		}
		params.Set("query", q)
	}
	if !req.IsMovie && req.Season > 0 {
		params.Set("season_number", strconv.Itoa(req.Season))
	}
	if !req.IsMovie && req.Episode > 0 {
		params.Set("episode_number", strconv.Itoa(req.Episode))
	}
	params.Set("languages", "zh-cn,zh-tw,en,ja")
	u.RawQuery = params.Encode()

	body, status, err := s.httpGetBytes(ctx, s.apiClient, u.String(), s.openSubtitlesHeaders(cfg, false), 2*1024*1024)
	if err != nil {
		return nil, err
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return nil, errors.New("OpenSubtitles Api-Key 无效或无权限")
	}
	if status == http.StatusTooManyRequests {
		return nil, errors.New("OpenSubtitles 请求限流，请稍后重试")
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("OpenSubtitles 搜索失败 (HTTP %d)", status)
	}

	var parsed osSearchResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, fmt.Errorf("OpenSubtitles 响应解析失败: %w", err)
	}

	hits := make([]SubtitleHit, 0, len(parsed.Data))
	for _, item := range parsed.Data {
		if len(item.Attributes.Files) == 0 {
			continue
		}
		f := item.Attributes.Files[0]
		if f.FileID <= 0 {
			continue
		}
		title := strings.TrimSpace(item.Attributes.Release)
		if title == "" {
			title = strings.TrimSpace(f.FileName)
		}
		if title == "" {
			continue
		}
		ext := DetectSubtitleExt(f.FileName, nil)
		if !IsSubtitleExt(ext) {
			ext = "srt"
		}
		hits = append(hits, SubtitleHit{
			Source:    SourceOpenSubtitles,
			Title:     title,
			Lang:      strings.TrimSpace(item.Attributes.Language),
			Ext:       ext,
			Action:    ActionDownload,
			Downloads: item.Attributes.DownloadCount,
			Group:     strings.TrimSpace(item.Attributes.Uploader.Name),
			fileID:    f.FileID,
		})
	}
	return hits, nil
}

func (s *Service) resolveOpenSubtitlesDownload(ctx context.Context, cfg Config, hit SubtitleHit) (string, string, error) {
	if strings.TrimSpace(cfg.OpenSubtitlesAPIKey) == "" {
		return "", "", errors.New("请先在设置中配置 OpenSubtitles Api-Key")
	}
	if hit.fileID <= 0 {
		return "", "", errors.New("缺少 OpenSubtitles file_id")
	}
	s.ensureOpenSubtitlesLogin(ctx, cfg)

	base := s.openSubtitlesBase
	if base == "" {
		base = defaultOpenSubtitlesBase
	}
	payload, _ := json.Marshal(map[string]any{"file_id": hit.fileID})
	hdr := s.openSubtitlesHeaders(cfg, true)
	hdr.Set("Content-Type", "application/json")

	body, status, respHdr, err := s.httpPostBytes(ctx, s.apiClient, strings.TrimRight(base, "/")+"/download", bytes.NewReader(payload), hdr, 512*1024)
	if err != nil {
		return "", "", err
	}
	if status == http.StatusTooManyRequests || status == http.StatusNotAcceptable {
		return "", "", errors.New("OpenSubtitles 今日下载配额已用尽或触发限流")
	}
	if status < 200 || status >= 300 {
		return "", "", fmt.Errorf("OpenSubtitles 获取下载链接失败 (HTTP %d)", status)
	}

	var parsed osDownloadResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return "", "", fmt.Errorf("OpenSubtitles 下载响应解析失败: %w", err)
	}
	if strings.TrimSpace(parsed.Link) == "" {
		return "", "", errors.New("OpenSubtitles 未返回有效下载链接")
	}

	var note string
	remSec := respHdr.Get("X-Ratelimit-Remaining-Second")
	if parsed.Remaining >= 0 {
		note = fmt.Sprintf("OpenSubtitles 今日剩余配额 %d 次", parsed.Remaining)
		if remSec != "" {
			note += fmt.Sprintf("（秒级剩余 %s）", remSec)
		}
	}
	return strings.TrimSpace(parsed.Link), note, nil
}
