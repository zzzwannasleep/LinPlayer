package sync

// Bilibili 官方新番时间表（番剧 types=1 + 国创 types=4）数据源。
//
// 既直接提供精确的本地放送时刻（pub_time）与更新话数（pub_index），
// 又在 Bangumi 官方 API 502 / 不可用时保证追剧日历开箱即用、永不空白。

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"time"

	"linplayer/core/account"
	"linplayer/core/httpx"
)

var BilibiliTimelineAPI = "https://api.bilibili.com/pgc/web/timeline"

var bilibiliImageOrigins = []string{
	"https://i0.hdslb.com",
	"https://i1.hdslb.com",
	"https://i2.hdslb.com",
}

func allowBilibiliImageOrigins() {
	hdr := http.Header{"Referer": {"https://www.bilibili.com/"}}
	for _, o := range bilibiliImageOrigins {
		account.AllowImageOrigin(o, hdr)
	}
}

type biliTimelineResp struct {
	Code   int `json:"code"`
	Result []struct {
		Date      string `json:"date"`
		DayOfWeek int    `json:"day_of_week"`
		IsToday   int    `json:"is_today"`
		Episodes  []struct {
			Title    string `json:"title"`
			PubIndex string `json:"pub_index"`
			PubTime  string `json:"pub_time"`
			PubTS    int64  `json:"pub_ts"`
			Cover    string `json:"cover"`
			Delay    int    `json:"delay"`
			DelayIdx string `json:"delay_index"`
		} `json:"episodes"`
	} `json:"result"`
}

func parseBilibiliTimeline(body []byte, kindLabel string) []CalendarEntry {
	var resp biliTimelineResp
	if json.Unmarshal(body, &resp) != nil || resp.Code != 0 {
		return nil
	}
	var out []CalendarEntry
	// 仅保留本周 7 天（优先保留离今天最近的 7 个不重复星期，避免跨周 13 天导致同一部番重复出现）
	seenWeekdays := map[int]bool{}
	// 先找 is_today 的下标，向两侧各覆盖最多 7 天
	todayIdx := -1
	for i, d := range resp.Result {
		if d.IsToday == 1 {
			todayIdx = i
			break
		}
	}
	order := make([]int, 0, len(resp.Result))
	if todayIdx >= 0 {
		order = append(order, todayIdx)
		for delta := 1; delta < len(resp.Result); delta++ {
			if todayIdx+delta < len(resp.Result) {
				order = append(order, todayIdx+delta)
			}
			if todayIdx-delta >= 0 {
				order = append(order, todayIdx-delta)
			}
		}
	} else {
		for i := range resp.Result {
			order = append(order, i)
		}
	}

	for _, idx := range order {
		day := resp.Result[idx]
		if day.DayOfWeek < 1 || day.DayOfWeek > 7 || seenWeekdays[day.DayOfWeek] {
			continue
		}
		seenWeekdays[day.DayOfWeek] = true
		wd := day.DayOfWeek
		for _, ep := range day.Episodes {
			title := strings.TrimSpace(ep.Title)
			if title == "" {
				continue
			}
			subParts := []string{}
			if ep.Delay == 1 && strings.TrimSpace(ep.DelayIdx) != "" {
				subParts = append(subParts, "停更 · "+strings.TrimSpace(ep.DelayIdx))
			} else if idxTxt := strings.TrimSpace(ep.PubIndex); idxTxt != "" {
				subParts = append(subParts, "更新至 "+idxTxt)
			}
			if kindLabel != "" {
				subParts = append(subParts, kindLabel)
			}
			entry := CalendarEntry{
				Title:   title,
				Weekday: &wd,
				Source:  "bilibili",
			}
			if len(subParts) > 0 {
				s := strings.Join(subParts, " · ")
				entry.Subtitle = &s
			}
			if ep.PubTS > 0 {
				iso := time.Unix(ep.PubTS, 0).UTC().Format(time.RFC3339)
				entry.BroadcastAt = &iso
			}
			if cov := strings.TrimSpace(ep.Cover); cov != "" {
				if strings.HasPrefix(cov, "http://") {
					cov = "https://" + strings.TrimPrefix(cov, "http://")
				} else if strings.HasPrefix(cov, "//") {
					cov = "https:" + cov
				}
				entry.ImageURL = &cov
			}
			out = append(out, entry)
		}
	}
	return out
}

// BilibiliCalendar 拉取 Bilibili 当周新番（types=1 番剧 + types=4 国创）时间表。
func BilibiliCalendar(ctx context.Context) []CalendarEntry {
	hdr := http.Header{
		"Referer": {"https://www.bilibili.com/anime/timeline/"},
	}
	var merged []CalendarEntry
	seen := map[string]bool{}
	for _, spec := range []struct {
		t     int
		label string
	}{
		{1, "番剧"},
		{4, "国创"},
	} {
		u := fmt.Sprintf("%s?types=%d&before=6&after=6", BilibiliTimelineAPI, spec.t)
		b, code, err := httpx.GetJSON(ctx, httpx.Client(), u, hdr)
		if err != nil || code != 200 {
			continue
		}
		for _, e := range parseBilibiliTimeline(b, spec.label) {
			wd := 0
			if e.Weekday != nil {
				wd = *e.Weekday
			}
			k := fmt.Sprintf("%d:%s", wd, normTitle(e.Title))
			if seen[k] {
				continue
			}
			seen[k] = true
			merged = append(merged, e)
		}
	}
	return merged
}
