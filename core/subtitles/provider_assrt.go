package subtitles

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"
)

const defaultAssrtBase = "https://api.assrt.net/v1"

type assrtSearchResp struct {
	Status int    `json:"status"`
	Errmsg string `json:"errmsg"`
	Sub    struct {
		Subs []assrtSubItem `json:"subs"`
	} `json:"sub"`
}

type assrtSubItem struct {
	ID          int    `json:"id"`
	NativeName  string `json:"native_name"`
	VideoName   string `json:"videoname"`
	ReleaseSite string `json:"release_site"`
	Subtype     string `json:"subtype"`
	VoteScore   int    `json:"vote_score"`
	UploadTime  string `json:"upload_time"`
	Lang        struct {
		Desc string `json:"desc"`
	} `json:"lang"`
	URL      string `json:"url"`
	Filename string `json:"filename"`
	Filelist []struct {
		F   string `json:"f"`
		URL string `json:"url"`
		S   string `json:"s"`
	} `json:"filelist"`
}

func (s *Service) assrtToken(cfg Config) string {
	if t := strings.TrimSpace(cfg.AssrtToken); t != "" {
		return t
	}
	return DefaultAssrtToken
}

func (s *Service) searchAssrt(ctx context.Context, cfg Config, query string) ([]SubtitleHit, error) {
	q := strings.TrimSpace(query)
	if q == "" {
		return nil, errors.New("请填写有效片名")
	}
	base := s.assrtBase
	if base == "" {
		base = defaultAssrtBase
	}
	u, err := url.Parse(strings.TrimRight(base, "/") + "/sub/search")
	if err != nil {
		return nil, err
	}
	params := u.Query()
	params.Set("token", s.assrtToken(cfg))
	params.Set("q", q)
	params.Set("cnt", "15")
	params.Set("pos", "0")
	u.RawQuery = params.Encode()

	body, status, err := s.httpGetBytes(ctx, s.apiClient, u.String(), nil, 2*1024*1024)
	if err != nil {
		return nil, err
	}
	if status == http.StatusTooManyRequests {
		return nil, errors.New("伪射手 (Assrt) 请求限流，建议在设置中配置个人 Token")
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("伪射手请求失败 (HTTP %d)", status)
	}

	var parsed assrtSearchResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, fmt.Errorf("伪射手响应解析失败: %w", err)
	}
	if parsed.Status != 0 && parsed.Status != 200 {
		msg := strings.TrimSpace(parsed.Errmsg)
		if msg == "" {
			msg = fmt.Sprintf("伪射手返回错误码 %d", parsed.Status)
		}
		return nil, errors.New(msg)
	}

	hits := make([]SubtitleHit, 0, len(parsed.Sub.Subs))
	for _, item := range parsed.Sub.Subs {
		if item.ID <= 0 {
			continue
		}
		title := strings.TrimSpace(item.NativeName)
		if title == "" {
			title = strings.TrimSpace(item.VideoName)
		}
		if title == "" {
			continue
		}
		hits = append(hits, SubtitleHit{
			Source: SourceAssrt,
			Title:  title,
			Lang:   strings.TrimSpace(item.Lang.Desc),
			Ext:    strings.ToLower(strings.TrimSpace(item.Subtype)),
			Action: ActionExpand,
			Group:  strings.TrimSpace(item.ReleaseSite),
			subID:  strconv.Itoa(item.ID),
		})
	}
	return hits, nil
}

func (s *Service) expandAssrt(ctx context.Context, cfg Config, hit SubtitleHit) ([]SubtitleHit, error) {
	if strings.TrimSpace(hit.subID) == "" {
		return nil, errors.New("缺少伪射手字幕 ID")
	}
	base := s.assrtBase
	if base == "" {
		base = defaultAssrtBase
	}
	u, err := url.Parse(strings.TrimRight(base, "/") + "/sub/detail")
	if err != nil {
		return nil, err
	}
	params := u.Query()
	params.Set("token", s.assrtToken(cfg))
	params.Set("id", hit.subID)
	u.RawQuery = params.Encode()

	body, status, err := s.httpGetBytes(ctx, s.apiClient, u.String(), nil, 2*1024*1024)
	if err != nil {
		return nil, err
	}
	if status == http.StatusTooManyRequests {
		return nil, errors.New("伪射手 (Assrt) 请求限流，建议在设置中配置个人 Token")
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("伪射手详情请求失败 (HTTP %d)", status)
	}

	var parsed assrtSearchResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, fmt.Errorf("伪射手详情解析失败: %w", err)
	}
	if len(parsed.Sub.Subs) == 0 {
		return nil, errors.New("伪射手未返回该字幕详情")
	}

	detail := parsed.Sub.Subs[0]
	var out []SubtitleHit

	// 优先使用 filelist[] 单文件直链，减少下载体积且无需解包。
	for _, f := range detail.Filelist {
		fURL := strings.TrimSpace(f.URL)
		fName := strings.TrimSpace(f.F)
		if fURL == "" || fName == "" {
			continue
		}
		ext := DetectSubtitleExt(fName, nil)
		if !IsSubtitleExt(ext) {
			continue
		}
		out = append(out, SubtitleHit{
			Source:   SourceAssrt,
			Title:    fName,
			Lang:     hit.Lang,
			Ext:      ext,
			Action:   ActionDownload,
			Group:    hit.Group,
			rawURL:   fURL,
			season:   hit.season,
			episode:  hit.episode,
			titles:   hit.titles,
			fileName: hit.fileName,
		})
	}

	// 若无 filelist 单文件直链，则回退到整包下载链接（自动走 archive.go 解包）。
	if len(out) == 0 && strings.TrimSpace(detail.URL) != "" {
		fname := strings.TrimSpace(detail.Filename)
		if fname == "" {
			fname = hit.Title
		}
		ext := strings.ToLower(strings.TrimPrefix(DetectArchiveFormat(fname, nil), "."))
		if ext == "" {
			ext = DetectSubtitleExt(fname, nil)
		}
		out = append(out, SubtitleHit{
			Source:   SourceAssrt,
			Title:    fname,
			Lang:     hit.Lang,
			Ext:      ext,
			Action:   ActionDownload,
			Group:    hit.Group,
			rawURL:   strings.TrimSpace(detail.URL),
			season:   hit.season,
			episode:  hit.episode,
			titles:   hit.titles,
			fileName: hit.fileName,
		})
	}
	return out, nil
}
