package emby

// 媒体库详情的筛选分面(类型 / 标签 / 年份 / 出品方 / 分级)。
//

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"sync"
	"time"
)

// Filters 一个库能筛什么。
type Filters struct {
	Genres          []string `json:"genres"`
	Tags            []string `json:"tags"`
	Years           []int64  `json:"years"`
	Studios         []string `json:"studios"`
	OfficialRatings []string `json:"official_ratings"`
}

type filterCacheEntry struct {
	val *Filters
	exp time.Time
}

var (
	filterCacheMu sync.Mutex
	filterCache   = map[string]filterCacheEntry{}
)

const filterCacheTTL = 5 * time.Minute

// FiltersOf 取某库的筛选分面。带 5 分钟缓存，且限并发为 2 避免打开媒体库时瞬发 6 路突发请求。
func (c *Client) FiltersOf(ctx context.Context, s *Session, parentID string) (*Filters, error) {
	if p := BackendForSession(s); p != nil {
		return p.FiltersOf(ctx, s, parentID)
	}
	key := s.Server + "|" + s.UserID + "|" + parentID
	filterCacheMu.Lock()
	if e, ok := filterCache[key]; ok && time.Now().Before(e.exp) {
		val := e.val
		filterCacheMu.Unlock()
		return val, nil
	}
	filterCacheMu.Unlock()

	out := &Filters{
		Genres:          []string{},
		Tags:            []string{},
		Years:           []int64{},
		Studios:         []string{},
		OfficialRatings: []string{},
	}
	if IsRateLimited(s.Server) {
		return out, nil
	}
	sem := make(chan struct{}, 2)
	var wg sync.WaitGroup
	// 限并发为 2 依次拉取分面，各自吞错 —— 遇 429 冷却立即跳过剩余分面。
	for _, f := range []struct {
		endpoint string
		dst      *[]string
	}{
		{"Genres", &out.Genres},
		{"Tags", &out.Tags},
		{"Studios", &out.Studios},
		{"OfficialRatings", &out.OfficialRatings},
	} {
		wg.Add(1)
		go func(endpoint string, dst *[]string) {
			defer wg.Done()
			if IsRateLimited(s.Server) {
				return
			}
			sem <- struct{}{}
			defer func() { <-sem }()
			if IsRateLimited(s.Server) {
				return
			}
			*dst = c.facet(ctx, s, endpoint, parentID)
		}(f.endpoint, f.dst)
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		if IsRateLimited(s.Server) {
			return
		}
		sem <- struct{}{}
		defer func() { <-sem }()
		if IsRateLimited(s.Server) {
			return
		}
		out.Years = c.yearRange(ctx, s, parentID)
	}()
	wg.Wait()
	// 只有在没撞 429 且拿到至少一项分面时才缓存，避免把限流期间的空结果锁 5 分钟。
	if !IsRateLimited(s.Server) && (len(out.Genres) > 0 || len(out.Tags) > 0 || len(out.Studios) > 0 || len(out.Years) > 0 || len(out.OfficialRatings) > 0) {
		filterCacheMu.Lock()
		filterCache[key] = filterCacheEntry{val: out, exp: time.Now().Add(filterCacheTTL)}
		filterCacheMu.Unlock()
	}
	return out, nil
}

// facet 某分面端点的库内取值(Items[].Name)。
//
// ★ 失败**吞掉返回空**:分面挂了不该让整个面板报错。
// ★ 返回的是**空切片不是 nil** —— nil 序列化成 JSON `null`,而黄金实现给的是 `[]`。
//
//	前端拿到 null 直接 `.map()` 会抛错,在透明窗口下就是**一片黑且不报错**。
//	这条是差分对账当场抓出来的(2026-08-31):Go 的零值切片和 Rust 的 Vec::new() 不等价。
func (c *Client) facet(ctx context.Context, s *Session, endpoint, parentID string) []string {
	u := fmt.Sprintf("%s/%s?UserId=%s&ParentId=%s&Recursive=true",
		s.Server, endpoint, url.QueryEscape(s.UserID), url.QueryEscape(parentID))
	out := []string{}
	b, err := c.getBytes(ctx, s, u)
	if err != nil {
		return out
	}
	var j struct {
		Items []struct {
			Name string `json:"Name"`
		} `json:"Items"`
	}
	if err := json.Unmarshal(b, &j); err != nil {
		return out
	}
	for _, i := range j.Items {
		if i.Name != "" {
			out = append(out, i.Name)
		}
	}
	return out
}

// yearRange 年份分面。
//
// ★ Emby **没有 /Years 端点**(实测 404),而全量扫出所有年份要翻 17 页(200/页)。
// 折中:按 ProductionYear 正/倒排各取 1 条拿到最早/最晚年,铺成倒序区间。
//
// ponytail: 区间里可能混入该库没有的年份(选了就是空结果),换取 2 次请求而非 17 次;
// 要精确年份列表得等服务端支持分面,或改成全量扫描。
func (c *Client) yearRange(ctx context.Context, s *Session, parentID string) []int64 {
	probe := func(order string) *int64 {
		u := fmt.Sprintf("%s/Users/%s/Items?ParentId=%s&Recursive=true&IncludeItemTypes=Movie,Series"+
			"&SortBy=ProductionYear&SortOrder=%s&Limit=1&Fields=ProductionYear",
			s.Server, url.PathEscape(s.UserID), url.QueryEscape(parentID), order)
		items, err := c.fetchItems(ctx, s, u)
		if err != nil || len(items) == 0 {
			return nil
		}
		return items[0].Year
	}
	var newest, oldest *int64
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); newest = probe("Descending") }()
	go func() { defer wg.Done(); oldest = probe("Ascending") }()
	wg.Wait()
	// 同上:空区间要给 `[]` 不是 nil
	if newest == nil || oldest == nil || *newest < *oldest {
		return []int64{}
	}
	out := []int64{}
	for y := *newest; y >= *oldest; y-- {
		out = append(out, y)
	}
	return out
}
