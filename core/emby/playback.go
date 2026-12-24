package emby

// 取流:把一个条目变成一条 mpv 打得开的地址。
//
// **这条链路上每一处怪写法都对应一个真故障**,注释是从 Rust 侧逐字搬来的。

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"

	"linplayer/core/bus"
)

// ExternalSub 一条外挂字幕的挂载信息。
//
// ★ 这些**不在容器里**,mpv 拿到视频 URL 后 track-list 里根本看不到它们,
// 必须播放器起来后逐条 sub-add。
type ExternalSub struct {
	URL       string  `json:"url"`
	Title     string  `json:"title"`
	Lang      *string `json:"lang"`
	IsDefault bool    `json:"is_default"`
}

// EmbeddedSub 容器内封字幕轨元信息，供 AI 字幕翻译与导出时按容器流序号对号入座。
type EmbeddedSub struct {
	Index       int64   `json:"index"`
	Codec       string  `json:"codec"`
	Title       string  `json:"title"`
	Lang        *string `json:"lang"`
	DeliveryURL string  `json:"delivery_url"` // Emby 服务端导出地址（已含 api_key）
	IsText      bool    `json:"is_text"`
	IsBitmap    bool    `json:"is_bitmap"`
}

// PlaybackTarget 一次播放会话的目标 + 上报三件套共享的 id。
//
// ★ PlaySessionID **必须贯穿 start/progress/stopped 三次上报** ——
// 不贯穿的表现是「看一半退出,续播进度不落地」。
type PlaybackTarget struct {
	URL           string            `json:"url"`
	ItemID        string            `json:"item_id"`
	MediaSourceID string            `json:"media_source_id"`
	PlaySessionID string            `json:"play_session_id"`
	PlayMethod    string            `json:"play_method"` // "DirectStream" | "Transcode"
	IsDolbyVision bool              `json:"is_dolby_vision"`
	SourceName    string            `json:"-"` // 媒体源发布名/文件名，供 Go 侧 Emby 规范字幕导出命名
	ExternalSubs  []ExternalSub     `json:"external_subs"`
	EmbeddedSubs  []EmbeddedSub     `json:"-"` // 供 Go 侧内封字幕提取使用，不改变 resolveStream 对外 JSON 契约
	Headers       map[string]string `json:"headers,omitempty"`
	UHDItemType   string            `json:"uhd_item_type,omitempty"`
	UHDAssetID    string            `json:"uhd_asset_id,omitempty"`
}

// deviceProfile 是发给 PlaybackInfo 的宽松档案:声明啥都能直连,促使服务器返回 DirectStreamUrl。
//
// ★★ SubtitleProfiles **绝不能是空表**。空表 = 告诉服务器「本客户端一种字幕都不支持」,
// 服务器于是把 DeliveryMethod 判成 Encode/Drop 且**不发 DeliveryUrl**,
// 外挂字幕从源头就被掐死 —— 这是「外挂字幕不加载」的第一层根因。
var deviceProfile = map[string]any{
	"DeviceProfile": map[string]any{
		"MaxStreamingBitrate": 120000000,
		"MaxStaticBitrate":    100000000,
		"DirectPlayProfiles":  []any{map[string]string{"Type": "Video"}, map[string]string{"Type": "Audio"}},
		"TranscodingProfiles": []any{},
		"ContainerProfiles":   []any{},
		"CodecProfiles":       []any{},
		"SubtitleProfiles": []any{
			map[string]string{"Format": "srt", "Method": "External"},
			map[string]string{"Format": "subrip", "Method": "External"},
			map[string]string{"Format": "ass", "Method": "External"},
			map[string]string{"Format": "ssa", "Method": "External"},
			map[string]string{"Format": "vtt", "Method": "External"},
			map[string]string{"Format": "webvtt", "Method": "External"},
			map[string]string{"Format": "sub", "Method": "External"},
			map[string]string{"Format": "idx", "Method": "External"},
			map[string]string{"Format": "smi", "Method": "External"},
			/* ☠ 图形字幕的格式名**各家 fork 写法不一**(`pgssub` / `pgs` /
			   `hdmv_pgs_subtitle`)。漏掉一个写法的后果不是「这条字幕没声明」,
			   而是服务器把整条轨判成 Encode —— 它要转码才给,而我们不走转码流,
			   表现就是「这个片子的 PGS 字幕整条不见了」,且一声不吭。
			   多声明几种不会有副作用:服务器只认得其中一个。 */
			map[string]string{"Format": "pgssub", "Method": "Embed"},
			map[string]string{"Format": "pgs", "Method": "Embed"},
			map[string]string{"Format": "hdmv_pgs_subtitle", "Method": "Embed"},
			map[string]string{"Format": "dvdsub", "Method": "Embed"},
			map[string]string{"Format": "dvbsub", "Method": "Embed"},
			map[string]string{"Format": "vobsub", "Method": "Embed"},
		},
	},
}

// ResolveStream 解析播放地址:POST PlaybackInfo → 用服务器给的 DirectStreamUrl。
// ★ **不用 TranscodingUrl** —— 本项目不做转码流,理由写在下面那个 switch 上。
//
// mediaSourceID 选哪个版本。空 = 服务器返回的第一条(或版本正则命中的那条)。
// ★ **指定了却找不到就报错,不静默回落第一条** —— 那会让用户以为在看 4K,
// 实际放的是 1080p,且毫无提示。
//
// versionRegex 只在 mediaSourceID 为空 —— 也就是用户**没有手动指定版本**时才参与。
// 手动选的永远优先。
func (c *Client) ResolveStream(ctx context.Context, s *Session, itemID, mediaSourceID, versionRegex string) (*PlaybackTarget, error) {
	if p := BackendForSession(s); p != nil {
		return p.ResolveStream(ctx, s, itemID, mediaSourceID, versionRegex)
	}
	u := fmt.Sprintf("%s/Items/%s/PlaybackInfo?UserId=%s",
		s.Server, url.PathEscape(itemID), url.QueryEscape(s.UserID))
	body, _ := json.Marshal(deviceProfile)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, bytes.NewReader(body))
	if err != nil {
		return nil, fmt.Errorf("请求构造失败: %w", err)
	}
	req.Header.Set("X-Emby-Token", s.Token)
	req.Header.Set("X-Emby-Authorization", c.authHeader(s.DeviceID))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("User-Agent", c.UA)
	resp, err := c.do(req, s.Server)
	if err != nil {
		if StatusOf(err) != 0 {
			return nil, err
		}
		return nil, fmt.Errorf("PlaybackInfo 网络错误: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, &StatusError{Status: resp.StatusCode, What: "取播放流"}
	}
	var info struct {
		MediaSources  []rawMediaSource `json:"MediaSources"`
		PlaySessionID *string          `json:"PlaySessionId"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&info); err != nil {
		return nil, fmt.Errorf("PlaybackInfo 解析失败: %w", err)
	}

	// 服务器发的 PlaySessionId 优先;缺则本地兜底生成(但同一次播放内保持一致)
	psid := ""
	if info.PlaySessionID != nil {
		psid = *info.PlaySessionID
	}
	if psid == "" {
		psid = s.DeviceID + "-" + itemID
	}

	ms, err := pickSource(info.MediaSources, mediaSourceID, versionRegex)
	if err != nil {
		return nil, err
	}
	msID := deref(ms.ID)

	target := &PlaybackTarget{
		ItemID: itemID, MediaSourceID: msID, PlaySessionID: psid,
		// 取流这一跳顺手把 DV 判了 —— MediaStreams 就在同一份响应里,不用再打一次服务器。
		// ★ 在这里算而不是丢给调用方:PlaybackInfo 的 MediaStreams 只有这条路上拿得到,
		//   调用方手里的版本列表是**另一次请求**,两边可能选的不是同一个版本。
		IsDolbyVision: hasDolbyVision(ms),
		SourceName:    deref(ms.Name),
		ExternalSubs:  externalSubs(s, ms, itemID, msID),
		EmbeddedSubs:  embeddedSubs(s, ms, itemID, msID),
	}

	/* ★★ **永远不走转码流**。用户 2026-09-03 定的口径:
	   「我们不做转码流 也不会去请求转码流」。

	   这不只是口味。转码 URL 是**分段流**,套不了字节代理 —— 一旦落到那条分支:
	     预热作废、多线程加载作废、**进度条缩略图整个不可用**
	     (localSource 拿不到本地字节,直接返回 none)。而且一条错都不报。

	   没有 DirectStreamUrl 就直拼 `static=true` 的原流 —— 就是下面那个兜底分支。
	   服务器真放不了时宁可报错,也不静默降级成转码。 */
	switch {
	case nonEmpty(ms.DirectStreamURL) != nil:
		target.URL = absURL(s, c.seekablePath(ctx, s, *ms.DirectStreamURL))
		target.PlayMethod = "DirectStream"
	default:
		// 兜底:用真实 mediaSourceId + container 直拼
		ext := streamExt(deref(ms.Container))
		rel := fmt.Sprintf("/Videos/%s/stream%s?static=true&mediaSourceId=%s&api_key=%s",
			url.PathEscape(itemID), ext, url.QueryEscape(msID), url.QueryEscape(s.Token))
		if !serverHasEmbySuffix(s.Server) {
			rangePrefixMu.Lock()
			cachedPre := rangePrefix[s.Server]
			rangePrefixMu.Unlock()
			if cachedPre == "/emby" {
				if alt, ok := embyPrefixedForServer(s.Server, rel); ok {
					rel = alt
				}
			}
		}
		target.URL = absURL(s, rel)
		target.PlayMethod = "DirectStream"
	}
	return target, nil
}

// pickSource 挑版本。手动指定优先,其次版本正则,再其次第一条。
func pickSource(all []rawMediaSource, want, versionRegex string) (rawMediaSource, error) {
	if want != "" {
		for _, m := range all {
			if deref(m.ID) == want {
				return m, nil
			}
		}
		// ★ 找不到就报错。静默回落第一条 = 用户以为在看 4K,实际放的是 1080p。
		return rawMediaSource{}, fmt.Errorf("该条目没有版本 %s(服务器可能已改动媒体源)", want)
	}
	if len(all) == 0 {
		return rawMediaSource{}, fmt.Errorf("该条目无可播放源")
	}
	texts := make([]string, 0, len(all))
	for _, m := range all {
		texts = append(texts, sourceMatchText(m))
	}
	idx := pickIndex(texts, versionRegex)
	if idx < 0 {
		idx = 0 // 没命中 / 没设 → 第一条(服务器顺序,旧行为)
	}
	return all[idx], nil
}

func hasDolbyVision(ms rawMediaSource) bool {
	for _, st := range ms.MediaStreams {
		if deref(st.Type) != "Video" {
			continue
		}
		rt := strings.ToLower(deref(st.VideoRangeType))
		codec := strings.ToLower(deref(st.Codec))
		profile := strings.ToLower(deref(st.Profile))
		if strings.Contains(rt, "dovi") || strings.Contains(rt, "dolby") ||
			strings.Contains(codec, "dvhe") || strings.Contains(codec, "dvh1") ||
			strings.Contains(codec, "dav1") || strings.Contains(profile, "dolby vision") {
			return true
		}
	}
	return false
}

// externalSubs 外挂字幕:优先用服务器给的 DeliveryUrl,没有就按 index 拼标准路由。
func externalSubs(s *Session, ms rawMediaSource, itemID, msID string) []ExternalSub {
	out := []ExternalSub{}
	for _, st := range ms.MediaStreams {
		if deref(st.Type) != "Subtitle" || !derefB(st.IsExternal) || st.Index == nil {
			continue
		}
		index := *st.Index
		codec := strings.ToLower(deref(st.Codec))
		if codec == "" {
			codec = "srt"
		}
		// pgs/dvdsub 是**图形**字幕,外挂形态少见且 mpv 挂载后多半不可用,跳过
		switch codec {
		case "pgssub", "pgs", "dvdsub", "dvbsub":
			continue
		}
		// Emby 的 Stream.{ext} 里 ext 用的是**封装名**:subrip 要写成 srt
		ext := codec
		switch codec {
		case "subrip":
			ext = "srt"
		case "webvtt":
			ext = "vtt"
		}
		u := ""
		if d := nonEmpty(st.DeliveryURL); d != nil {
			u = absURL(s, *d)
		} else {
			u = s.Server + subtitlePath(itemID, msID, index, ext, s.Token)
		}
		title := ""
		if v := nonEmpty(st.DisplayTitle); v != nil {
			title = *v
		} else if v := nonEmpty(st.Language); v != nil {
			title = *v
		} else {
			title = fmt.Sprintf("外挂字幕 %d", index)
		}
		out = append(out, ExternalSub{
			URL: u, Title: title, Lang: nonEmpty(st.Language), IsDefault: derefB(st.IsDefault),
		})
	}
	return out
}

// embeddedSubs 提取容器内封字幕轨信息（!IsExternal && Type=="Subtitle"）。
// 文本轨按 Emby REST 规范构造导出地址（优先 DeliveryUrl，否则 /Videos/{id}/{msId}/Subtitles/{index}/0/Stream.{ext}）；
// 图形轨（PGS/DVDSub/VobSub）标记 IsBitmap=true，供上层明确拦截提示。
func embeddedSubs(s *Session, ms rawMediaSource, itemID, msID string) []EmbeddedSub {
	out := []EmbeddedSub{}
	for _, st := range ms.MediaStreams {
		if deref(st.Type) != "Subtitle" || derefB(st.IsExternal) || st.Index == nil {
			continue
		}
		index := *st.Index
		codec := strings.ToLower(strings.TrimSpace(deref(st.Codec)))
		isBitmap := isBitmapSubCodec(codec)
		isText := !isBitmap

		ext := "srt"
		switch codec {
		case "ass", "ssa":
			ext = "ass"
		case "webvtt", "vtt":
			ext = "vtt"
		case "subrip", "srt", "mov_text", "tx3g", "text", "utf8", "":
			ext = "srt"
		}

		u := ""
		if isText {
			if d := nonEmpty(st.DeliveryURL); d != nil {
				u = absURL(s, *d)
			} else {
				u = s.Server + subtitlePath(itemID, msID, index, ext, s.Token)
			}
		}
		title := ""
		if v := nonEmpty(st.Title); v != nil {
			title = *v
		} else if v := nonEmpty(st.DisplayTitle); v != nil {
			title = *v
		} else if v := nonEmpty(st.Language); v != nil {
			title = *v
		} else {
			title = fmt.Sprintf("内封字幕 %d", index)
		}
		out = append(out, EmbeddedSub{
			Index:       index,
			Codec:       codec,
			Title:       title,
			Lang:        nonEmpty(st.Language),
			DeliveryURL: u,
			IsText:      isText,
			IsBitmap:    isBitmap,
		})
	}
	return out
}

func isBitmapSubCodec(codec string) bool {
	c := strings.ToLower(strings.TrimSpace(codec))
	switch c {
	case "pgs", "pgssub", "hdmv_pgs_subtitle", "dvdsub", "dvd_subtitle", "dvbsub", "dvb_subtitle", "vobsub", "xsub":
		return true
	}
	return strings.Contains(c, "pgs") || strings.Contains(c, "dvdsub") || strings.Contains(c, "vobsub")
}

// subtitlePath 服务器不给 DeliveryUrl 时自己拼的取字幕路径(相对路径,不含 host)。
//
// ★ 格式必须和 Emby 自己发的 DeliveryUrl **一模一样**。
func subtitlePath(itemID, mediaSourceID string, index int64, ext, token string) string {
	return fmt.Sprintf("/Videos/%s/%s/Subtitles/%d/0/Stream.%s?api_key=%s",
		itemID, mediaSourceID, index, ext, token)
}

// streamExt 从 MediaSource.Container 提取单个干净的扩展名（如 ".mkv" / ".mp4"）。
// ffprobe / 部分 Emby fork 会返回逗号分隔的格式族（如 "mov,mp4,m4a,3gp,3g2,mj2" 或 "matroska,webm"），
// 直接拼进 URL 路径会被部分反代判成 404。
func streamExt(container string) string {
	ct := strings.TrimSpace(container)
	if ct == "" {
		return ""
	}
	if !strings.Contains(ct, ",") {
		return "." + strings.TrimPrefix(ct, ".")
	}
	parts := strings.Split(ct, ",")
	first := ""
	fallback := ""
	for _, p := range parts {
		p = strings.TrimSpace(strings.TrimPrefix(p, "."))
		if p == "" {
			continue
		}
		if first == "" {
			first = p
		}
		switch strings.ToLower(p) {
		case "mp4":
			return ".mp4"
		case "mkv", "matroska":
			return ".mkv"
		case "ts", "webm", "flv", "avi", "mov":
			if fallback == "" {
				fallback = strings.ToLower(p)
			}
		}
	}
	if fallback != "" {
		return "." + fallback
	}
	if first == "" {
		return ""
	}
	return "." + first
}

// absURL 补全 server 前缀与 api_key。
// 当 s.Server 带反代子路径(如 /emby、/media 或 /1111/emby)且 path 已以该子路径或尾部 /emby 开头时,
// 自动去重避免出现 /emby/emby/...、/media/media/... 或 /1111/emby/emby/...。
func absURL(s *Session, path string) string {
	u := path
	lpRaw := strings.ToLower(path)
	if !strings.HasPrefix(lpRaw, "http://") && !strings.HasPrefix(lpRaw, "https://") {
		if !strings.HasPrefix(path, "/") {
			path = "/" + path
		}
		base := strings.TrimRight(s.Server, "/")
		origin := base
		basePath := ""
		if parsed, err := url.Parse(base); err == nil && parsed.Scheme != "" && parsed.Host != "" {
			origin = parsed.Scheme + "://" + parsed.Host
			basePath = strings.TrimRight(parsed.Path, "/")
		}
		lp := strings.ToLower(path)
		lb := strings.ToLower(basePath)
		switch {
		case basePath != "" && (lp == lb || strings.HasPrefix(lp, lb+"/") || strings.HasPrefix(lp, lb+"?")):
			u = origin + path
		case strings.HasSuffix(lb, "/emby") && (lp == "/emby" || strings.HasPrefix(lp, "/emby/") || strings.HasPrefix(lp, "/emby?")):
			// 例: s.Server="https://h/1111/emby", path="/emby/videos/..." -> "https://h/1111/emby/videos/..."
			u = base[:len(base)-len("/emby")] + path
		default:
			u = base + path
		}
	}
	if !strings.Contains(strings.ToLower(u), "api_key=") {
		if strings.Contains(u, "?") {
			u += "&"
		} else {
			u += "?"
		}
		u += "api_key=" + s.Token
	}
	return u
}

/* ---------- 直连地址必须**实测支持 Range** ----------

   ★ 2026-07-27 用户报「跳到缓存条没缓存到的地方,画面和进度条一起卡死,别的播放器都正常」。
     根因:PlaybackInfo 给的 DirectStreamUrl 是**相对路径**,我们把它拼在服务器根上。
     Emby 本体在根和 `/emby/` 两个前缀上都提供 API,所以我们整套接口一直工作正常 ——
     但用户那两台服务器前面挂了反代,**只有 `/emby/` 那条路由正确处理 Range**:
     根路径下的同一个地址收到 `Range:` 也回 200 OK + 完整 Content-Length。

         GET /videos/…/original.mkv       Range: bytes=1000000-1000099  -> 200(整个文件)
         GET /emby/videos/…/original.mkv  Range: bytes=1000000-1000099  -> 206

     ffmpeg 拿不到 206 就只能从当前位置**顺读丢弃**到目标字节 —— 往前跳 9 分钟就是 370MB。
     别的播放器没事,是因为它们按 Emby 惯例把相对地址拼在 `/emby` API 根上。

   ★ **不写死前缀,而是各发一次 `Range: bytes=0-0` 实测**。写死 `/emby` 会在
     Jellyfin(没有这个前缀)和带 base path 的部署上把好地址改坏;而「哪个前缀能 Range」
     恰恰是我们唯一在乎的性质,直接测它最省事也最准。
     每台服务器每次运行只探一次,结果缓存。 */

var (
	rangePrefixMu sync.Mutex
	rangePrefix   = map[string]string{} // 服务器地址 -> 该用的路径前缀("" 或 "/emby")
)

// ResetRangePrefixCache 清掉探测缓存。**只给测试用。**
func ResetRangePrefixCache() {
	rangePrefixMu.Lock()
	defer rangePrefixMu.Unlock()
	rangePrefix = map[string]string{}
}

// serverHasEmbySuffix 判断服务器基地址的 path 是否已以 /emby 结尾(忽略大小写)。
func serverHasEmbySuffix(server string) bool {
	u, err := url.Parse(strings.TrimRight(strings.TrimSpace(server), "/"))
	if err != nil {
		return false
	}
	p := strings.ToLower(strings.TrimRight(u.Path, "/"))
	return p == "/emby" || strings.HasSuffix(p, "/emby")
}

// embyPrefixed 生成 `/emby` 前缀的候选路径。已经带前缀、或本来就是绝对地址 = 没有第二个候选。
func embyPrefixed(path string) (string, bool) {
	lp := strings.ToLower(path)
	if strings.HasPrefix(lp, "http://") || strings.HasPrefix(lp, "https://") ||
		strings.HasPrefix(lp, "/emby/") || lp == "/emby" || strings.HasPrefix(lp, "/emby?") {
		return "", false
	}
	if strings.HasPrefix(path, "/") {
		return "/emby" + path, true
	}
	return "/emby/" + path, true
}

// embyPrefixedForServer 在考虑 s.Server 反代子路径的前提下生成 `/emby` 候选路径。
//
// 例: s.Server="https://h/1111"
//   - path="/1111/videos/1/original.mkv"      -> "/1111/emby/videos/1/original.mkv", true (避免拼出 /1111/emby/1111/...)
//   - path="/1111/emby/videos/1/original.mkv" -> "", false (已经含 /emby)
//   - path="/videos/1/original.mkv"           -> "/emby/videos/1/original.mkv", true
func embyPrefixedForServer(server, path string) (string, bool) {
	lpRaw := strings.ToLower(path)
	if strings.HasPrefix(lpRaw, "http://") || strings.HasPrefix(lpRaw, "https://") {
		return "", false
	}
	normPath := path
	if !strings.HasPrefix(normPath, "/") {
		normPath = "/" + normPath
	}
	basePath := ""
	if parsed, err := url.Parse(strings.TrimRight(strings.TrimSpace(server), "/")); err == nil {
		basePath = strings.TrimRight(parsed.Path, "/")
	}
	if basePath != "" {
		lp := strings.ToLower(normPath)
		lb := strings.ToLower(basePath)
		if strings.HasPrefix(lp, lb+"/") {
			rest := normPath[len(basePath):]
			lr := strings.ToLower(rest)
			if lr == "/emby" || strings.HasPrefix(lr, "/emby/") || strings.HasPrefix(lr, "/emby?") {
				return "", false
			}
			return normPath[:len(basePath)] + "/emby" + rest, true
		}
	}
	return embyPrefixed(path)
}

// choosePrefix 两次探测结果 -> 该用哪个前缀。
//
// ★ 原地址能 Range 就**别动**(最少惊讶);都不行也保持原样 ——
// 那时换前缀只是换一种坏法。
func choosePrefix(plainOK, embyOK bool) string {
	if plainOK || !embyOK {
		return ""
	}
	return "/emby"
}

// choosePrefixStatus 综合两次探测的 HTTP 状态码决定前缀与是否可缓存:
//   - plain=206 -> "" (可缓存)
//   - emby=206 -> "/emby" (可缓存)
//   - plain 非 2xx(如 404)/网络错误 而 emby=2xx -> "/emby" (可缓存)
//   - plain=2xx(如 200) 且 emby!=206 -> "" (可缓存)
//   - 两者均失败或非 2xx -> "" (不缓存，避免单条坏片或瞬时抖动永久钉死缓存)
func choosePrefixStatus(plainStatus int, plainErr error, embyStatus int, embyErr error) (prefix string, cacheable bool) {
	plain2xx := plainErr == nil && plainStatus >= 200 && plainStatus < 300
	emby2xx := embyErr == nil && embyStatus >= 200 && embyStatus < 300
	if plainErr == nil && plainStatus == http.StatusPartialContent {
		return "", true
	}
	if embyErr == nil && embyStatus == http.StatusPartialContent {
		return "/emby", true
	}
	if !plain2xx && emby2xx {
		return "/emby", true
	}
	if plain2xx {
		return "", true
	}
	return "", false
}

// probeRangeStatus 对候选流地址发一次 `Range: bytes=0-0` 探测，返回 HTTP 状态码。
func (c *Client) probeRangeStatus(ctx context.Context, u string) (int, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return 0, err
	}
	// bytes=0-0 = 只要一个字节,探测代价可以忽略
	req.Header.Set("Range", "bytes=0-0")
	req.Header.Set("User-Agent", c.UA)
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	return resp.StatusCode, nil
}

// supportsRange 这个地址收到 Range 会不会老老实实回 206。
func (c *Client) supportsRange(ctx context.Context, u string) bool {
	status, err := c.probeRangeStatus(ctx, u)
	return err == nil && status == http.StatusPartialContent
}

// redactStreamPathForLog 脱敏日志路径：仅保留 path 部分（去 host 与 query 参数，绝不泄露域名/token）。
func redactStreamPathForLog(raw string) string {
	u, err := url.Parse(raw)
	if err != nil {
		return "<invalid-path>"
	}
	p := u.Path
	if p == "" {
		return "/"
	}
	return p
}

// seekablePath 把相对播放路径换成「实测支持 Range / 可达」的那一条。
//
// ★ 失败一律回原样 —— 探测本身**绝不能挡住起播**
// (网络抖一下就播不了,比跳转慢严重得多)。
func (c *Client) seekablePath(ctx context.Context, s *Session, path string) string {
	// s.Server 的 path 已经以 /emby 结尾时,不再盲目再套一层 /emby 前缀。
	if serverHasEmbySuffix(s.Server) {
		return path
	}
	alt, ok := embyPrefixedForServer(s.Server, path)
	if !ok {
		return path
	}
	rangePrefixMu.Lock()
	p, cached := rangePrefix[s.Server]
	rangePrefixMu.Unlock()
	if cached {
		if p == "" {
			return path
		}
		return alt
	}

	plainStatus, plainErr := c.probeRangeStatus(ctx, absURL(s, path))
	var embyStatus int
	var embyErr error
	// 原地址已明确返回 206 时别白探第二次
	if !(plainErr == nil && plainStatus == http.StatusPartialContent) {
		embyStatus, embyErr = c.probeRangeStatus(ctx, absURL(s, alt))
	}
	pre, cacheable := choosePrefixStatus(plainStatus, plainErr, embyStatus, embyErr)

	if cacheable {
		rangePrefixMu.Lock()
		rangePrefix[s.Server] = pre
		rangePrefixMu.Unlock()
		if pre == "/emby" {
			bus.Logf("info", "直连流自动补全 /emby 前缀: plain=%d emby=%d path=%s",
				plainStatus, embyStatus, redactStreamPathForLog(path))
		}
	} else {
		bus.Logf("warn", "直连流探测均异常(保留原路径起播): plain=%d emby=%d path=%s",
			plainStatus, embyStatus, redactStreamPathForLog(path))
	}
	if pre == "" {
		return path
	}
	return alt
}
