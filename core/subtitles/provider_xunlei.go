package subtitles

import (
	"context"
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
)

const (
	defaultXunleiSearchBase = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle"
	defaultXunleiCIDBase    = "http://sub.xmp.sandai.net:8000/subxl"
	defaultXunleiAllowed    = "subtitle.v.geilijiasu.com"
	xunleiMinFileSize       = 60 * 1024
	xunleiChunkSize         = 0x5000
)

type xunleiOracleResp struct {
	Code int `json:"code"`
	Data []struct {
		CID       string   `json:"cid"`
		URL       string   `json:"url"`
		Ext       string   `json:"ext"`
		Name      string   `json:"name"`
		Duration  int64    `json:"duration"`
		Languages []string `json:"languages"`
	} `json:"data"`
}

type xunleiCIDResp struct {
	Sublist []struct {
		SCID     string `json:"scid"`
		SName    string `json:"sname"`
		Language string `json:"language"`
		SURL     string `json:"surl"`
		Rate     string `json:"rate"`
	} `json:"sublist"`
}

// ComputeXunleiCID 计算本地视频文件的迅雷 CID（头/中/尾各 0x5000 字节的大写 SHA1）。
// 仅限本地文件且体积 >= 60 KiB；严禁对网盘或 Emby 远程流调用。
func ComputeXunleiCID(localPath string) (string, error) {
	if strings.TrimSpace(localPath) == "" {
		return "", errors.New("空本地路径")
	}
	f, err := os.Open(localPath)
	if err != nil {
		return "", err
	}
	defer f.Close()

	info, err := f.Stat()
	if err != nil {
		return "", err
	}
	size := info.Size()
	if size < xunleiMinFileSize {
		return "", fmt.Errorf("文件过小（%d < %d）", size, xunleiMinFileSize)
	}

	h := sha1.New()
	buf := make([]byte, xunleiChunkSize)
	offsets := []int64{0, size / 3, size - xunleiChunkSize}
	for _, off := range offsets {
		if _, err := f.ReadAt(buf, off); err != nil && !errors.Is(err, io.EOF) {
			return "", err
		}
		_, _ = h.Write(buf)
	}
	return strings.ToUpper(hex.EncodeToString(h.Sum(nil))), nil
}

func (s *Service) isAllowedXunleiURL(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil {
		return false
	}
	allowedHost := s.xunleiAllowedHost
	if allowedHost == "" {
		allowedHost = defaultXunleiAllowed
	}
	if u.User != nil {
		return false
	}
	if allowedHost == defaultXunleiAllowed {
		return u.Scheme == "https" && strings.EqualFold(u.Hostname(), allowedHost) && u.Port() == ""
	}
	return (u.Scheme == "https" || u.Scheme == "http") && strings.EqualFold(u.Hostname(), allowedHost)
}

func (s *Service) searchXunlei(ctx context.Context, req SearchRequest, query string) ([]SubtitleHit, error) {
	q := strings.TrimSpace(query)
	if q == "" || len(q) >= 512 || strings.Contains(q, "://") {
		return nil, errors.New("请填写有效片名")
	}

	var hits []SubtitleHit
	seen := make(map[string]bool)

	// 1. 若为本地视频且 >= 60 KiB，优先附带 CID 精准哈希查询。
	if strings.TrimSpace(req.LocalPath) != "" && !strings.Contains(req.LocalPath, "://") {
		if cid, err := ComputeXunleiCID(req.LocalPath); err == nil && cid != "" {
			if cidHits, err := s.searchXunleiByCID(ctx, cid); err == nil {
				for _, h := range cidHits {
					if !seen[h.rawURL] {
						seen[h.rawURL] = true
						hits = append(hits, h)
					}
				}
			}
		}
	}

	// 2. 按片名搜索（全场景可用）。
	base := s.xunleiSearchBase
	if base == "" {
		base = defaultXunleiSearchBase
	}
	u, err := url.Parse(base)
	if err != nil {
		return nil, err
	}
	params := u.Query()
	params.Set("name", q)
	u.RawQuery = params.Encode()

	body, status, err := s.httpGetBytes(ctx, s.apiClient, u.String(), nil, 2*1024*1024)
	if err != nil {
		if len(hits) > 0 {
			return hits, nil
		}
		return nil, err
	}
	if status == http.StatusTooManyRequests {
		return hits, errors.New("迅雷字幕源限流，请稍后重试")
	}
	if status < 200 || status >= 300 {
		if len(hits) > 0 {
			return hits, nil
		}
		return nil, fmt.Errorf("迅雷字幕源请求失败 (HTTP %d)", status)
	}

	var parsed xunleiOracleResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		if len(hits) > 0 {
			return hits, nil
		}
		return nil, fmt.Errorf("迅雷字幕响应解析失败: %w", err)
	}

	for _, item := range parsed.Data {
		name := strings.TrimSpace(item.Name)
		ext := strings.ToLower(strings.TrimSpace(item.Ext))
		dlURL := strings.TrimSpace(item.URL)
		if name == "" || !IsSubtitleExt(ext) || !s.isAllowedXunleiURL(dlURL) {
			continue
		}
		if seen[dlURL] {
			continue
		}
		seen[dlURL] = true
		lang := strings.Join(item.Languages, "&")
		hits = append(hits, SubtitleHit{
			Source:     SourceXunlei,
			Title:      name,
			Lang:       lang,
			Ext:        ext,
			Action:     ActionDownload,
			DurationMs: item.Duration,
			rawURL:     dlURL,
		})
	}
	return hits, nil
}

func (s *Service) searchXunleiByCID(ctx context.Context, cid string) ([]SubtitleHit, error) {
	base := s.xunleiCIDBase
	if base == "" {
		base = defaultXunleiCIDBase
	}
	endpoint := strings.TrimRight(base, "/") + "/" + url.PathEscape(cid) + ".json"
	body, status, err := s.httpGetBytes(ctx, s.apiClient, endpoint, nil, 1024*1024)
	if err != nil || status < 200 || status >= 300 {
		return nil, err
	}
	var parsed xunleiCIDResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, err
	}
	var out []SubtitleHit
	for _, item := range parsed.Sublist {
		dlURL := strings.TrimSpace(item.SURL)
		name := strings.TrimSpace(item.SName)
		if dlURL == "" || name == "" {
			continue
		}
		ext := DetectSubtitleExt(name, nil)
		if !IsSubtitleExt(ext) {
			ext = "srt"
		}
		out = append(out, SubtitleHit{
			Source:     SourceXunlei,
			Title:      name,
			Lang:       strings.TrimSpace(item.Language),
			Ext:        ext,
			Action:     ActionDownload,
			ExactMatch: true,
			rawURL:     dlURL,
		})
	}
	return out, nil
}
