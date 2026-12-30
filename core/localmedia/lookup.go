package localmedia

import "strings"

// LookupDanmakuMetaByEntry 根据网盘/本地源的 serverID 与 entryID（文件 ID 或路径）
// 反查已刮削索引中的影视元数据，供 source.play 返回给前端做精准弹幕匹配。
// 未命中返回 nil。
func LookupDanmakuMetaByEntry(serverID, entryID string) map[string]any {
	sid := strings.TrimSpace(serverID)
	eid := strings.TrimSpace(entryID)
	if sid == "" || eid == "" {
		return nil
	}
	var out map[string]any
	DefaultStore().WithReadIndex(sid, func(idx *MediaIndex) {
		if idx == nil {
			return
		}
		for _, m := range idx.Movies {
			for _, v := range m.Versions {
				if v.FileID == eid || (v.RelPath != "" && v.RelPath == eid) {
					meta := map[string]any{
						"item_id":   m.ID,
						"title":     m.Title,
						"file_name": v.FileName,
					}
					if m.OriginalTitle != "" && m.OriginalTitle != m.Title {
						meta["alt_titles"] = []string{m.OriginalTitle}
					}
					if len(m.Genres) > 0 {
						meta["genres"] = nonNilSlice(m.Genres)
					}
					if rt := effectiveMovieRuntime(m); rt > 1 {
						meta["duration_secs"] = rt
					}
					out = meta
					return
				}
			}
		}
		for _, ser := range idx.Series {
			for _, sn := range ser.Seasons {
				for _, ep := range sn.Episodes {
					for _, v := range ep.Versions {
						if v.FileID == eid || (v.RelPath != "" && v.RelPath == eid) {
							meta := map[string]any{
								"item_id":    ep.ID,
								"title":      ser.Title,
								"file_name":  v.FileName,
								"season_no":  int64(ep.SeasonNumber),
								"episode_no": int64(ep.EpisodeNumber),
							}
							var alts []string
							if ser.OriginalTitle != "" && ser.OriginalTitle != ser.Title {
								alts = append(alts, ser.OriginalTitle)
							}
							if ep.Name != "" && ep.Name != ser.Title {
								alts = append(alts, ep.Name)
							}
							if len(alts) > 0 {
								meta["alt_titles"] = alts
							}
							if len(ser.Genres) > 0 {
								meta["genres"] = nonNilSlice(ser.Genres)
							}
							if rt := effectiveEpisodeRuntime(ep); rt > 1 {
								meta["duration_secs"] = rt
							}
							out = meta
							return
						}
					}
				}
			}
		}
	})
	return out
}
