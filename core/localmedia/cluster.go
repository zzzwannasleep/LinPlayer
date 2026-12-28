package localmedia

import (
	"path"
	"sort"
	"strings"
	"unicode"
)

// ClusterItem 聚类组中的单个文件条目。
type ClusterItem struct {
	Node      FileNode
	Parsed    ParsedFile
	Season    int
	HasSeason bool
	Ep        int
}

// ClusterGroup 目录上下文聚类输出的一组同属一部电影或同一部剧的文件。
type ClusterGroup struct {
	DirPath        string
	MediaType      string // "movie" | "tv" | "unknown"
	Title          string
	Year           int
	ExplicitTMDBID int64
	ExplicitIMDBID string
	Confidence     float64
	Items          []ClusterItem
}

// ClusterFiles 以「目录」为单位执行上下文聚类，处理非规范路径、裸编号剧集与平铺混放目录（SPEC §4.3）。
func ClusterFiles(files []FileNode, rules *CompiledRules) []ClusterGroup {
	if len(files) == 0 {
		return nil
	}
	if rules == nil {
		rules = CurrentRules()
	}

	// 按父目录分组，保留确定性顺序
	byDir := map[string][]ClusterItem{}
	dirOrder := []string{}
	for _, f := range files {
		if f.IsDir {
			continue
		}
		pf := rules.ParseFile(f.RelPath)
		dir := path.Dir(pf.RelPath)
		if dir == "." {
			dir = ""
		}
		if _, ok := byDir[dir]; !ok {
			dirOrder = append(dirOrder, dir)
		}
		byDir[dir] = append(byDir[dir], ClusterItem{
			Node:      f,
			Parsed:    pf,
			Season:    pf.Season,
			HasSeason: pf.HasSeason,
			Ep:        pf.Episode,
		})
	}
	sort.Strings(dirOrder)

	var out []ClusterGroup
	for _, dir := range dirOrder {
		items := byDir[dir]
		groups := clusterSingleDir(dir, items, rules)
		out = append(out, groups...)
	}
	return out
}

func clusterSingleDir(dir string, items []ClusterItem, rules *CompiledRules) []ClusterGroup {
	if len(items) == 0 {
		return nil
	}
	// 提取目录上下文：父目录是否是季目录（如 Season 1 / 第一季）
	dirTitle, dirYear, dirSeason, hasDirSeason := inferDirContext(dir, rules)
	dirTMDB, dirIMDB := rules.ExtractExplicitIDs(dir)

	// 1. 显式 ID 优先分离（文件自身携带 {tmdb-123} / {imdb-tt...} 或目录显式携带）
	explicitBuckets := map[string]*ClusterGroup{}
	explicitOrder := []string{}
	var remaining []ClusterItem

	for _, it := range items {
		tmdbID := it.Parsed.ExplicitTMDBID
		imdbID := it.Parsed.ExplicitIMDBID
		if tmdbID == 0 && imdbID == "" && (dirTMDB > 0 || dirIMDB != "") {
			tmdbID = dirTMDB
			imdbID = dirIMDB
		}
		if tmdbID > 0 || imdbID != "" {
			key := explicitBucketKey(tmdbID, imdbID)
			g, ok := explicitBuckets[key]
			if !ok {
				title := it.Parsed.CleanTitle
				if title == "" {
					title = dirTitle
				}
				year := it.Parsed.Year
				if year == 0 {
					year = dirYear
				}
				mediaType := "movie"
				if it.Parsed.ExplicitMediaType == "tv" || it.Parsed.ExplicitMediaType == "movie" {
					mediaType = it.Parsed.ExplicitMediaType
				} else if it.Parsed.HasEpisode || hasDirSeason || it.Parsed.HasBareNumber {
					mediaType = "tv"
				}
				g = &ClusterGroup{
					DirPath:        dir,
					MediaType:      mediaType,
					Title:          title,
					Year:           year,
					ExplicitTMDBID: tmdbID,
					ExplicitIMDBID: imdbID,
					Confidence:     1.0,
				}
				explicitBuckets[key] = g
				explicitOrder = append(explicitOrder, key)
			}
			applySeasonFallback(&it, dirSeason, hasDirSeason)
			if it.Parsed.ExplicitMediaType == "tv" {
				g.MediaType = "tv"
			} else if it.Parsed.ExplicitMediaType != "movie" && (it.Parsed.HasEpisode || it.Parsed.HasBareNumber || hasDirSeason) {
				g.MediaType = "tv"
			}
			g.Items = append(g.Items, it)
			continue
		}
		remaining = append(remaining, it)
	}

	var result []ClusterGroup
	for _, k := range explicitOrder {
		g := explicitBuckets[k]
		if len(g.Items) >= 2 && hasIncrementingSequence(g.Items) {
			g.MediaType = "tv"
			assignBareEpisodes(g.Items, dirSeason, hasDirSeason)
		}
		result = append(result, *g)
	}

	if len(remaining) == 0 {
		return result
	}

	// 2. 同目录兄弟文件序号检测：
	// 若同目录下 >= 2 个视频均具备递增集号/裸编号，且（片名一致 或 大多数文件无独立片名如 01.mp4 / 02.mp4），
	// 则整目录聚为同一部剧，片名向上继承父目录/祖父目录名。
	if len(remaining) >= 2 && isCohesiveEpisodeDir(remaining, dirTitle, hasDirSeason) {
		title := pickSeriesTitle(remaining, dirTitle)
		year := pickGroupYear(remaining, dirYear)
		assignBareEpisodes(remaining, dirSeason, hasDirSeason)
		conf := scoreClusterConfidence("tv", title, year, remaining)
		result = append(result, ClusterGroup{
			DirPath:    dir,
			MediaType:  "tv",
			Title:      title,
			Year:       year,
			Confidence: conf,
			Items:      remaining,
		})
		return result
	}

	// 3. 平铺混放目录分桶：按清洗后的片名相似度分桶，不强行合并不同电影。
	type bucket struct {
		title string
		year  int
		items []ClusterItem
	}
	var buckets []*bucket
	for _, it := range remaining {
		itemTitle := it.Parsed.CleanTitle
		if it.Parsed.HasBareNumber && it.Parsed.BareTitle != "" {
			itemTitle = it.Parsed.BareTitle
		}
		itemYear := it.Parsed.Year
		// 单文件且位于专属子目录（非通用目录名如 Downloads）且文件名为空时，继承目录名
		if itemTitle == "" && len(remaining) == 1 && !isGenericContainerDir(dirTitle) {
			itemTitle = dirTitle
			if itemYear == 0 {
				itemYear = dirYear
			}
		}

		placed := false
		for _, b := range buckets {
			if canMergeIntoBucket(b.title, b.year, itemTitle, itemYear) {
				b.items = append(b.items, it)
				if b.year == 0 && itemYear > 0 {
					b.year = itemYear
				}
				placed = true
				break
			}
		}
		if !placed {
			buckets = append(buckets, &bucket{
				title: itemTitle,
				year:  itemYear,
				items: []ClusterItem{it},
			})
		}
	}

	for _, b := range buckets {
		mediaType := "movie"
		isSeq := len(b.items) >= 2 && hasIncrementingSequence(b.items)
		anyEp := false
		for _, it := range b.items {
			if it.Parsed.HasEpisode {
				anyEp = true
				break
			}
		}
		if anyEp || isSeq || hasDirSeason {
			mediaType = "tv"
			assignBareEpisodes(b.items, dirSeason, hasDirSeason)
		}
		title := b.title
		year := b.year
		if title == "" && !isGenericContainerDir(dirTitle) {
			title = dirTitle
		}
		if year == 0 && title == dirTitle {
			year = dirYear
		}
		conf := scoreClusterConfidence(mediaType, title, year, b.items)
		result = append(result, ClusterGroup{
			DirPath:    dir,
			MediaType:  mediaType,
			Title:      title,
			Year:       year,
			Confidence: conf,
			Items:      b.items,
		})
	}
	return result
}

func explicitBucketKey(tmdbID int64, imdbID string) string {
	if tmdbID > 0 {
		return "tmdb:" + itoa64(tmdbID)
	}
	return "imdb:" + strings.ToLower(imdbID)
}

func inferDirContext(dir string, rules *CompiledRules) (title string, year int, season int, hasSeason bool) {
	if dir == "" || dir == "." {
		return "", 0, 0, false
	}
	parts := strings.Split(strings.Trim(dir, "/"), "/")
	if len(parts) == 0 {
		return "", 0, 0, false
	}
	parent := parts[len(parts)-1]
	if s, ok := rules.ParseSeasonDir(parent); ok {
		season = s
		hasSeason = true
		if len(parts) >= 2 {
			title, year = rules.CleanTitleString(parts[len(parts)-2])
		}
		return title, year, season, hasSeason
	}
	// 处理单层带季目录名（如 "三体 第一季 (2023)" 或 "庆余年.Season.2"）
	if s, ok, stripped := ExtractInlineSeason(parent); ok {
		cleaned, y := rules.CleanTitleString(stripped)
		if cleaned != "" {
			return cleaned, y, s, true
		}
	}
	title, year = rules.CleanTitleString(parent)
	return title, year, 0, false
}

func isCohesiveEpisodeDir(items []ClusterItem, dirTitle string, hasDirSeason bool) bool {
	if len(items) < 2 {
		return false
	}
	if isGenericContainerDir(dirTitle) && !hasDirSeason {
		// 通用混放目录（如 Downloads/）里必须检查是否绝大多数文件属于同一片名
		if !titlesCohesive(items) {
			return false
		}
	}
	seqCount := 0
	bareOrEmptyTitle := 0
	for _, it := range items {
		if it.Parsed.HasEpisode || it.Parsed.HasBareNumber {
			seqCount++
		}
		if it.Parsed.CleanTitle == "" || (it.Parsed.HasBareNumber && it.Parsed.BareTitle == "") {
			bareOrEmptyTitle++
		}
	}
	if seqCount < 2 || !hasIncrementingSequence(items) {
		return false
	}
	// 如果绝大多数（>= 80%）是纯裸编号（如 01.mp4 / 02v2.mkv），直接聚为同目录剧集，避免误吞混放电影
	if bareOrEmptyTitle*10 >= len(items)*8 && dirTitle != "" && !isGenericContainerDir(dirTitle) {
		return true
	}
	// 或者绝大多数具备集号且非空片名彼此高度相似
	if seqCount*10 < len(items)*8 {
		return false
	}
	return titlesCohesive(items)
}

func itemEffectiveTitle(it ClusterItem) string {
	if it.Parsed.HasBareNumber && it.Parsed.BareTitle != "" {
		return strings.TrimSpace(it.Parsed.BareTitle)
	}
	return strings.TrimSpace(it.Parsed.CleanTitle)
}

func titlesCohesive(items []ClusterItem) bool {
	var nonEmpty []string
	for _, it := range items {
		t := itemEffectiveTitle(it)
		if t != "" {
			nonEmpty = append(nonEmpty, t)
		}
	}
	if len(nonEmpty) <= 1 {
		return true
	}
	base := nonEmpty[0]
	match := 1
	for _, t := range nonEmpty[1:] {
		if TitleSimilarity(base, t) >= 0.70 {
			match++
		}
	}
	return match*10 >= len(nonEmpty)*8 // >= 80% 相似
}

func hasIncrementingSequence(items []ClusterItem) bool {
	nums := make([]int, 0, len(items))
	seen := map[int]bool{}
	for _, it := range items {
		n := 0
		if it.Parsed.HasEpisode && it.Parsed.Episode > 0 {
			n = it.Parsed.Episode
		} else if it.Parsed.HasBareNumber && it.Parsed.BareEpNumber > 0 {
			n = it.Parsed.BareEpNumber
		}
		if n > 0 && !seen[n] {
			seen[n] = true
			nums = append(nums, n)
		}
	}
	if len(nums) < 2 {
		return false
	}
	sort.Ints(nums)
	// 检查是否存在相邻递增（步长 1..3，容忍缺集）
	incPairs := 0
	for i := 1; i < len(nums); i++ {
		diff := nums[i] - nums[i-1]
		if diff >= 1 && diff <= 3 {
			incPairs++
		}
	}
	return incPairs >= 1
}

func assignBareEpisodes(items []ClusterItem, dirSeason int, hasDirSeason bool) {
	for i := range items {
		applySeasonFallback(&items[i], dirSeason, hasDirSeason)
		if items[i].Ep == 0 && items[i].Parsed.HasBareNumber {
			items[i].Ep = items[i].Parsed.BareEpNumber
		}
		if !items[i].HasSeason && items[i].Season == 0 && items[i].Ep > 0 {
			items[i].Season = 1
		}
	}
}

func applySeasonFallback(it *ClusterItem, dirSeason int, hasDirSeason bool) {
	if !it.HasSeason && hasDirSeason {
		it.Season = dirSeason
		it.HasSeason = true
	}
	if it.Ep == 0 && it.Parsed.HasEpisode {
		it.Ep = it.Parsed.Episode
	}
}

func pickSeriesTitle(items []ClusterItem, dirTitle string) string {
	// 优先选文件里高频出现的非空片名；裸编号目录则继承父/祖父目录名
	counts := map[string]int{}
	bestTitle := ""
	bestCount := 0
	for _, it := range items {
		t := itemEffectiveTitle(it)
		if t == "" || isPureDigits(t) {
			continue
		}
		counts[t]++
		if counts[t] > bestCount {
			bestCount = counts[t]
			bestTitle = t
		}
	}
	if bestTitle != "" && bestCount*2 >= len(items) {
		return bestTitle
	}
	if dirTitle != "" && !isGenericContainerDir(dirTitle) {
		return dirTitle
	}
	return bestTitle
}

func pickGroupYear(items []ClusterItem, dirYear int) int {
	for _, it := range items {
		if it.Parsed.Year > 0 {
			return it.Parsed.Year
		}
	}
	return dirYear
}

func canMergeIntoBucket(titleA string, yearA int, titleB string, yearB int) bool {
	if titleA == "" || titleB == "" {
		return false
	}
	if yearA > 0 && yearB > 0 && yearA != yearB {
		return false
	}
	return TitleSimilarity(titleA, titleB) >= 0.72
}

func scoreClusterConfidence(mediaType, title string, year int, items []ClusterItem) float64 {
	titleRunes := len([]rune(strings.TrimSpace(title)))
	if titleRunes == 0 {
		return 0.15
	}
	if mediaType == "tv" {
		hasStdSE := false
		for _, it := range items {
			if it.Parsed.HasSeason && it.Parsed.HasEpisode {
				hasStdSE = true
				break
			}
		}
		if hasStdSE && titleRunes >= 2 {
			if year > 0 {
				return 0.95
			}
			return 0.88
		}
		if len(items) >= 2 && titleRunes >= 2 {
			if year > 0 {
				return 0.86
			}
			return 0.78
		}
		if titleRunes >= 2 {
			return 0.65
		}
		return 0.40
	}
	// movie
	if year > 0 && titleRunes >= 2 {
		return 0.88
	}
	if titleRunes >= 4 {
		return 0.62
	}
	return 0.42
}

var genericContainerDirs = map[string]bool{
	"downloads": true, "download": true, "下载": true, "我的下载": true,
	"movies": true, "movie": true, "电影": true, "films": true,
	"tv": true, "tv shows": true, "series": true, "剧集": true, "电视剧": true, "动漫": true, "anime": true,
	"video": true, "videos": true, "视频": true, "media": true, "媒体": true,
	"temp": true, "tmp": true, "misc": true, "其他": true, "未分类": true,
}

func isGenericContainerDir(title string) bool {
	t := strings.ToLower(strings.TrimSpace(title))
	return t == "" || genericContainerDirs[t]
}

func isPureDigits(s string) bool {
	if s == "" {
		return false
	}
	for _, r := range s {
		if !unicode.IsDigit(r) {
			return false
		}
	}
	return true
}

// TitleSimilarity 计算两个标题的归一化相似度（0.0 ~ 1.0），兼容中英文与数字。
func TitleSimilarity(a, b string) float64 {
	na := normalizeCompareKey(a)
	nb := normalizeCompareKey(b)
	if na == "" || nb == "" {
		return 0
	}
	if na == nb {
		return 1.0
	}
	// bigram Dice coefficient，对中英文都表现稳定
	bgA := runeBigrams(na)
	bgB := runeBigrams(nb)
	if len(bgA) == 0 || len(bgB) == 0 {
		if strings.Contains(na, nb) || strings.Contains(nb, na) {
			return 0.75
		}
		return 0
	}
	inter := 0
	for k, va := range bgA {
		if vb, ok := bgB[k]; ok {
			if va < vb {
				inter += va
			} else {
				inter += vb
			}
		}
	}
	totalA, totalB := 0, 0
	for _, v := range bgA {
		totalA += v
	}
	for _, v := range bgB {
		totalB += v
	}
	return float64(2*inter) / float64(totalA+totalB)
}

func normalizeCompareKey(s string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(strings.TrimSpace(s)) {
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			b.WriteRune(r)
		}
	}
	return b.String()
}

func runeBigrams(s string) map[string]int {
	rs := []rune(s)
	if len(rs) < 2 {
		return nil
	}
	m := make(map[string]int, len(rs)-1)
	for i := 0; i < len(rs)-1; i++ {
		m[string(rs[i:i+2])]++
	}
	return m
}

// AggregateMultiVersions 将命中同一条目的多个 FileBinding 按 FileID 去重并合并（用于多版本聚合）。
func AggregateMultiVersions(existing, incoming []FileBinding) []FileBinding {
	byID := make(map[string]int, len(existing))
	out := make([]FileBinding, 0, len(existing)+len(incoming))
	for _, f := range existing {
		byID[f.FileID] = len(out)
		out = append(out, f)
	}
	for _, f := range incoming {
		if idx, ok := byID[f.FileID]; ok {
			// 保留已有 Probed（只要指纹未变）
			if out[idx].Probed != nil && out[idx].Fingerprint == f.Fingerprint && f.Probed == nil {
				f.Probed = out[idx].Probed
			}
			out[idx] = f
		} else {
			byID[f.FileID] = len(out)
			out = append(out, f)
		}
	}
	// 按分辨率降序、体积降序排序，高画质版本排在前面
	sort.SliceStable(out, func(i, j int) bool {
		hi, hj := bindingHeight(out[i]), bindingHeight(out[j])
		if hi != hj {
			return hi > hj
		}
		return out[i].SizeBytes > out[j].SizeBytes
	})
	return out
}

func bindingHeight(f FileBinding) int64 {
	if f.Probed != nil && f.Probed.VideoHeight > 0 {
		return f.Probed.VideoHeight
	}
	if f.ParsedHeight != nil {
		return *f.ParsedHeight
	}
	return 0
}
