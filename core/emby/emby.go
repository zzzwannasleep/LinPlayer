// Package emby 是 Emby 客户端。
//
// **Rust 版是黄金实现** —— 这里的每一处行为
// 都要和它逐字对齐,包括那些看起来像 bug 的地方(它们多半是修过的坑)。
// 差分对账(`tools/diffcheck`)就是用来钉住这件事的。
package emby

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"time"

	"linplayer/core/net/tlspolicy"
)

// Session 一次会话所需的全部身份信息。
type Session struct {
	Server     string `json:"server"`
	Token      string `json:"token"`
	UserID     string `json:"user_id"`
	DeviceID   string `json:"device_id"`
	SourceKind string `json:"source_kind,omitempty"`
}

// Item 是列表 / 详情通用的条目。字段与 Rust 版 `emby::Item` **一一对应**,
// JSON 名也一致 —— 对账靠的就是这个。
type Item struct {
	ID          string  `json:"id"`
	Name        string  `json:"name"`
	Type        string  `json:"type_"`
	IsFolder    bool    `json:"is_folder"`
	HasPrimary  bool    `json:"has_primary"`
	RuntimeSecs float64 `json:"runtime_secs"`
	ResumeSecs  float64 `json:"resume_secs"`

	// 剧集所属剧名。Emby 的 Episode.Name 只是「第 35 集」,单看无意义 ——
	// 继续观看/收藏/搜索等混排列表必须靠它才说得清是哪部剧。
	SeriesName *string `json:"series_name"`
	EpisodeNo  *int64  `json:"episode_no"`
	SeasonNo   *int64  `json:"season_no"`

	// 以下三项仅在请求带 Fields=MediaSources 时有值。
	VideoHeight *int64 `json:"video_height"`
	Bitrate     *int64 `json:"bitrate"`
	SizeBytes   *int64 `json:"size_bytes"`
	// VideoRange 动态范围的短名:DV / HDR10 / HDR10+ / HLG / HDR。SDR 或没请求 Fields 时为 nil。
	// 播放页选集栏那一行小字要它(用户 2026-09-18:「分辨率 / 标签(HDR/DV 那些)/ 码率 / 大小」)。
	VideoRange *string `json:"video_range"`

	Played bool `json:"played"`
	// 未看子项数。played=true 时必为 0(全看完),前端据此:有勾优先、否则显数字。
	UnplayedItemCount int64 `json:"unplayed_item_count"`

	Genres []string `json:"genres"`
	Year   *int64   `json:"year"`
	Rating *float64 `json:"rating"`

	// 跨服务器续播强匹配的判据。缺了不崩,但匹配会静默降级到「剧名+季集号」——
	// 那正是跨服续播最容易假装能用的失败形态。
	ProviderIDs           map[string]string `json:"provider_ids"`
	PresentationUniqueKey *string           `json:"presentation_unique_key"`
	Path                  *string           `json:"path"`
	SeriesID              *string           `json:"series_id"`

	// 「更新时间」排序用。DateLastMediaAdded 优先(剧集新集入库才动),没有就 DateCreated。
	DateUpdated *string `json:"date_updated"`
	SortName    *string `json:"sort_name"`

	// Tags 自定义标签。实测某台真服上**全库一条都没有** —— 前端没值就整行不画。
	Tags []string `json:"tags"`
	// Studios 出品方。**带 id**:按名字筛在真 Emby 上是假的(实测 `Studios=<名字>`
	// 返回全库 1673 条),只有 `StudioIds=` 才精确命中。
	Studios []Named `json:"studios"`

	// 可选直连图片地址（UHD 等原生流媒体后端填充；Emby 留空，前端回落 /Items/{id}/Images/...）。
	PosterURL   string `json:"poster_url,omitempty"`
	BackdropURL string `json:"backdrop_url,omitempty"`
	LogoURL     string `json:"logo_url,omitempty"`
}

// Named 一个有 id 的名字(工作室、类型条目……)。
//
// ★ id 的类型**两家不一样**:Emby 给数字(实测 49567),Jellyfin 给 GUID 字符串。
// 所以对外一律转成字符串,别在这上面挑边。
type Named struct {
	Name string `json:"name"`
	ID   string `json:"id"`
}

// Page 一页结果(含总数)。
type Page struct {
	Items []Item `json:"items"`
	Total int64  `json:"total"`
}

// ---------------------------------------------------------------- 线上结构

type rawItem struct {
	ID             string         `json:"Id"`
	Name           *string        `json:"Name"`
	Type           *string        `json:"Type"`
	IsFolder       *bool          `json:"IsFolder"`
	CollectionType *string        `json:"CollectionType"`
	ImageTags      map[string]any `json:"ImageTags"`
	// ★ 背景图挂在**这个数组**里,不在 ImageTags 里(写成 ImageTags["Backdrop"] 恒 false)。
	//   只给 Hero 挑片用 —— 它不进 Item,所以不动对外的 JSON 形状。
	BackdropImageTags     []string          `json:"BackdropImageTags"`
	RunTimeTicks          *int64            `json:"RunTimeTicks"`
	UserData              *rawUserData      `json:"UserData"`
	SeriesName            *string           `json:"SeriesName"`
	IndexNumber           *int64            `json:"IndexNumber"`
	ParentIndexNumber     *int64            `json:"ParentIndexNumber"`
	MediaSources          []rawMediaSource  `json:"MediaSources"`
	Genres                []string          `json:"Genres"`
	ProductionYear        *int64            `json:"ProductionYear"`
	CommunityRating       *float64          `json:"CommunityRating"`
	ProviderIDs           map[string]string `json:"ProviderIds"`
	PresentationUniqueKey *string           `json:"PresentationUniqueKey"`
	Path                  *string           `json:"Path"`
	SeriesID              *string           `json:"SeriesId"`
	DateCreated           *string           `json:"DateCreated"`
	DateLastMediaAdded    *string           `json:"DateLastMediaAdded"`
	SortName              *string           `json:"SortName"`
	Tags                  []string          `json:"Tags"`
	Studios               []rawNamed        `json:"Studios"`
}

// rawNamed Emby 的 `{Name, Id}`。Id 收成 RawMessage 是因为**两家类型不同**:
// Emby 给数字、Jellyfin 给 GUID 字符串,声明成任何一种都会在另一家上解析失败,
// 而失败的表现是整个条目解析报错 —— 不是少一个字段。
type rawNamed struct {
	Name string          `json:"Name"`
	ID   json.RawMessage `json:"Id"`
}

// named 把 `{Name, Id}` 折成对外的形状,顺手把数字 id 和带引号的字符串 id 拉平。
func named(in []rawNamed) []Named {
	out := make([]Named, 0, len(in))
	for _, r := range in {
		if r.Name == "" {
			continue // 没名字的条目画出来是一个空 chip,点了还搜不出东西
		}
		out = append(out, Named{Name: r.Name, ID: strings.Trim(string(r.ID), `"`)})
	}
	return out
}

type rawUserData struct {
	PlaybackPositionTicks *int64 `json:"PlaybackPositionTicks"`
	Played                *bool  `json:"Played"`
	UnplayedItemCount     *int64 `json:"UnplayedItemCount"`
}

type rawMediaSource struct {
	ID           *string `json:"Id"`
	Name         *string `json:"Name"`
	Container    *string `json:"Container"`
	Size         *int64  `json:"Size"`
	Bitrate      *int64  `json:"Bitrate"`
	RunTimeTicks *int64  `json:"RunTimeTicks"`
	// 取流那条路要的两条地址。DirectStreamUrl 常常是**相对路径**,见 playback.go 的长注释。
	DirectStreamURL *string `json:"DirectStreamUrl"`
	// TranscodingURL 服务器给的转码地址。**我们从不用它**
	// (见 playback.go 的 ResolveStream:不做转码流)。留着只为了诊断时看得到
	// 「服务器到底想不想转码」。
	TranscodingURL *string          `json:"TranscodingUrl"`
	MediaStreams   []rawMediaStream `json:"MediaStreams"`
}

type rawMediaStream struct {
	Type    *string `json:"Type"`
	Codec   *string `json:"Codec"`
	Profile *string `json:"Profile"`
	// Title 是**压制组写在轨道里的那个名字**(「简体中文特效」「Signs & Songs」)。
	// DisplayTitle 是 Emby 自己拼的「语言 + 格式」,两者不是一回事 ——
	// 只透 DisplayTitle 的话界面上永远看不到轨道真名(用户 2026-09-07 点名)。
	Title         *string  `json:"Title"`
	DisplayTitle  *string  `json:"DisplayTitle"`
	Language      *string  `json:"Language"`
	Width         *int64   `json:"Width"`
	Height        *int64   `json:"Height"`
	Bitrate       *int64   `json:"BitRate"`
	Channels      *int64   `json:"Channels"`
	ChannelLayout *string  `json:"ChannelLayout"`
	FrameRate     *float64 `json:"AverageFrameRate"`
	VideoRange    *string  `json:"VideoRange"`
	// VideoRange 只有 SDR/HDR 两档,**分不出 DoVi 和 HDR10** —— 判杜比视界必须看这个
	// (取值 DOVI / HDR10 / HLG / HDR10Plus)。老服务器可能不发,故还要看 codec/profile 兜底。
	VideoRangeType *string `json:"VideoRangeType"`
	IsDefault      *bool   `json:"IsDefault"`
	Index          *int64  `json:"Index"`
	// 外挂字幕三件套。不解析这几个字段 = 分不出外挂和内封,
	// 也就永远拼不出取字幕的地址 —— 「外挂字幕不加载」的第一层根因。
	IsExternal  *bool   `json:"IsExternal"`
	DeliveryURL *string `json:"DeliveryUrl"`
}

type itemsResponse struct {
	Items            []rawItem `json:"Items"`
	TotalRecordCount *int64    `json:"TotalRecordCount"`
}

// nonEmpty 把空字符串折成 nil。
//
// ★ 这不是洁癖:Rust 版对 series_name / presentation_unique_key / path /
// series_id / date_updated / sort_name **都做了 `.filter(|s| !s.is_empty())`**。
// 少做一处,对账就会在那个字段上报 "" vs null 的差异 —— 而那个差异到了 UI 上
// 是「本该空着的地方显示了一个空标签」。
func nonEmpty(p *string) *string {
	if p == nil || *p == "" {
		return nil
	}
	return p
}

func fromRaw(r rawItem) Item {
	_, hasPrimary := r.ImageTags["Primary"]
	isFolder := (r.IsFolder != nil && *r.IsFolder) || r.CollectionType != nil

	// 主版本(第一个 MediaSource)的规格,只为分集卡那行小字;没请求 Fields 时全 nil。
	var ms *rawMediaSource
	if len(r.MediaSources) > 0 {
		ms = &r.MediaSources[0]
	}
	var videoHeight, bitrate, sizeBytes *int64
	var videoRange *string
	if ms != nil {
		bitrate, sizeBytes = ms.Bitrate, ms.Size
		for i := range ms.MediaStreams {
			s := ms.MediaStreams[i]
			if s.Type != nil && *s.Type == "Video" {
				videoHeight = s.Height
				videoRange = rangeLabel(s)
				break
			}
		}
	}

	var resumeTicks int64
	var played bool
	var unplayed int64
	if r.UserData != nil {
		if r.UserData.PlaybackPositionTicks != nil {
			resumeTicks = *r.UserData.PlaybackPositionTicks
		}
		if r.UserData.Played != nil {
			played = *r.UserData.Played
		}
		if r.UserData.UnplayedItemCount != nil {
			unplayed = *r.UserData.UnplayedItemCount
		}
	}

	str := func(p *string) string {
		if p == nil {
			return ""
		}
		return *p
	}
	i64 := func(p *int64) int64 {
		if p == nil {
			return 0
		}
		return *p
	}

	// ★ Rust 原文:`r.date_last_media_added.or(r.date_created).filter(|s| !s.is_empty())`
	//
	// `Option::or` 只在 **None** 时取后者 —— `Some("")` 会让它直接短路,
	// **不回退到 DateCreated**,再被 filter 折成 None。
	// 我第一版写成了「空串也回退」,差分对账当场抓到:
	//   [0].date_updated 值不同:期望 null,实得 "2024-01-01T00:00:00Z"
	// 这条差异在 UI 上是「本该没有更新时间的条目显示了入库时间」,排序会跟着错。
	// **黄金实现里看起来像 bug 的地方也不许顺手改** —— 那会破坏对账基准。
	dateUpdated := r.DateLastMediaAdded
	if dateUpdated == nil {
		dateUpdated = r.DateCreated
	}

	genres := r.Genres
	if genres == nil {
		genres = []string{}
	}
	tags := r.Tags
	if tags == nil {
		// null 和空数组对前端是两件事:null 会让 `.length` 那一行整个炸掉
		tags = []string{}
	}
	providers := r.ProviderIDs
	if providers == nil {
		providers = map[string]string{}
	}

	return Item{
		ID:                    r.ID,
		Name:                  str(r.Name),
		Type:                  str(r.Type),
		IsFolder:              isFolder,
		HasPrimary:            hasPrimary,
		RuntimeSecs:           float64(i64(r.RunTimeTicks)) / 1e7,
		ResumeSecs:            float64(resumeTicks) / 1e7,
		SeriesName:            nonEmpty(r.SeriesName),
		EpisodeNo:             r.IndexNumber,
		SeasonNo:              r.ParentIndexNumber,
		VideoHeight:           videoHeight,
		Bitrate:               bitrate,
		SizeBytes:             sizeBytes,
		VideoRange:            videoRange,
		Played:                played,
		UnplayedItemCount:     unplayed,
		Genres:                genres,
		Year:                  r.ProductionYear,
		Rating:                r.CommunityRating,
		ProviderIDs:           providers,
		PresentationUniqueKey: nonEmpty(r.PresentationUniqueKey),
		Path:                  nonEmpty(r.Path),
		SeriesID:              nonEmpty(r.SeriesID),
		DateUpdated:           nonEmpty(dateUpdated),
		SortName:              nonEmpty(r.SortName),
		Tags:                  tags,
		Studios:               named(r.Studios),
	}
}

// ---------------------------------------------------------------- 出网

// Client 出网口。UA 走「Emby 道」(SPEC §14.1 三条 UA 道,不许合并)。
type Client struct {
	HTTP *http.Client
	UA   string
	// Version 只给 X-Emby-Authorization 的 Version 字段用(UA 是另一条道,别复用)
	Version string
}

// NewClient 造一个默认客户端。
//
// ★ 超时是**空闲超时**不是整体超时(SPEC §14.1)—— 慢链路上拉一个大响应
// 合法地要几十秒,整体超时会把正常请求掐掉。这里先用整体超时占位,
// 空闲超时要在 net 层实现(TODO C33)。
func NewClient(version string) *Client {
	return &Client{
		// ★ Transport 按 host 决定要不要放行自签名证书(见 net/tlspolicy)。
		//   用默认 Transport 的话,用户勾了「允许自签名」也连不上自建服务器 ——
		//   而报出来的是一句看不懂的 x509 英文。
		HTTP:    &http.Client{Timeout: 60 * time.Second, Transport: tlspolicy.Transport()},
		UA:      "LinPlayer/" + version,
		Version: version,
	}
}

// fetchPage 取一页(含总数)。**所有 {Items} 包裹的列表端点都从这里过。**
func (c *Client) fetchPage(ctx context.Context, s *Session, u string) (*Page, error) {
	b, err := c.getBytes(ctx, s, u)
	if err != nil {
		return nil, err
	}
	var data itemsResponse
	if err := json.Unmarshal(b, &data); err != nil {
		return nil, fmt.Errorf("解析失败: %w", err)
	}
	items := make([]Item, 0, len(data.Items))
	for _, r := range data.Items {
		items = append(items, fromRaw(r))
	}
	total := int64(len(items))
	if data.TotalRecordCount != nil {
		// 端点没给 TotalRecordCount 时退回本页条数,别让前端看到 0。
		total = *data.TotalRecordCount
	}
	return &Page{Items: items, Total: total}, nil
}

// Views 列出用户可见的全部媒体库。
//
// ★★ **这里故意不过滤屏蔽名单。**
//
// 屏蔽名单在 fetchItems 那条路上生效(继续观看/搜索/推荐…),**媒体库网格不走那条**:
// 被屏蔽的卡片必须留在媒体库里,否则用户点错一次就再也找不到那部剧去解除屏蔽了。
// 这条在 Rust 版是一个带长注释的断言(`emby.rs` 的 views 测试),别在移植时「顺手修好」。
func (c *Client) Views(ctx context.Context, s *Session) ([]Item, error) {
	if p := BackendForSession(s); p != nil {
		return p.Views(ctx, s)
	}
	u := fmt.Sprintf("%s/Users/%s/Views", s.Server, url.PathEscape(s.UserID))
	p, err := c.fetchPage(ctx, s, u)
	if err != nil {
		return nil, err
	}
	return p.Items, nil
}
