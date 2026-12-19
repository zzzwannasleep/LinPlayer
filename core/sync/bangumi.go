package sync

// Bangumi:授权 / 个人令牌登录 / 在看状态 / 单集打勾 / 放送表。
//

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/fsx"
	"linplayer/core/httpx"
	"linplayer/core/paths"
)

// bangumiRedirectURI OAuth 回调地址。
//
// ★ 它落在**我们自己的中转**上,所以和代理地址一样是编译期注入的,源码里不留。
var (
	bangumiRedirectURI string
	// bangumiRefreshMu 串行化 Bangumi OAuth 令牌刷新，防止多协程同时消费同一个 refresh_token。
	bangumiRefreshMu sync.Mutex
)

// BangumiRedirectURI 默认回调地址。空 = 这个构建没配(授权码流不可用,个人令牌流照常)。
func BangumiRedirectURI() string { return strings.TrimSpace(bangumiRedirectURI) }

// BangumiAuthorizeURL 构造授权页 URL(用户浏览器打开授权,拿回 code 粘贴)。
//
// ★★ 授权页在 **bgm.tv 主站**,不在 api.bgm.tv —— API 切到官方之后,
// 授权必须独立指到 OAuth 主站,否则 /oauth/authorize 打到 api 子域直接 404。
func BangumiAuthorizeURL(redirectURI string) string {
	if redirectURI == "" {
		redirectURI = BangumiRedirectURI()
	}
	return fmt.Sprintf("%s/oauth/authorize?client_id=%s&response_type=code&redirect_uri=%s",
		BangumiOAuthOfficial, url.QueryEscape(BangumiAppID()), url.QueryEscape(redirectURI))
}

// BangumiExchangeCode 用授权码换令牌(走代理)。
func BangumiExchangeCode(ctx context.Context, code, redirectURI string) (*Account, error) {
	if redirectURI == "" {
		redirectURI = BangumiRedirectURI()
	}
	st, b, err := postProxy(ctx, "/bangumi/token", map[string]string{
		"code": strings.TrimSpace(code), "redirect_uri": redirectURI,
	})
	if err != nil {
		return nil, err
	}
	if st < 200 || st >= 300 {
		return nil, fmt.Errorf("Bangumi 令牌交换失败: HTTP %d", st)
	}
	var tok map[string]any
	if json.Unmarshal(b, &tok) != nil {
		return nil, fmt.Errorf("Bangumi 返回的不是 JSON")
	}
	return bangumiAccountFromToken(ctx, tok, nil), nil
}

// BangumiLoginWithToken 用**个人访问令牌**登录。
//
// 与授权码流的区别:没有 refresh_token,过期时间由 Bangumi 侧决定(通常一年),
// 客户端不做刷新 —— 过期后用户重新生成一个粘进来即可。
//
// ★ 好处是**完全不经代理**:代理挂了 / 共享密钥轮换了,这条路照样能登。
func BangumiLoginWithToken(ctx context.Context, token string) (*Account, error) {
	token = strings.TrimSpace(token)
	if token == "" {
		return nil, fmt.Errorf("请填写 Access Token")
	}
	// ★ 立刻打一次 /v0/me 验一下令牌真的有效,别把一个废令牌存进配置里 ——
	//   存了的话设置页显示「已连接」,而每次同步都静默失败。
	name, uid := bangumiProfile(ctx, token)
	if name == "" && uid == "" {
		return nil, fmt.Errorf("Access Token 无效或已过期(Bangumi 没有返回用户信息)")
	}
	a := &Account{Service: "bangumi", AccessToken: token}
	if name != "" {
		a.Username = &name
	}
	if uid != "" {
		a.UserID = &uid
	}
	return a, nil // ExpiresAt 留空:不主动过期;真过期了 API 会 401,用户重新贴一个
}

// BangumiRefresh 刷新令牌(走代理)。失败返回 nil。
func BangumiRefresh(ctx context.Context, a *Account) *Account {
	if a == nil || a.RefreshToken == nil || *a.RefreshToken == "" {
		return nil
	}
	st, b, err := postProxy(ctx, "/bangumi/refresh", map[string]string{
		"refresh_token": *a.RefreshToken, "redirect_uri": BangumiRedirectURI(),
	})
	if err != nil || st < 200 || st >= 300 {
		return nil
	}
	var tok map[string]any
	if json.Unmarshal(b, &tok) != nil {
		return nil
	}
	return bangumiAccountFromToken(ctx, tok, a)
}

// BangumiEnsureValid 确保令牌有效。
// 带单飞互斥锁与二次检查，防止并发请求重复刷新。
func BangumiEnsureValid(ctx context.Context, a *Account) *Account {
	if a == nil {
		return nil
	}
	if !a.IsExpired(NowMs()) {
		return a
	}
	bangumiRefreshMu.Lock()
	defer bangumiRefreshMu.Unlock()
	cur := Load("bangumi")
	if cur != nil && !cur.IsExpired(NowMs()) {
		return cur
	}
	base := a
	if cur != nil && cur.RefreshToken != nil && *cur.RefreshToken != "" {
		base = cur
	}
	fresh := BangumiRefresh(ctx, base)
	if fresh != nil {
		_ = Save("bangumi", fresh)
	}
	return fresh
}

// BangumiForceRefresh 上游返回 401 时的强制刷新兜底（仅对带 refresh_token 的 OAuth 账号生效）。
func BangumiForceRefresh(ctx context.Context, failed *Account) *Account {
	if failed == nil {
		return nil
	}
	bangumiRefreshMu.Lock()
	defer bangumiRefreshMu.Unlock()
	cur := Load("bangumi")
	if cur != nil && cur.AccessToken != "" && cur.AccessToken != failed.AccessToken && !cur.IsExpired(NowMs()) {
		return cur
	}
	base := failed
	if cur != nil && cur.RefreshToken != nil && *cur.RefreshToken != "" {
		base = cur
	}
	if base.RefreshToken == nil || *base.RefreshToken == "" {
		return nil
	}
	fresh := BangumiRefresh(ctx, base)
	if fresh != nil {
		_ = Save("bangumi", fresh)
	}
	return fresh
}

// bangumiUserKey 返回用于 GET /v0/users/{username}/collections 的用户标识（优先数字 UserID）。
// ★ Bangumi v0 的读收藏接口不支持字面量 `-`（传 `-` 会 404），仅写接口支持 `-`。
// ★ 并发安全：落盘 UserID/Username 时持 bangumiRefreshMu 读取最新持久化账号并经 config.Update 仅补填元数据，
//
//	严禁拿调用方传入的旧对象整块覆盖刚刚被刷新过的 Token。
func bangumiUserKey(ctx context.Context, a *Account) string {
	if a == nil {
		return ""
	}
	if a.UserID != nil && *a.UserID != "" {
		return *a.UserID
	}
	name, uid := bangumiProfile(ctx, a.AccessToken)
	if uid != "" {
		bangumiRefreshMu.Lock()
		_ = config.Update(func(c *config.AppConfig) error {
			if len(c.SyncBangumi) == 0 {
				return nil
			}
			var cur Account
			if json.Unmarshal(c.SyncBangumi, &cur) != nil || cur.AccessToken == "" {
				return nil
			}
			// 仅当持久化 Token 仍与本次查询一致时才补填元数据，避免覆盖新 Token
			if cur.AccessToken != a.AccessToken {
				return nil
			}
			changed := false
			if cur.UserID == nil || *cur.UserID == "" {
				u := uid
				cur.UserID = &u
				changed = true
			}
			if name != "" && (cur.Username == nil || *cur.Username == "") {
				n := name
				cur.Username = &n
				changed = true
			}
			if !changed {
				return nil
			}
			cur.Service = "bangumi"
			b, err := json.Marshal(&cur)
			if err != nil {
				return err
			}
			c.SyncBangumi = b
			return nil
		})
		bangumiRefreshMu.Unlock()
		return uid
	}
	if a.Username != nil && *a.Username != "" {
		return *a.Username
	}
	return ""
}

func bangumiAccountFromToken(ctx context.Context, tok map[string]any, fallback *Account) *Account {
	access := jstr(tok, "access_token")
	if access == "" && fallback != nil {
		access = fallback.AccessToken
	}
	a := &Account{Service: "bangumi", AccessToken: access}
	if rt := jstr(tok, "refresh_token"); rt != "" {
		a.RefreshToken = &rt
	} else if fallback != nil {
		a.RefreshToken = fallback.RefreshToken
	}
	if v, ok := tok["expires_in"].(float64); ok {
		t := NowMs() + int64(v)*1000
		a.ExpiresAt = &t
	} else if fallback != nil {
		a.ExpiresAt = fallback.ExpiresAt
	}
	// 已有用户信息时刷新令牌直接复用，避免每次刷新额外打一次 /v0/me。
	if fallback != nil && fallback.UserID != nil && *fallback.UserID != "" {
		a.Username, a.UserID = fallback.Username, fallback.UserID
	} else if name, uid := bangumiProfile(ctx, access); name != "" || uid != "" {
		if name != "" {
			a.Username = &name
		}
		if uid != "" {
			a.UserID = &uid
		}
	} else if fallback != nil {
		a.Username, a.UserID = fallback.Username, fallback.UserID
	}
	return a
}

func bangumiProfile(ctx context.Context, access string) (name, uid string) {
	if access == "" {
		return "", ""
	}
	b, code, err := httpx.GetJSON(ctx, httpx.Client(), BangumiAPIOfficial+"/v0/me",
		http.Header{"Authorization": {"Bearer " + access}})
	if err != nil || code != 200 {
		return "", ""
	}
	var j map[string]any
	if json.Unmarshal(b, &j) != nil {
		return "", ""
	}
	name = jstr(j, "nickname")
	if name == "" {
		name = jstr(j, "username")
	}
	if v, ok := j["id"].(float64); ok {
		uid = strconv.FormatInt(int64(v), 10)
	}
	return name, uid
}



// BangumiSummary 按需拉一条简介。
//
// ★ 为什么不在放送表里一次拉齐:实测 /calendar 的 summary 字段整周 111 条**全是空串**
// (字段在、值不给),真简介只在 /v0/subjects/{id}。一周 111 部要 111 次请求。
func BangumiSummary(ctx context.Context, subjectID int64) (*string, error) {
	u := fmt.Sprintf("%s/v0/subjects/%d", BangumiAPIOfficial, subjectID)
	b, code, err := httpx.GetJSON(ctx, httpx.Client(), u, nil)
	if err != nil {
		return nil, err
	}
	if code != 200 {
		return nil, fmt.Errorf("Bangumi 返回 HTTP %d", code)
	}
	var j map[string]any
	if json.Unmarshal(b, &j) != nil {
		return nil, fmt.Errorf("Bangumi 返回的不是 JSON")
	}
	s := strings.TrimSpace(jstr(j, "summary"))
	if s == "" {
		return nil, nil // 没有简介是常态,不是错误
	}
	return &s, nil
}

// mirrorImage 把官方图片地址改写到反代。
//
// ★ 协议相对(`//lain.bgm.tv/…`)要补上 https —— 那是 Web 时代的写法,
// 原样交给图片加载器会当成相对路径,一张都出不来。
// MirrorImage 同 mirrorImage,给排行榜的 Bangumi 榜用同一个图片反代。
func MirrorImage(u string) *string { return mirrorImage(u) }

func mirrorImage(u string) *string {
	u = strings.TrimSpace(u)
	if u == "" {
		return nil
	}
	full := u
	if strings.HasPrefix(u, "//") {
		full = "https:" + u
	}
	for _, from := range []string{
		"https://lain.bgm.tv", "http://lain.bgm.tv",
		"https://api.bgm.tv", "http://api.bgm.tv",
	} {
		full = strings.ReplaceAll(full, from, BangumiImgMirror)
	}
	return &full
}

// ---------- 放送时刻(bangumi-data)----------
//
// ★★ 为什么要引外部数据集:Bangumi 官方 API **根本不提供放送时刻**。
// /calendar 条目只有 air_date(日期无时刻)与 air_weekday;subject 详情的 infobox
// 也只有「放送开始 / 放送星期 / 播放电视台」,**没有任何 hh:mm**。
// 用 air_date 硬凑会显示成 00:00 那种假时间 —— 不做。
//
// bangumi-data(社区数据集)有 RFC5545 的 broadcast,且条目自带
// `sites[].site == "bangumi"` 的 subject id,能和 /calendar **精确对上**,
// 不靠标题模糊匹配。

const (
	bangumiDataURL     = "https://unpkg.com/bangumi-data@0.3/dist/data.json"
	broadcastTTLSecs   = 7 * 24 * 3600 // 数据集更新不频繁,一周足够
	broadcastRetryWait = 5 * time.Minute
	broadcastCacheName = "bangumi_broadcast.json"
)

var (
	bcastMu         sync.Mutex
	bcastLoaded     bool
	bcastRetryAfter time.Time
	bcastIdx        map[string]string
	bcastNow        = time.Now
	bcastDataURL    = bangumiDataURL
)

func broadcastCachePath() string { return filepath.Join(paths.CacheDir(), broadcastCacheName) }

// broadcastStart `"R/2026-07-06T14:30:00.000Z/P7D"` → `"2026-07-06T14:30:00.000Z"`。
// 只认 `R/<起始>/<周期>` 这一种形状;取不出就空串。
func broadcastStart(b string) string {
	parts := strings.Split(b, "/")
	if len(parts) < 2 || parts[0] != "R" {
		return ""
	}
	return strings.TrimSpace(parts[1])
}

// broadcastIndex 拉 bangumi-data(约 7.4MB)→ **只留 id→起始时刻的小索引**(约 1800 条)→ 写盘。
//
// ★ 下次直接读那份小缓存,不再拉大文件。失败后冷却 5 分钟可重试,不再永久锁死。
func broadcastIndex(ctx context.Context) map[string]string {
	bcastMu.Lock()
	defer bcastMu.Unlock()

	now := bcastNow()
	if bcastLoaded && bcastIdx != nil {
		return bcastIdx
	}
	if !bcastRetryAfter.IsZero() && now.Before(bcastRetryAfter) {
		if bcastIdx == nil {
			bcastIdx = map[string]string{}
		}
		return bcastIdx
	}

	idx := map[string]string{}
	path := broadcastCachePath()
	if st, err := os.Stat(path); err == nil && now.Sub(st.ModTime()).Seconds() <= broadcastTTLSecs {
		if raw, err := os.ReadFile(path); err == nil {
			if json.Unmarshal(raw, &idx) == nil && len(idx) > 0 {
				bcastIdx = idx
				bcastLoaded = true
				bcastRetryAfter = time.Time{}
				return bcastIdx
			}
			idx = map[string]string{}
		}
	}

	b, code, err := httpx.GetJSON(ctx, httpx.Client(), bcastDataURL, nil)
	if err != nil || code != 200 {
		bcastRetryAfter = now.Add(broadcastRetryWait)
		if bcastIdx == nil {
			bcastIdx = map[string]string{}
		}
		return bcastIdx // 拉不到进入冷却,不影响放送表本身
	}
	var doc struct {
		Items []struct {
			Broadcast string `json:"broadcast"`
			Sites     []struct {
				Site string `json:"site"`
				ID   string `json:"id"`
			} `json:"sites"`
		} `json:"items"`
	}
	if json.Unmarshal(b, &doc) != nil {
		bcastRetryAfter = now.Add(broadcastRetryWait)
		if bcastIdx == nil {
			bcastIdx = map[string]string{}
		}
		return bcastIdx
	}
	for _, it := range doc.Items {
		start := broadcastStart(it.Broadcast)
		if start == "" {
			continue
		}
		for _, s := range it.Sites {
			if s.Site == "bangumi" && s.ID != "" {
				idx[s.ID] = start
			}
		}
	}
	if len(idx) > 0 {
		if out, err := json.Marshal(idx); err == nil {
			_ = fsx.WriteFileAtomic(path, out, 0o644)
		}
	}
	bcastIdx = idx
	bcastLoaded = true
	bcastRetryAfter = time.Time{}
	return bcastIdx
}

const (
	bgmCollectionsLimit    = 50
	bgmCollectionsMaxPages = 10
)

// fetchBangumiWatching 分页拉取用户「在看」动画 ID 集合，遇到 401/5xx/网络错误时向上透传错误。
func fetchBangumiWatching(ctx context.Context, a *Account) (map[int64]bool, error) {
	valid := BangumiEnsureValid(ctx, a)
	if valid == nil {
		return nil, bus.NewErr(bus.EAuth, "Bangumi 登录已过期,请重新连接")
	}
	ukey := bangumiUserKey(ctx, valid)
	if ukey == "" {
		return nil, bus.NewErr(bus.EAuth, "无法获取 Bangumi 用户标识,请重新连接")
	}

	watching := map[int64]bool{}
	token := valid.AccessToken
	refreshedOnce := false

	for page := 0; page < bgmCollectionsMaxPages; page++ {
		offset := page * bgmCollectionsLimit
		u := fmt.Sprintf("%s/v0/users/%s/collections?subject_type=2&type=3&limit=%d&offset=%d",
			BangumiAPIOfficial, url.PathEscape(ukey), bgmCollectionsLimit, offset)
		b, code, err := httpx.GetJSON(ctx, httpx.Client(), u,
			http.Header{"Authorization": {"Bearer " + token}})
		if err == nil && code == 401 && !refreshedOnce {
			refreshedOnce = true
			if fresh := BangumiForceRefresh(ctx, valid); fresh != nil {
				valid = fresh
				token = fresh.AccessToken
				if newKey := bangumiUserKey(ctx, fresh); newKey != "" {
					ukey = newKey
					u = fmt.Sprintf("%s/v0/users/%s/collections?subject_type=2&type=3&limit=%d&offset=%d",
						BangumiAPIOfficial, url.PathEscape(ukey), bgmCollectionsLimit, offset)
				}
				b, code, err = httpx.GetJSON(ctx, httpx.Client(), u,
					http.Header{"Authorization": {"Bearer " + token}})
			}
		}
		if err != nil {
			return nil, &bus.Err{Code: bus.ENetwork, Msg: fmt.Sprintf("拉取 Bangumi 在看列表失败: %v", err), Retryable: true}
		}
		if code == 401 {
			return nil, bus.NewErr(bus.EAuth, "Bangumi 登录已过期,请重新连接")
		}
		if code < 200 || code >= 300 {
			return nil, &bus.Err{
				Code:      bus.EUpstream,
				Msg:       fmt.Sprintf("Bangumi 在看列表返回 HTTP %d", code),
				Retryable: code == 429 || code >= 500,
			}
		}
		var j struct {
			Total int `json:"total"`
			Data  []struct {
				SubjectID int64 `json:"subject_id"`
			} `json:"data"`
		}
		if err := json.Unmarshal(b, &j); err != nil {
			return nil, &bus.Err{Code: bus.EUpstream, Msg: "Bangumi 在看列表返回的不是有效 JSON"}
		}
		for _, it := range j.Data {
			watching[it.SubjectID] = true
		}
		if len(j.Data) == 0 {
			break
		}
		if j.Total > 0 {
			if offset+len(j.Data) >= j.Total {
				break
			}
		} else if len(j.Data) < bgmCollectionsLimit {
			break
		}
	}
	return watching, nil
}

// BangumiCalendar 当季放送表。onlyMine=true 只留「在看」的（兼容旧签名，错误时返回空切片而非 nil）。
func BangumiCalendar(ctx context.Context, a *Account, onlyMine bool) []CalendarEntry {
	out, err := BangumiCalendarWithErr(ctx, a, onlyMine)
	if err != nil || out == nil {
		return []CalendarEntry{}
	}
	return out
}

// BangumiCalendarWithErr 当季放送表。onlyMine=true 时分页拉取在看列表，并在上游 401/5xx/网络错误时向上透传错误。
func BangumiCalendarWithErr(ctx context.Context, a *Account, onlyMine bool) ([]CalendarEntry, error) {
	out := []CalendarEntry{}

	// 1) 只看我追的:先分页取在看动画(subject_type=2, type=3)的 id 集合(要登录)
	var watching map[int64]bool
	if onlyMine {
		var err error
		watching, err = fetchBangumiWatching(ctx, a)
		if err != nil {
			return nil, err
		}
		if len(watching) == 0 {
			return out, nil
		}
	}

	// 2) 当季放送表（优先拉 Bangumi；当非「仅看我追的」且非本地测试桩时同时合并 Bilibili 新番时间表，
	//    即使 Bangumi 官方 502 也能直接展示完整本周新番+国创时间表及精确时刻）
	b, code, err := httpx.GetJSON(ctx, httpx.Client(), BangumiAPIOfficial+"/calendar", nil)
	if onlyMine {
		if err != nil {
			return nil, &bus.Err{Code: bus.ENetwork, Msg: fmt.Sprintf("拉取 Bangumi 放送表失败: %v", err), Retryable: true}
		}
		if code == 401 {
			return nil, bus.NewErr(bus.EAuth, "Bangumi 登录已过期,请重新连接")
		}
		if code < 200 || code >= 300 {
			return nil, &bus.Err{
				Code:      bus.EUpstream,
				Msg:       fmt.Sprintf("Bangumi 放送表返回 HTTP %d", code),
				Retryable: code == 429 || code >= 500,
			}
		}
	}
	if err == nil && code == 200 {
		var groups []struct {
			Weekday struct {
				ID *int `json:"id"`
			} `json:"weekday"`
			Items []map[string]any `json:"items"`
		}
		if json.Unmarshal(b, &groups) == nil {
			bcast := broadcastIndex(ctx)
			for _, g := range groups {
				for _, item := range g.Items {
					idF, ok := item["id"].(float64)
					if !ok {
						continue
					}
					id := int64(idF)
					if onlyMine && !watching[id] {
						continue
					}
					// ★ 中文名优先,没有才用原名；同时把原名放进 Subtitle 供时间表卡片展示副标题
					nameCN := strings.TrimSpace(jstr(item, "name_cn"))
					nameOrig := strings.TrimSpace(jstr(item, "name"))
					title := nameCN
					if title == "" {
						title = nameOrig
					}
					if title == "" {
						title = "未知番剧"
					}
					e := CalendarEntry{
						Title:   title,
						Weekday: g.Weekday.ID,
						Source:  "bangumi",
						// ★ AirDate 保持空:Bangumi 的 air_date 是**首播日**,不是本周这一集的日期。
						//   传上去前端会拿它和本周日期比对,比不上就整条丢掉 —— 放送表直接空。
						//   用 weekday 归组才对。
					}
					if nameCN != "" && nameOrig != "" && nameOrig != nameCN {
						sub := nameOrig
						e.Subtitle = &sub
					}
					bid := id
					e.BangumiID = &bid
					if v, ok := bcast[strconv.FormatInt(id, 10)]; ok {
						e.BroadcastAt = &v
					}
					// ★ 海报优先 large:common 是小缩略图,放大到卡片上发虚(用户 2026-07-16「好模糊」)
					if imgs, _ := item["images"].(map[string]any); imgs != nil {
						for _, k := range []string{"large", "common", "medium"} {
							if s, ok := imgs[k].(string); ok && s != "" {
								e.ImageURL = mirrorImage(s)
								break
							}
						}
					}
					// ★★ 0 分 = **没人评过**(新番常见),不是「这片 0 分」—— 滤掉,别让前端画出诽谤
					if r, _ := item["rating"].(map[string]any); r != nil {
						if s, ok := r["score"].(float64); ok && s > 0 {
							e.Rating = &s
						}
					}
					out = append(out, e)
				}
			}
		}
	}

	// 非单测本地桩且为全量新番表时，合并 Bilibili 官方新番时间表（精确时刻 + 国创 + Bangumi 502 容灾）
	isTestStub := strings.HasPrefix(BangumiAPIOfficial, "http://127.0.0.1") ||
		strings.HasPrefix(BangumiAPIOfficial, "http://localhost")
	if !onlyMine && !isTestStub {
		bili := BilibiliCalendar(ctx)
		if len(bili) > 0 {
			byTitle := map[string]int{}
			for i, e := range out {
				byTitle[normTitle(e.Title)] = i
			}
			for _, be := range bili {
				k := normTitle(be.Title)
				if idx, ok := byTitle[k]; ok {
					// 已有 Bangumi 条目时补齐精确放送时刻与话数
					if out[idx].BroadcastAt == nil && be.BroadcastAt != nil {
						out[idx].BroadcastAt = be.BroadcastAt
					}
					if be.Subtitle != nil && *be.Subtitle != "" {
						out[idx].Subtitle = be.Subtitle
					}
					if out[idx].ImageURL == nil && be.ImageURL != nil {
						out[idx].ImageURL = be.ImageURL
					}
				} else {
					byTitle[k] = len(out)
					out = append(out, be)
				}
			}
		}
	}
	return out, nil
}
