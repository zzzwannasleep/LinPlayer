package subtitles

import (
	"archive/zip"
	"bytes"
	"errors"
	"fmt"
	"io"
	"path"
	"path/filepath"
	"sort"
	"strings"

	"github.com/bodgit/sevenzip"
	"github.com/nwaples/rardecode/v2"
)

// DetectArchiveFormat 通过魔数（优先）或文件名后缀识别压缩包格式（"zip" / "rar" / "7z" / ""）。
func DetectArchiveFormat(name string, data []byte) string {
	if len(data) >= 4 && data[0] == 'P' && data[1] == 'K' && (data[2] == 0x03 || data[2] == 0x05 || data[2] == 0x07) {
		return "zip"
	}
	if len(data) >= 7 && bytes.HasPrefix(data, []byte{'R', 'a', 'r', '!', 0x1a, 0x07}) {
		return "rar"
	}
	if len(data) >= 6 && bytes.HasPrefix(data, []byte{'7', 'z', 0xbc, 0xaf, 0x27, 0x1c}) {
		return "7z"
	}
	ext := strings.ToLower(strings.TrimPrefix(filepath.Ext(strings.TrimSpace(name)), "."))
	if IsArchiveExt(ext) {
		return ext
	}
	return ""
}

// ExtractArchiveSubtitles 安全解包 ZIP / RAR4 / RAR5 / 7z，提取所有合法字幕文件。
// 严格防 Zip Slip、限制单文件 ≤ MaxSubtitleFileBytes（5 MiB）、总解包 ≤ MaxArchiveBytes（20 MiB）。
func ExtractArchiveSubtitles(format string, data []byte) ([]ArchiveEntry, error) {
	if len(data) == 0 {
		return nil, errors.New("压缩包为空")
	}
	if len(data) > MaxArchiveBytes {
		return nil, fmt.Errorf("压缩包过大（超过 %d MiB）", MaxArchiveBytes/(1024*1024))
	}
	switch strings.ToLower(strings.TrimSpace(format)) {
	case "zip":
		return extractZip(data)
	case "rar":
		return extractRar(data)
	case "7z":
		return extract7z(data)
	default:
		return nil, fmt.Errorf("不支持的压缩包格式: %s", format)
	}
}

// cleanArchivePath 清洗压缩包内路径，拒绝 Zip Slip / 绝对路径 / 盘符穿透。
func cleanArchivePath(raw string) (string, bool) {
	if strings.TrimSpace(raw) == "" {
		return "", false
	}
	s := strings.ReplaceAll(raw, "\\", "/")
	if strings.HasPrefix(s, "/") || strings.Contains(s, ":") {
		return "", false
	}
	// 检查原始路径段中是否含 ".."
	for _, seg := range strings.Split(s, "/") {
		if seg == ".." {
			return "", false
		}
	}
	cleaned := path.Clean(s)
	if cleaned == "." || cleaned == "" || strings.HasPrefix(cleaned, "..") || strings.HasPrefix(cleaned, "/") {
		return "", false
	}
	// 忽略 macOS 元数据目录
	if strings.HasPrefix(cleaned, "__MACOSX/") || strings.HasPrefix(path.Base(cleaned), "._") {
		return "", false
	}
	return cleaned, true
}

func readLimitedSubtitle(r io.Reader, remaining *int64) ([]byte, error) {
	limit := int64(MaxSubtitleFileBytes)
	if *remaining < limit {
		limit = *remaining
	}
	if limit <= 0 {
		return nil, errors.New("压缩包总解压体积超出上限")
	}
	b, err := io.ReadAll(io.LimitReader(r, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(b)) > limit {
		return nil, errors.New("字幕文件体积超出上限")
	}
	*remaining -= int64(len(b))
	return b, nil
}

func extractZip(data []byte) ([]ArchiveEntry, error) {
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return nil, fmt.Errorf("ZIP 解析失败: %w", err)
	}
	var entries []ArchiveEntry
	remaining := int64(MaxArchiveBytes)
	for _, f := range zr.File {
		if f.FileInfo().IsDir() {
			continue
		}
		cleanName, ok := cleanArchivePath(f.Name)
		if !ok {
			continue
		}
		ext := strings.ToLower(strings.TrimPrefix(path.Ext(cleanName), "."))
		if !IsSubtitleExt(ext) {
			continue
		}
		if f.UncompressedSize64 > MaxSubtitleFileBytes {
			continue
		}
		rc, err := f.Open()
		if err != nil {
			continue
		}
		b, readErr := readLimitedSubtitle(rc, &remaining)
		_ = rc.Close()
		if readErr != nil || !HasValidCues(b) {
			continue
		}
		entries = append(entries, ArchiveEntry{
			Name: cleanName,
			Ext:  ext,
			Data: b,
		})
	}
	if len(entries) == 0 {
		return nil, errors.New("压缩包内未找到有效字幕文件")
	}
	return entries, nil
}

func extractRar(data []byte) ([]ArchiveEntry, error) {
	rr, err := rardecode.NewReader(bytes.NewReader(data), rardecode.MaxDictionarySize(MaxRarDictionarySize))
	if err != nil {
		return nil, fmt.Errorf("RAR 解析失败: %w", err)
	}
	var entries []ArchiveEntry
	remaining := int64(MaxArchiveBytes)
	for {
		hdr, err := rr.Next()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			if len(entries) > 0 {
				break
			}
			return nil, fmt.Errorf("RAR 读取失败: %w", err)
		}
		if hdr.IsDir {
			continue
		}
		cleanName, ok := cleanArchivePath(hdr.Name)
		if !ok {
			continue
		}
		ext := strings.ToLower(strings.TrimPrefix(path.Ext(cleanName), "."))
		if !IsSubtitleExt(ext) {
			continue
		}
		if hdr.UnPackedSize > MaxSubtitleFileBytes {
			continue
		}
		b, readErr := readLimitedSubtitle(rr, &remaining)
		if readErr != nil || !HasValidCues(b) {
			continue
		}
		entries = append(entries, ArchiveEntry{
			Name: cleanName,
			Ext:  ext,
			Data: b,
		})
	}
	if len(entries) == 0 {
		return nil, errors.New("RAR 包内未找到有效字幕文件")
	}
	return entries, nil
}

func extract7z(data []byte) ([]ArchiveEntry, error) {
	zr, err := sevenzip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return nil, fmt.Errorf("7z 解析失败: %w", err)
	}
	var entries []ArchiveEntry
	remaining := int64(MaxArchiveBytes)
	for _, f := range zr.File {
		if f.FileInfo().IsDir() {
			continue
		}
		cleanName, ok := cleanArchivePath(f.Name)
		if !ok {
			continue
		}
		ext := strings.ToLower(strings.TrimPrefix(path.Ext(cleanName), "."))
		if !IsSubtitleExt(ext) {
			continue
		}
		if f.UncompressedSize > MaxSubtitleFileBytes {
			continue
		}
		rc, err := f.Open()
		if err != nil {
			continue
		}
		b, readErr := readLimitedSubtitle(rc, &remaining)
		_ = rc.Close()
		if readErr != nil || !HasValidCues(b) {
			continue
		}
		entries = append(entries, ArchiveEntry{
			Name: cleanName,
			Ext:  ext,
			Data: b,
		})
	}
	if len(entries) == 0 {
		return nil, errors.New("7z 包内未找到有效字幕文件")
	}
	return entries, nil
}

// PickBestArchiveEntry 从多文件压缩包中按季集号、文件名与语种偏好自动挑选最佳字幕。
// 返回最佳条目下标以及按优先级排好序的条目列表。
func PickBestArchiveEntry(entries []ArchiveEntry, season, episode int, titles, fileName string) (int, []ArchiveEntry) {
	if len(entries) <= 1 {
		return 0, entries
	}
	type scored struct {
		entry ArchiveEntry
		rank  [5]int
	}
	list := make([]scored, len(entries))
	for i, e := range entries {
		base := path.Base(e.Name)
		exact := 1
		if SameRelease(base, fileName) {
			exact = 0
		}
		epTier := 3
		if episode > 0 {
			s, ep, hasS, hasEp := SeasonEpisode(base, titles, true)
			switch {
			case hasEp && ep == episode && (!hasS || season <= 0 || s == season):
				if hasS && s == season {
					epTier = 0
				} else {
					epTier = 1
				}
			case hasEp && ep != episode:
				epTier = 4
			case hasS && season > 0 && s != season:
				epTier = 4
			default:
				epTier = 2
			}
		}
		label := LangLabel("", base)
		langRank := 3
		switch {
		case strings.Contains(label, "简中") && strings.Contains(label, "+"):
			langRank = 0
		case strings.Contains(label, "简中"):
			langRank = 1
		case strings.Contains(label, "繁中") || strings.Contains(label, "中文"):
			langRank = 2
		}
		extRank := 1
		if e.Ext == "ass" || e.Ext == "ssa" {
			extRank = 0
		}
		list[i] = scored{
			entry: e,
			rank:  [5]int{exact, epTier, langRank, extRank, i},
		}
	}
	sort.Slice(list, func(i, j int) bool {
		for k := 0; k < 5; k++ {
			if list[i].rank[k] != list[j].rank[k] {
				return list[i].rank[k] < list[j].rank[k]
			}
		}
		return false
	})
	ordered := make([]ArchiveEntry, len(list))
	for i, s := range list {
		ordered[i] = s.entry
	}
	return 0, ordered
}
