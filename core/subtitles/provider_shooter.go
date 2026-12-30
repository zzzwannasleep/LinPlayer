package subtitles

import (
	"context"
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
)

const (
	defaultShooterURL = "https://www.shooter.cn/api/subapi.php"
	shooterMinSize    = 60 * 1024
	shooterBlockSize  = 4096
)

type shooterRespItem struct {
	Delay int    `json:"Delay"`
	Desc  string `json:"Desc"`
	Files []struct {
		Ext  string `json:"Ext"`
		Link string `json:"Link"`
	} `json:"Files"`
}

// ComputeShooterHash 计算本地视频文件的射手网 4 段 MD5 采样哈希（分号拼接）。
// 仅限本地文件且体积 >= 60 KiB；网盘与 Emby 禁止调用。
func ComputeShooterHash(localPath string) (string, error) {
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
	if size < shooterMinSize {
		return "", fmt.Errorf("文件过小（%d < %d）", size, shooterMinSize)
	}

	offsets := []int64{4096, size / 3 * 2, size / 3, size - 8192}
	buf := make([]byte, shooterBlockSize)
	parts := make([]string, 0, len(offsets))
	for _, off := range offsets {
		n, err := f.ReadAt(buf, off)
		if err != nil && !errors.Is(err, io.EOF) {
			return "", err
		}
		sum := md5.Sum(buf[:n])
		parts = append(parts, hex.EncodeToString(sum[:]))
	}
	return strings.Join(parts, ";"), nil
}

func (s *Service) searchShooter(ctx context.Context, req SearchRequest) ([]SubtitleHit, error) {
	localPath := strings.TrimSpace(req.LocalPath)
	if localPath == "" || strings.Contains(localPath, "://") {
		return nil, errors.New("射手网仅支持本地视频文件哈希匹配")
	}
	fileHash, err := ComputeShooterHash(localPath)
	if err != nil {
		return nil, fmt.Errorf("无法计算射手哈希: %w", err)
	}

	endpoint := s.shooterURL
	if endpoint == "" {
		endpoint = defaultShooterURL
	}
	form := url.Values{}
	form.Set("filehash", fileHash)
	form.Set("pathinfo", filepath.Base(localPath))
	form.Set("format", "json")
	form.Set("lang", "Chn")

	hdr := make(http.Header)
	hdr.Set("Content-Type", "application/x-www-form-urlencoded")
	body, status, _, err := s.httpPostBytes(ctx, s.apiClient, endpoint, strings.NewReader(form.Encode()), hdr, 1024*1024)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, fmt.Errorf("射手网请求失败 (HTTP %d)", status)
	}
	trimmed := strings.TrimSpace(string(body))
	if trimmed == "" || trimmed == "\xff" || !strings.HasPrefix(trimmed, "[") {
		return nil, nil
	}

	var parsed []shooterRespItem
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, fmt.Errorf("射手网响应解析失败: %w", err)
	}

	baseStem := strings.TrimSuffix(filepath.Base(localPath), filepath.Ext(localPath))
	var hits []SubtitleHit
	seen := make(map[string]bool)
	idx := 0
	for _, item := range parsed {
		for _, f := range item.Files {
			link := strings.TrimSpace(f.Link)
			ext := strings.ToLower(strings.TrimSpace(f.Ext))
			if link == "" || !IsSubtitleExt(ext) || seen[link] {
				continue
			}
			seen[link] = true
			idx++
			title := fmt.Sprintf("%s.shooter-%d.%s", baseStem, idx, ext)
			if desc := strings.TrimSpace(item.Desc); desc != "" {
				title = desc + "." + ext
			}
			hits = append(hits, SubtitleHit{
				Source:     SourceShooter,
				Title:      title,
				Lang:       "中文",
				Ext:        ext,
				Action:     ActionDownload,
				ExactMatch: true,
				rawURL:     link,
			})
		}
	}
	return hits, nil
}
