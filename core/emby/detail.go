package emby

// 详情页那条链:detail / seasons / seasonEpisodes / episodes。
//
// 详情页是 UI 面积最大的一块(`UI_PC.md` §7.3 有四种版式),
// 也是「字段少映射一个 = 界面上少一行」最密集的地方。

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
)

// Person 演职人员。
type Person struct {
	ID         string  `json:"id"`
	Name       string  `json:"name"`
	Role       *string `json:"role"`
	Type       string  `json:"type_"`
	HasPrimary bool    `json:"has_primary"`
	ImageURL   string  `json:"image_url,omitempty"`
}

// SeasonInfo 季。
type SeasonInfo struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	IndexNo    *int64 `json:"index_no"`
	ChildCount int64  `json:"child_count"`
	Unplayed   int64  `json:"unplayed"`
	HasPrimary bool   `json:"has_primary"`
	PosterURL  string `json:"poster_url,omitempty"`
}

// ItemDetail 条目详情。
type ItemDetail struct {
	ID          string   `json:"id"`
	Name        string   `json:"name"`
	Type        string   `json:"type_"`
	Overview    string   `json:"overview"`
	Year        *int64   `json:"year"`
	Genres      []string `json:"genres"`
	Rating      *float64 `json:"rating"`
	RuntimeSecs float64  `json:"runtime_secs"`
	ResumeSecs  float64  `json:"resume_secs"`
	HasPrimary  bool     `json:"has_primary"`
	// ★ 背景图在 **BackdropImageTags 数组**里,不在 ImageTags 里。
	//   写成 ImageTags["Backdrop"] 永远是 false —— 详情页就永远没有大图。
	HasBackdrop bool `json:"has_backdrop"`
	IsFavorite  bool `json:"is_favorite"`
	// Played 看完标记。**详情页的「标为已看」要回显它** —— 缺了它按钮永远是「未看」态,
	// 点一下变已看、重进又变回未看,而且一句错都不报。
	Played     bool    `json:"played"`
	SeriesName *string `json:"series_name"`
	SeriesID   *string `json:"series_id"`
	// SeasonID 这一集所属季的 id。播放器的「选集」面板要拿它去 seasonEpisodes;
	// 只有 season_no 是不够的 —— 那是序号不是主键。
	SeasonID  *string `json:"season_id"`
	SeasonNo  *int64  `json:"season_no"`
	EpisodeNo *int64  `json:"episode_no"`

	OfficialRating *string `json:"official_rating"`
	Status         *string `json:"status"`
	// 标语(Taglines[0])。**实测只有 34% 的条目有** —— 没有就整行不画,不留空位。
	Tagline *string `json:"tagline"`
	// Series → 季数;Season → 集数。手机端详情页拿它决定要不要画季选择条。
	ChildCount *int64 `json:"child_count"`

	// BgmID 媒体库刮到的 Bangumi 条目号。弹幕匹配拿它换官方原名去搜 ——
	// 中文名和弹幕源收录的日文名对不上时,那是唯一能对上的一路。
	// ★ 分集自己没有这条元数据,所以要**回头问它所属的剧**(见 seriesBgmID)。
	BgmID *int64 `json:"bgm_id"`

	// Tags 自定义标签,Studios 出品方(带 id)。**详情页那排 chip 要能点**
	// 【用户定 2026-09-12:「增加 标签 工作室,同时支持点击 标签 工作室 类型 的跳转」】。
	// 工作室带 id 是因为按名字筛在真 Emby 上是假的,见 [ItemQuery.StudioIds]。
	Tags    []string `json:"tags"`
	Studios []Named  `json:"studios"`

	// OriginalTitle / FileName / TrailerURL: 供弹幕精准匹配（原名+发布文件名）与详情页预告片入口。
	OriginalTitle *string `json:"original_title,omitempty"`
	FileName      *string `json:"file_name,omitempty"`
	TrailerURL    *string `json:"trailer_url,omitempty"`

	Children        []Item   `json:"children"`                  // Series/Season → 剧集;Movie/Episode → 空
	PartCount       int64    `json:"part_count,omitempty"`      // Emby 多 CD/多分段电影段数(>1 时 AdditionalParts 非空)
	AdditionalParts []Item   `json:"additional_parts,omitempty"` // 多段电影完整分段表(含 CD1 自身 + 后续分段)
	People          []Person `json:"people"`

	// 可选直连图片地址与 UHD 元数据（Emby 留空，完全向后兼容）。
	PosterURL      string `json:"poster_url,omitempty"`
	BackdropURL    string `json:"backdrop_url,omitempty"`
	LogoURL        string `json:"logo_url,omitempty"`
	ResumeItemID   string `json:"resume_item_id,omitempty"`
	NextUpItemID   string `json:"next_up_item_id,omitempty"`
	NextUpLabel    string `json:"next_up_label,omitempty"`
	TMDBID         *int64 `json:"tmdb_id,omitempty"`
	IMDBID         string `json:"imdb_id,omitempty"`
}

// bgmFromProviders 从 Emby 的 ProviderIds 里抠 Bangumi 条目号。
//
// ★ 键名各家刮削器写法不一(`Bangumi` / `bangumi` / `bgm`),**大小写不敏感**地比 ——
// 比死一个写法的话换个刮削插件就静默失效,而症状只是「弹幕没匹配上」。
func bgmFromProviders(j map[string]any) *int64 {
	for k, v := range jmap(j, "ProviderIds") {
		lk := strings.ToLower(k)
		if lk != "bangumi" && lk != "bgm" {
			continue
		}
		sv, _ := v.(string)
		if n, err := strconv.ParseInt(strings.TrimSpace(sv), 10, 64); err == nil && n > 0 {
			return &n
		}
	}
	return nil
}

var (
	seriesBgmMu  sync.Mutex
	seriesBgmTab = map[string]*int64{}
)

// seriesBgmID 问一次这部剧的 Bangumi 条目号,进程内记住。
//
// ☠ 不能每集都问:连看一部番会多打 24 次 Emby。而一部剧的条目号在这几集之间不会变。
// 取不到就记 nil —— 记住「没有」和记住「有」一样重要,否则每集都白跑一趟。
func (c *Client) seriesBgmID(ctx context.Context, s *Session, seriesID string) *int64 {
	if seriesID == "" {
		return nil
	}
	seriesBgmMu.Lock()
	if v, ok := seriesBgmTab[seriesID]; ok {
		seriesBgmMu.Unlock()
		return v
	}
	seriesBgmMu.Unlock()

	var out *int64
	u := fmt.Sprintf("%s/Users/%s/Items/%s?Fields=ProviderIds",
		s.Server, url.PathEscape(s.UserID), url.PathEscape(seriesID))
	if b, err := c.getBytes(ctx, s, u); err == nil {
		var j map[string]any
		if json.Unmarshal(b, &j) == nil {
			out = bgmFromProviders(j)
		}
	}
	seriesBgmMu.Lock()
	seriesBgmTab[seriesID] = out
	seriesBgmMu.Unlock()
	return out
}

// Detail 条目详情。
//
// `withChildren`:是否把**全部分集**一起拉回来。
// ★ 桌面/TV 端传 true(它们的详情页就是一屏铺完所有集)。
// ★ **手机端传 false** —— 手机版详情页按季分页拉集(SeasonEpisodes)。
//
//	实测最长的剧 2648 集,全量拉是 1813.9KB / 1841ms,分页 30 条是 20.0KB / 435ms。
//	`content-visibility` 只省渲染,省不掉这 1.8MB 的下载和解析。
func (c *Client) Detail(ctx context.Context, s *Session, itemID string, withChildren bool) (*ItemDetail, error) {
	if p := BackendForSession(s); p != nil {
		return p.Detail(ctx, s, itemID, withChildren)
	}
	// Taglines / OfficialRating / Status:「这剧完结没有」是选片时真会问的问题,
	// 比画质标签有用得多。★ 电影没有 Status,Taglines 常为空数组 ——
	// 两者都是可空,前端没值就**整行不画**,不留空位。
	u := fmt.Sprintf("%s/Users/%s/Items/%s?Fields=Overview,Genres,Tags,Studios,ProductionYear,"+
		"CommunityRating,PremiereDate,People,Taglines,OfficialRating,Status,ChildCount,PartCount,ProviderIds,"+
		"OriginalTitle,Path,RemoteTrailers",
		s.Server, url.PathEscape(s.UserID), url.PathEscape(itemID))

	b, err := c.getBytes(ctx, s, u)
	if err != nil {
		return nil, err
	}
	var j map[string]any
	if err := json.Unmarshal(b, &j); err != nil {
		return nil, fmt.Errorf("解析失败: %w", err)
	}

	typ := jstr(j, "Type")

	// Series/Season 才拉子集(全部集,跨季按季号+集号排序)。手机端不要这一坨。
	var children []Item
	if withChildren && (typ == "Series" || typ == "Season") {
		// ★ 拉失败**不报错**,给空 —— 详情页主体已经有了,不该因为分集拉不动整页失败
		if eps, e := c.episodes(ctx, s, itemID); e == nil {
			children = eps
		}
	}
	if children == nil {
		children = []Item{}
	}

	genres := []string{}
	if arr, ok := j["Genres"].([]any); ok {
		for _, v := range arr {
			if sv, ok := v.(string); ok {
				genres = append(genres, sv)
			}
		}
	}

	// 演职人员:**导演优先排前**(草稿轨道从左读),其余保持服务端顺序(已按重要性)。
	// ★ 必须是**稳定**排序 —— 不稳定的话「其余保持服务端顺序」就不成立了。
	people := []Person{}
	if arr, ok := j["People"].([]any); ok {
		for _, v := range arr {
			p, ok := v.(map[string]any)
			if !ok {
				continue
			}
			name := jstr(p, "Name")
			if name == "" {
				continue // 空名字的条目服务端偶尔会给,画出来是一个没脸没名的圆圈
			}
			var role *string
			if r := jstr(p, "Role"); r != "" {
				role = &r
			}
			_, hasImg := p["PrimaryImageTag"].(string)
			people = append(people, Person{
				ID: jstr(p, "Id"), Name: name, Role: role,
				Type: jstr(p, "Type"), HasPrimary: hasImg,
			})
		}
	}
	sort.SliceStable(people, func(i, k int) bool {
		rank := func(p Person) int {
			if p.Type == "Director" {
				return 0
			}
			return 1
		}
		return rank(people[i]) < rank(people[k])
	})

	ud, _ := j["UserData"].(map[string]any)
	id := jstr(j, "Id")
	if id == "" {
		id = itemID
	}

	// ★ 背景图看 **BackdropImageTags 数组非空**,不是 ImageTags
	hasBackdrop := false
	if arr, ok := j["BackdropImageTags"].([]any); ok {
		hasBackdrop = len(arr) > 0
	}
	_, hasPrimary := jmap(j, "ImageTags")["Primary"]

	// Taglines 是数组,取第一条;空串折 nil
	var tagline *string
	if arr, ok := j["Taglines"].([]any); ok && len(arr) > 0 {
		if sv, ok := arr[0].(string); ok && sv != "" {
			tagline = &sv
		}
	}

	// 分集自己没有条目号,回头问剧(问一次就记住,见 seriesBgmID)
	bgm := bgmFromProviders(j)
	if bgm == nil {
		bgm = c.seriesBgmID(ctx, s, jstr(j, "SeriesId"))
	}

	var fileName *string
	if rawPath := jstr(j, "Path"); rawPath != "" {
		norm := strings.ReplaceAll(rawPath, `\`, "/")
		if idx := strings.LastIndex(norm, "/"); idx >= 0 && idx+1 < len(norm) {
			bn := norm[idx+1:]
			fileName = &bn
		} else {
			fileName = &norm
		}
	}
	var trailerURL *string
	if arr, ok := j["RemoteTrailers"].([]any); ok {
		for _, it := range arr {
			if m, ok := it.(map[string]any); ok {
				if u := strings.TrimSpace(jstr(m, "Url")); strings.HasPrefix(u, "http://") || strings.HasPrefix(u, "https://") {
					trailerURL = &u
					break
				}
			}
		}
	}

	// Emby 多 CD / 多分段电影(PartCount > 1):拉取 /Videos/{id}/AdditionalParts 并拼出完整分段列表 [CD1, CD2, ...]。
	// 仅在 PartCount > 1 时请求,对普通单文件电影零额外网络开销。
	partCount := jint64or0(j, "PartCount")
	var addParts []Item
	if partCount > 1 {
		if extra, e := c.additionalParts(ctx, s, id); e == nil && len(extra) > 0 {
			p1 := int64(1)
			first := Item{
				ID:          id,
				Name:        jstr(j, "Name"),
				Type:        typ,
				EpisodeNo:   &p1,
				RuntimeSecs: float64(jint64or0(j, "RunTimeTicks")) / 1e7,
				ResumeSecs:  float64(jint64or0(ud, "PlaybackPositionTicks")) / 1e7,
				Played:      jbool(ud, "Played"),
				HasPrimary:  hasPrimary,
			}
			if first.Name == "" {
				first.Name = "CD 1"
			}
			addParts = make([]Item, 0, 1+len(extra))
			addParts = append(addParts, first)
			for idx, ep := range extra {
				pNo := int64(idx + 2)
				ep.EpisodeNo = &pNo
				if strings.TrimSpace(ep.Name) == "" {
					ep.Name = fmt.Sprintf("CD %d", pNo)
				}
				addParts = append(addParts, ep)
			}
			if int64(len(addParts)) > partCount {
				partCount = int64(len(addParts))
			}
		}
	}

	return &ItemDetail{
		ID:              id,
		Tags:            jstrList(j, "Tags"),
		Studios:         jnamedList(j, "Studios"),
		OriginalTitle:   jstrPtrNonEmpty(j, "OriginalTitle"),
		FileName:        fileName,
		TrailerURL:      trailerURL,
		Name:            jstr(j, "Name"),
		Type:            typ,
		Overview:        jstr(j, "Overview"),
		Year:            jint(j, "ProductionYear"),
		Genres:          genres,
		Rating:          jfloat(j, "CommunityRating"),
		RuntimeSecs:     float64(jint64or0(j, "RunTimeTicks")) / 1e7,
		ResumeSecs:      float64(jint64or0(ud, "PlaybackPositionTicks")) / 1e7,
		HasPrimary:      hasPrimary,
		HasBackdrop:     hasBackdrop,
		IsFavorite:      jbool(ud, "IsFavorite"),
		Played:          jbool(ud, "Played"),
		SeasonID:        jstrPtr(j, "SeasonId"),
		// ★ 这里**不**折空串 —— 与 Item 的映射不同。Rust 侧是 `.as_str().map(String::from)`,
		//   没有 `.filter(非空)`。照搬,不许「统一一下」。
		SeriesName:      jstrPtr(j, "SeriesName"),
		SeriesID:        jstrPtr(j, "SeriesId"),
		SeasonNo:        jint(j, "ParentIndexNumber"),
		EpisodeNo:       jint(j, "IndexNumber"),

		BgmID:           bgm,

		OfficialRating:  jstrPtrNonEmpty(j, "OfficialRating"),
		Status:          jstrPtrNonEmpty(j, "Status"),
		Tagline:         tagline,
		ChildCount:      jint(j, "ChildCount"),
		Children:        children,
		PartCount:       partCount,
		AdditionalParts: addParts,
		People:          people,
	}, nil
}

// additionalParts 拉取多 CD/多分段电影的后续分段(Part 2..N)。
func (c *Client) additionalParts(ctx context.Context, s *Session, itemID string) ([]Item, error) {
	u := fmt.Sprintf("%s/Videos/%s/AdditionalParts?UserId=%s&Fields=Overview,RunTimeTicks,UserData,ImageTags",
		s.Server, url.PathEscape(itemID), url.PathEscape(s.UserID))
	b, err := c.getBytes(ctx, s, u)
	if err != nil {
		return nil, err
	}
	var resp itemsResponse
	if err := json.Unmarshal(b, &resp); err != nil {
		return nil, err
	}
	out := make([]Item, 0, len(resp.Items))
	for _, r := range resp.Items {
		out = append(out, fromRaw(r))
	}
	return out, nil
}

// Seasons 某剧的季列表。
//
// ★ 有些剧**没有季**(单季番剧直接挂集)。那种情况这里返回空切片,
// 调用方要回落到「拿 seriesId 当 parent 直接分页拉集」——
// 不回落的表现是「点进去一集都没有」,而且不报错。
func (c *Client) Seasons(ctx context.Context, s *Session, seriesID string) ([]SeasonInfo, error) {
	if p := BackendForSession(s); p != nil {
		return p.Seasons(ctx, s, seriesID)
	}
	u := fmt.Sprintf("%s/Users/%s/Items?ParentId=%s&IncludeItemTypes=Season"+
		"&SortBy=IndexNumber&SortOrder=Ascending&Fields=ChildCount&Limit=%d",
		s.Server, url.PathEscape(s.UserID), url.QueryEscape(seriesID), ServerPageCap)
	b, err := c.getBytes(ctx, s, u)
	if err != nil {
		return nil, err
	}
	var j map[string]any
	if err := json.Unmarshal(b, &j); err != nil {
		return nil, fmt.Errorf("解析失败: %w", err)
	}
	out := []SeasonInfo{}
	arr, _ := j["Items"].([]any)
	for _, v := range arr {
		m, ok := v.(map[string]any)
		if !ok {
			continue
		}
		ud, _ := m["UserData"].(map[string]any)
		_, hasImg := jmap(m, "ImageTags")["Primary"]
		out = append(out, SeasonInfo{
			ID:         jstr(m, "Id"),
			Name:       jstr(m, "Name"),
			IndexNo:    jint(m, "IndexNumber"),
			ChildCount: jint64or0(m, "ChildCount"),
			Unplayed:   jint64or0(ud, "UnplayedItemCount"),
			HasPrimary: hasImg,
		})
	}
	return out, nil
}

// SeasonEpisodes 某季(或某剧)的分集**分页**拉取。手机端详情页滚到底续拉靠它。
//
// ★ `parentID` 可以是季 id,也可以是剧 id(没分季的剧)。
// ★ **不走 fetchAllPaged** —— 这里要的就是「只拿这一页」,全量拉正是要避开的那件事。
// ★ 带 `Fields=MediaSources` 才有分集卡那行「2160p · 45M · 18.4G」。
func (c *Client) SeasonEpisodes(ctx context.Context, s *Session, parentID string, startIndex, limit int) (*Page, error) {
	if p := BackendForSession(s); p != nil {
		return p.SeasonEpisodes(ctx, s, parentID, startIndex, limit)
	}
	limit = clampLimit(limit, 60)
	u := fmt.Sprintf("%s/Users/%s/Items?ParentId=%s&IncludeItemTypes=Episode&Recursive=true"+
		"&SortBy=ParentIndexNumber,IndexNumber&SortOrder=Ascending"+
		"&Fields=PrimaryImageAspectRatio,MediaSources,Overview,PremiereDate"+
		"&StartIndex=%d&Limit=%d",
		s.Server, url.PathEscape(s.UserID), url.QueryEscape(parentID), startIndex, limit)
	return c.fetchPage(ctx, s, u)
}

// AllEpisodes 同 episodes,给追剧日历对「这一集入库没有」用。
func (c *Client) AllEpisodes(ctx context.Context, s *Session, seriesID string) ([]Item, error) {
	return c.episodes(ctx, s, seriesID)
}

// episodes 全量拉某剧的分集(跨季按季号+集号排序)。带 MediaSources。
func (c *Client) episodes(ctx context.Context, s *Session, seriesID string) ([]Item, error) {
	base := fmt.Sprintf("%s/Users/%s/Items?ParentId=%s&IncludeItemTypes=Episode&Recursive=true"+
		"&SortBy=ParentIndexNumber,IndexNumber&SortOrder=Ascending"+
		"&Fields=PrimaryImageAspectRatio,MediaSources",
		s.Server, url.PathEscape(s.UserID), url.QueryEscape(seriesID))
	return c.fetchAllPaged(ctx, s, base, 3000)
}

// ---------------------------------------------------------------- JSON 小工具
//
// 详情这条链在 Rust 侧是直接对 serde_json::Value 索引的(不是强类型结构),
// 所以这里也用同样的取法 —— 结构不同会引入「字段缺失时的行为」差异。

func jstr(m map[string]any, k string) string {
	v, _ := m[k].(string)
	return v
}

func jstrPtr(m map[string]any, k string) *string {
	v, ok := m[k].(string)
	if !ok {
		return nil
	}
	return &v
}

func jstrPtrNonEmpty(m map[string]any, k string) *string {
	v, ok := m[k].(string)
	if !ok || v == "" {
		return nil
	}
	return &v
}

func jint(m map[string]any, k string) *int64 {
	v, ok := m[k].(float64)
	if !ok {
		return nil
	}
	n := int64(v)
	return &n
}

func jint64or0(m map[string]any, k string) int64 {
	v, _ := m[k].(float64)
	return int64(v)
}

func jfloat(m map[string]any, k string) *float64 {
	v, ok := m[k].(float64)
	if !ok {
		return nil
	}
	return &v
}

func jbool(m map[string]any, k string) bool {
	v, _ := m[k].(bool)
	return v
}

func jmap(m map[string]any, k string) map[string]any {
	v, _ := m[k].(map[string]any)
	if v == nil {
		return map[string]any{}
	}
	return v
}

// jstrList 一个字符串数组字段。**取不到给空数组不给 nil** ——
// null 到了前端会让 `.length` 那一行整个炸掉,而不是少画一行。
func jstrList(j map[string]any, key string) []string {
	out := []string{}
	arr, _ := j[key].([]any)
	for _, v := range arr {
		if sv, ok := v.(string); ok && sv != "" {
			out = append(out, sv)
		}
	}
	return out
}

// jnamedList 一个 `[{Name, Id}]` 数组字段。id 两家类型不同(Emby 数字、
// Jellyfin GUID 字符串),一律拉成字符串。
func jnamedList(j map[string]any, key string) []Named {
	out := []Named{}
	arr, _ := j[key].([]any)
	for _, v := range arr {
		m, ok := v.(map[string]any)
		if !ok {
			continue
		}
		name, _ := m["Name"].(string)
		if name == "" {
			continue // 没名字的画出来是个空 chip,点了还搜不出东西
		}
		out = append(out, Named{Name: name, ID: anyID(m["Id"])})
	}
	return out
}

func anyID(v any) string {
	switch x := v.(type) {
	case string:
		return x
	case float64:
		return strconv.FormatInt(int64(x), 10)
	}
	return ""
}
