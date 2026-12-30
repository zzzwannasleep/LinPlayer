package danmaku

import (
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
)

var (
	videoExtRe = regexp.MustCompile(`(?i)\.(mkv|mp4|avi|mov|wmv|flv|webm|m4v|ts|m2ts|rmvb|mpg|mpeg|iso|strm)$`)
	// 常见季集号模式（优先匹配显式 SxxExx / 第X季第Y集 / EPxx / 第N集）
	dmSxxExxRe   = regexp.MustCompile(`(?i)\bS(\d{1,2})\s*E(\d{1,4})(?:v\d+)?\b`)
	dmCnSeasonRe = regexp.MustCompile(`第\s*(\d{1,2})\s*[季期部]`)
	dmEnSeasonRe = regexp.MustCompile(`(?i)\bSeason\s*(\d{1,2})\b`)
	dmCnEpRe     = regexp.MustCompile(`第\s*(\d{1,4})\s*[集话話回]`)
	dmEpPrefixRe = regexp.MustCompile(`(?i)(?:^|[\s._\-\[\(])(?:EP|E)(\d{1,4})(?:v\d+)?(?:$|[\s._\-\]\)])`)
	// 方括号/横杠独立集号，如 [01] / [12v2] / - 05 (1080p)
	dmBracketEpRe = regexp.MustCompile(`[\[\(【]\s*(\d{1,3})(?:v\d+)?\s*[\]\)】]`)
	dmDashEpRe    = regexp.MustCompile(`(?:\s+-\s+|\s+)(\d{1,3})(?:v\d+)?(?:\s*[\[\(【\.]|\s*$)`)

	// 清洗发布组/编码/分辨率等噪音标签
	dmLeadingTagRe = regexp.MustCompile(`^\s*(?:[\[【\(][^\]】\)]+[\]】\)]\s*)+`)
	dmBracketTagRe = regexp.MustCompile(`[\[【][^\]】]*[\]】]`)
	dmParenTechRe  = regexp.MustCompile(`(?i)\([^)]*(?:1080p|2160p|720p|4k|uhd|x264|x265|h264|h265|hevc|avc|10bit|8bit|web-?dl|webrip|bdrip|bluray|aac|flac|ddp|atmos|chs|cht|gb|big5|sub|rip)[^)]*\)`)
	dmTechTailRe   = regexp.MustCompile(`(?i)(?:^|[\s._\-])(?:2160p|1080p|720p|480p|4k|8k|uhd|hdr10\+?|hdr|dv|dovi|dolby|web-?dl|webrip|bdrip|bluray|blu-ray|remux|hdtv|dvdrip|x264|x265|h\.?264|h\.?265|hevc|avc|av1|vp9|10bit|8bit|aac|ac3|eac3|ddp5?\.?1?|dts(?:-?hd)?|truehd|atmos|flac|ma10p|hi10p|chs|cht|sc|tc|gb|big5|jpsc|jptc|简繁|双语|中字|内封|内嵌|国语|粤语|日语|原盘)\b.*$`)
	dmYearTokenRe  = regexp.MustCompile(`(?:^|[\s._\-\(\[])((?:19|20)\d{2})(?:$|[\s._\-\)\]])`)
	dmSepRe        = regexp.MustCompile(`[._]+`)
	dmMultiSpaceRe = regexp.MustCompile(`\s{2,}`)
)

// NormalizeMatchInput 针对网盘文件、本地文件、未刮削条目等非规范命名做自动清洗与季集号补全：
//   - 当 SeasonNo / EpisodeNo 缺失时，优先从 FileName，其次从 Title 提取；
//   - 当 Title 含扩展名、发布组、分辨率/编码/季集号等噪音时，提炼干净片名作主 Title，
//     并将原 Title 保留到 AltTitles 兜底，避免丢掉有效信息。
func NormalizeMatchInput(in *MatchInput) {
	if in == nil {
		return
	}
	rawTitle := strings.TrimSpace(in.Title)
	rawFile := strings.TrimSpace(in.FileName)
	if rawFile != "" {
		rawFile = filepath.Base(strings.ReplaceAll(rawFile, "\\", "/"))
		in.FileName = rawFile
	}

	// 1. 补全缺失的季号 / 集号（优先看 FileName，再看 Title）
	probeSources := []string{}
	if rawFile != "" {
		probeSources = append(probeSources, rawFile)
	}
	if rawTitle != "" && rawTitle != rawFile {
		probeSources = append(probeSources, rawTitle)
	}
	for _, src := range probeSources {
		if in.SeasonNo != nil && in.EpisodeNo != nil {
			break
		}
		sn, en := extractSeasonEpisode(src)
		if in.SeasonNo == nil && sn != nil {
			in.SeasonNo = sn
		}
		if in.EpisodeNo == nil && en != nil {
			in.EpisodeNo = en
		}
	}

	// 2. 清洗含噪音的 Title（常见于网盘文件夹直播、未识别条目、本地文件）
	if rawTitle != "" {
		cleaned := cleanMediaTitle(rawTitle)
		if cleaned != "" && cleaned != rawTitle {
			in.Title = cleaned
			// 把原始去扩展名标题留作备选，防止极少数作品本身带括号/数字被误伤
			fallback := strings.TrimSpace(videoExtRe.ReplaceAllString(rawTitle, ""))
			if fallback != "" && fallback != cleaned {
				in.AltTitles = appendUniqueStr(in.AltTitles, fallback)
			}
		}
	}
}

func extractSeasonEpisode(raw string) (*int64, *int64) {
	s := strings.TrimSpace(videoExtRe.ReplaceAllString(raw, ""))
	if s == "" {
		return nil, nil
	}
	var sn, en *int64

	if m := dmSxxExxRe.FindStringSubmatch(s); len(m) == 3 {
		if v, err := strconv.ParseInt(m[1], 10, 64); err == nil && v > 0 {
			sn = &v
		}
		if v, err := strconv.ParseInt(m[2], 10, 64); err == nil && v > 0 {
			en = &v
		}
		return sn, en
	}

	if m := dmCnSeasonRe.FindStringSubmatch(s); len(m) == 2 {
		if v, err := strconv.ParseInt(m[1], 10, 64); err == nil && v > 0 {
			sn = &v
		}
	} else if m := dmEnSeasonRe.FindStringSubmatch(s); len(m) == 2 {
		if v, err := strconv.ParseInt(m[1], 10, 64); err == nil && v > 0 {
			sn = &v
		}
	}

	if m := dmCnEpRe.FindStringSubmatch(s); len(m) == 2 {
		if v, err := strconv.ParseInt(m[1], 10, 64); err == nil && v > 0 {
			en = &v
			return sn, en
		}
	}
	if m := dmEpPrefixRe.FindStringSubmatch(s); len(m) == 2 {
		if v, err := strconv.ParseInt(m[1], 10, 64); err == nil && v > 0 {
			en = &v
			return sn, en
		}
	}

	// 去掉前导发布组和常见技术括号后再尝试匹配 [01] / - 05
	trimmed := dmLeadingTagRe.ReplaceAllString(s, "")
	for _, m := range dmBracketEpRe.FindAllStringSubmatch(trimmed, -1) {
		if len(m) == 2 {
			if v, err := strconv.ParseInt(m[1], 10, 64); err == nil && isLikelyEpisodeNum(v) {
				en = &v
				return sn, en
			}
		}
	}
	if m := dmDashEpRe.FindStringSubmatch(trimmed); len(m) == 2 {
		if v, err := strconv.ParseInt(m[1], 10, 64); err == nil && isLikelyEpisodeNum(v) {
			en = &v
		}
	}
	return sn, en
}

func isLikelyEpisodeNum(n int64) bool {
	if n <= 0 || n > 1999 {
		return false
	}
	// 排除常见编码/分辨率数字
	switch n {
	case 264, 265, 480, 576, 720, 1080:
		return false
	}
	if n >= 1900 {
		return false
	}
	return true
}

func cleanMediaTitle(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	looksLikeFilename := videoExtRe.MatchString(s) ||
		dmSxxExxRe.MatchString(s) ||
		dmTechTailRe.MatchString(s) ||
		dmLeadingTagRe.MatchString(s) ||
		dmEpPrefixRe.MatchString(s) ||
		dmCnEpRe.MatchString(s) ||
		(strings.Count(s, ".") >= 2 && !strings.Contains(s, " "))
	if !looksLikeFilename {
		return s
	}

	s = videoExtRe.ReplaceAllString(s, "")
	s = dmLeadingTagRe.ReplaceAllString(s, "")
	s = dmParenTechRe.ReplaceAllString(s, " ")

	// 在 SxxExx / EPxx / 第N集 处截断，只留片名部分
	for _, re := range []*regexp.Regexp{dmSxxExxRe, dmCnEpRe, dmEpPrefixRe} {
		if loc := re.FindStringIndex(s); loc != nil && loc[0] > 0 {
			s = s[:loc[0]]
		}
	}
	// 去掉残留方括号标签（如 [01][1080p][简繁内封]）
	s = dmBracketTagRe.ReplaceAllString(s, " ")
	// 去掉分辨率/编码/封装尾巴
	s = dmTechTailRe.ReplaceAllString(s, "")
	// 去掉独立年份（若前面已有足够片名）
	if loc := dmYearTokenRe.FindStringIndex(s); loc != nil && loc[0] >= 2 {
		s = s[:loc[0]]
	}
	// 去掉尾部 "- 01" 这种集号
	s = dmDashEpRe.ReplaceAllString(s, "")
	// 点/下划线转空格（仅当不含常见域名/缩写或整体像点分文件名）
	s = dmSepRe.ReplaceAllString(s, " ")
	s = strings.Trim(s, " \t-_·•:：/\\|()[]【】")
	s = dmMultiSpaceRe.ReplaceAllString(s, " ")
	return strings.TrimSpace(s)
}

func appendUniqueStr(list []string, v string) []string {
	for _, x := range list {
		if x == v {
			return list
		}
	}
	return append(list, v)
}
