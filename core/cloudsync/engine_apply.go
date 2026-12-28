package cloudsync

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"linplayer/core/config"
	"linplayer/core/emby"
	"linplayer/core/fsx"
	"linplayer/core/history"
	"linplayer/core/paths"
)

// ---------------------------------------------------------------- 默认真实存储适配器

type realDataAdapter struct{}

var prefsLocalOnlyKeys = map[string]bool{
	"ui_font":         true,
	"screenshot_dir":  true,
	"external_player": true,
	"window_w":        true,
	"window_h":        true,
	"window_max":      true,
	"last_exe_path":   true,
	"theme_failed":    true,
	"dev_mode":        true,
}

func (a *realDataAdapter) DeviceMeta() DeviceInfo {
	snap := config.Snapshot()
	host, _ := os.Hostname()
	if host == "" {
		host = "LinPlayer"
	}
	return DeviceInfo{
		DeviceID: snap.DeviceID,
		Name:     host,
	}
}

func (a *realDataAdapter) LocalIsEmpty() bool {
	snap := config.Snapshot()
	if len(snap.AccountList) > 0 {
		return false
	}
	return len(history.Shared().LoadAll()) == 0
}

func (a *realDataAdapter) BackupBeforeOverwrite() (string, error) {
	ts := time.Now().Format("20060102-150405")
	dir := filepath.Join(paths.Root(), "backups", "pre-cloudsync-"+ts)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	files := []string{
		paths.ConfigFile(),
		paths.HistoryFile(),
		paths.HiddenResumeFile(),
		filepath.Join(paths.Root(), "source_favorites.json"),
		filepath.Join(paths.Root(), "source_links.json"),
	}
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			continue
		}
		_ = fsx.WriteFileAtomic(filepath.Join(dir, filepath.Base(f)), b, 0o600)
	}
	return dir, nil
}

func (a *realDataAdapter) ExportBlob(blob string, scopes Scopes) (map[string]json.RawMessage, error) {
	out := map[string]json.RawMessage{}
	snap := config.Snapshot()

	switch blob {
	case "accounts":
		for _, acc := range snap.AccountList {
			k := config.CanonicalServer(acc.Server)
			if k == "" {
				continue
			}
			b, err := json.Marshal(acc)
			if err == nil {
				out[k] = b
			}
		}

	case "prefs":
		if len(bytes.TrimSpace(snap.Prefs)) > 0 {
			m := map[string]json.RawMessage{}
			if err := json.Unmarshal(snap.Prefs, &m); err == nil {
				for k, v := range m {
					if prefsLocalOnlyKeys[k] {
						continue
					}
					if k == "calendar_unlock_order" && !scopes.Credentials {
						continue
					}
					if k == "ai_translate" && !scopes.Credentials {
						v = stripAIKey(v)
					}
					out[k] = v
				}
			}
		}

	case "credentials":
		if !scopes.Credentials {
			return out, nil
		}
		if len(bytes.TrimSpace(snap.Proxy)) > 0 && !bytes.Equal(bytes.TrimSpace(snap.Proxy), []byte("null")) {
			out["proxy"] = snap.Proxy
		}
		if len(bytes.TrimSpace(snap.SyncTrakt)) > 0 && !bytes.Equal(bytes.TrimSpace(snap.SyncTrakt), []byte("null")) {
			out["sync_trakt"] = snap.SyncTrakt
		}
		if len(bytes.TrimSpace(snap.SyncBangumi)) > 0 && !bytes.Equal(bytes.TrimSpace(snap.SyncBangumi), []byte("null")) {
			out["sync_bangumi"] = snap.SyncBangumi
		}
		if len(bytes.TrimSpace(snap.SyncDucklog)) > 0 && !bytes.Equal(bytes.TrimSpace(snap.SyncDucklog), []byte("null")) {
			out["sync_ducklog"] = snap.SyncDucklog
		}
		if len(bytes.TrimSpace(snap.Prefs)) > 0 {
			m := map[string]json.RawMessage{}
			if json.Unmarshal(snap.Prefs, &m) == nil {
				if v, ok := m["calendar_unlock_order"]; ok {
					out["calendar_unlock_order"] = v
				}
				if aiRaw, ok := m["ai_translate"]; ok {
					aiMap := map[string]json.RawMessage{}
					if json.Unmarshal(aiRaw, &aiMap) == nil {
						if k, has := aiMap["api_key"]; has {
							out["ai_api_key"] = k
						}
					}
				}
			}
		}

	case "danmaku_sources":
		if len(bytes.TrimSpace(snap.DanmakuSources)) > 0 {
			var list []map[string]any
			if err := json.Unmarshal(snap.DanmakuSources, &list); err == nil {
				for _, item := range list {
					id, _ := item["id"].(string)
					if id == "" || id == "uhd-builtin" {
						continue
					}
					b, err := json.Marshal(item)
					if err == nil {
						out[id] = b
					}
				}
			}
		}

	case "history":
		for _, rec := range history.Shared().LoadAll() {
			if rec.RecordID == "" {
				continue
			}
			b, err := json.Marshal(rec)
			if err == nil {
				out[rec.RecordID] = b
			}
		}

	case "hidden_resume":
		if b, err := os.ReadFile(paths.HiddenResumeFile()); err == nil && len(bytes.TrimSpace(b)) > 0 {
			var m map[string]map[string]int64
			if json.Unmarshal(b, &m) == nil {
				for sc, items := range m {
					for k, ts := range items {
						raw, _ := json.Marshal(ts)
						out[sc+"|"+k] = raw
					}
				}
			}
		}

	case "sources":
		if b, err := os.ReadFile(filepath.Join(paths.Root(), "source_favorites.json")); err == nil && len(bytes.TrimSpace(b)) > 0 {
			var favs []json.RawMessage
			if json.Unmarshal(b, &favs) == nil {
				for _, f := range favs {
					var probe struct {
						ServerID string         `json:"server_id"`
						Item     map[string]any `json:"item"`
					}
					if json.Unmarshal(f, &probe) == nil && probe.ServerID != "" {
						id, _ := probe.Item["id"].(string)
						if id != "" {
							out["fav:"+probe.ServerID+"#"+id] = f
						}
					}
				}
			}
		}
		if b, err := os.ReadFile(filepath.Join(paths.Root(), "source_links.json")); err == nil && len(bytes.TrimSpace(b)) > 0 {
			var links []SourceLinkEdge
			if json.Unmarshal(b, &links) == nil {
				for _, l := range links {
					if key, nf, nt, ok := LinkEdgeKey(l.From, l.To); ok {
						raw, _ := json.Marshal(SourceLinkEdge{From: nf, To: nt})
						out[key] = raw
					}
				}
			}
		}

	case "tvbox":
		if b, err := os.ReadFile(filepath.Join(paths.Root(), "tvbox.json")); err == nil && len(bytes.TrimSpace(b)) > 0 {
			m := map[string]json.RawMessage{}
			if json.Unmarshal(b, &m) == nil {
				for k, v := range m {
					if k == "parsers" || k == "parses" {
						continue // SPEC §4.1：不同步解析接口列表
					}
					out[k] = v
				}
			}
		}
	}

	return out, nil
}

func (a *realDataAdapter) ApplyBlob(blob string, active map[string]json.RawMessage, scopes Scopes) error {
	switch blob {
	case "accounts":
		return config.Update(func(c *config.AppConfig) error {
			activeServer := ""
			if c.Active != nil && *c.Active >= 0 && *c.Active < len(c.AccountList) {
				activeServer = config.CanonicalServer(c.AccountList[*c.Active].Server)
			}
			var list []config.Account
			keys := make([]string, 0, len(active))
			for k := range active {
				keys = append(keys, k)
			}
			sort.Strings(keys)
			for _, k := range keys {
				var acc config.Account
				if err := json.Unmarshal(active[k], &acc); err == nil && acc.Server != "" {
					list = append(list, acc)
				}
			}
			c.AccountList = list
			// 锚定 c.Active，避免跨端同步后下标漂移
			if activeServer != "" {
				found := false
				for i, acc := range c.AccountList {
					if config.CanonicalServer(acc.Server) == activeServer {
						idx := i
						c.Active = &idx
						found = true
						break
					}
				}
				if !found {
					if len(c.AccountList) > 0 {
						idx := 0
						c.Active = &idx
					} else {
						c.Active = nil
					}
				}
			} else if len(c.AccountList) > 0 && c.Active == nil {
				idx := 0
				c.Active = &idx
			}
			return nil
		})

	case "prefs":
		return config.Update(func(c *config.AppConfig) error {
			cur := map[string]json.RawMessage{}
			if len(bytes.TrimSpace(c.Prefs)) > 0 {
				_ = json.Unmarshal(c.Prefs, &cur)
			}
			for k, v := range active {
				if prefsLocalOnlyKeys[k] {
					continue
				}
				if k == "ai_translate" && !scopes.Credentials {
					// 保留本机已有 API Key
					cur[k] = mergeAIKeepLocalKey(cur[k], v)
					continue
				}
				cur[k] = v
			}
			b, err := json.Marshal(cur)
			if err != nil {
				return err
			}
			c.Prefs = b
			return nil
		})

	case "credentials":
		if !scopes.Credentials {
			return nil
		}
		return config.Update(func(c *config.AppConfig) error {
			if v, ok := active["proxy"]; ok {
				c.Proxy = v
			}
			if v, ok := active["sync_trakt"]; ok {
				c.SyncTrakt = v
			}
			if v, ok := active["sync_bangumi"]; ok {
				c.SyncBangumi = v
			}
			if v, ok := active["sync_ducklog"]; ok {
				c.SyncDucklog = v
			}
			cur := map[string]json.RawMessage{}
			if len(bytes.TrimSpace(c.Prefs)) > 0 {
				_ = json.Unmarshal(c.Prefs, &cur)
			}
			changed := false
			if v, ok := active["calendar_unlock_order"]; ok {
				cur["calendar_unlock_order"] = v
				changed = true
			}
			if v, ok := active["ai_api_key"]; ok {
				aiMap := map[string]json.RawMessage{}
				if oldAI, has := cur["ai_translate"]; has {
					_ = json.Unmarshal(oldAI, &aiMap)
				}
				aiMap["api_key"] = v
				if b, err := json.Marshal(aiMap); err == nil {
					cur["ai_translate"] = b
					changed = true
				}
			}
			if changed {
				if b, err := json.Marshal(cur); err == nil {
					c.Prefs = b
				}
			}
			return nil
		})

	case "danmaku_sources":
		return config.Update(func(c *config.AppConfig) error {
			var list []json.RawMessage
			keys := make([]string, 0, len(active))
			for k := range active {
				if k != "uhd-builtin" {
					keys = append(keys, k)
				}
			}
			sort.Strings(keys)
			for _, k := range keys {
				list = append(list, active[k])
			}
			b, err := json.Marshal(list)
			if err != nil {
				return err
			}
			c.DanmakuSources = b
			return nil
		})

	case "history":
		var recs []history.Record
		for _, raw := range active {
			var r history.Record
			if err := json.Unmarshal(raw, &r); err == nil && r.RecordID != "" {
				recs = append(recs, r)
			}
		}
		store := history.Shared()
		existing := store.LoadAll()
		keep := make(map[string]bool, len(recs))
		for _, r := range recs {
			keep[r.RecordID] = true
		}
		for _, e := range existing {
			if !keep[e.RecordID] {
				_ = store.DeleteRecord(e.RecordID)
			}
		}
		if len(recs) > 0 {
			return store.SaveRecords(recs)
		}
		return nil

	case "hidden_resume":
		out := map[string]map[string]int64{}
		for ck, raw := range active {
			idx := strings.LastIndexByte(ck, '|')
			if idx <= 0 {
				continue
			}
			sc := ck[:idx]
			itemK := ck[idx+1:]
			var ts int64
			if err := json.Unmarshal(raw, &ts); err != nil {
				continue
			}
			if out[sc] == nil {
				out[sc] = map[string]int64{}
			}
			out[sc][itemK] = ts
		}
		b, err := json.MarshalIndent(out, "", "  ")
		if err != nil {
			return err
		}
		if err := fsx.WriteFileAtomic(paths.HiddenResumeFile(), b, 0o600); err != nil {
			return err
		}
		emby.LoadHiddenResume()
		return nil

	case "sources":
		var favs []json.RawMessage
		var links []SourceLinkEdge
		for k, raw := range active {
			switch {
			case strings.HasPrefix(k, "fav:"):
				favs = append(favs, raw)
			case strings.HasPrefix(k, "link:"):
				var l SourceLinkEdge
				if err := json.Unmarshal(raw, &l); err == nil && l.From != "" && l.To != "" {
					links = append(links, l)
				}
			}
		}
		if favs == nil {
			favs = []json.RawMessage{}
		}
		if links == nil {
			links = []SourceLinkEdge{}
		}
		if fb, err := json.Marshal(favs); err == nil {
			if err := fsx.WriteFileAtomic(filepath.Join(paths.Root(), "source_favorites.json"), fb, 0o644); err != nil {
				return err
			}
		}
		if lb, err := json.Marshal(links); err == nil {
			if err := fsx.WriteFileAtomic(filepath.Join(paths.Root(), "source_links.json"), lb, 0o644); err != nil {
				return err
			}
		}
		return nil

	case "tvbox":
		p := filepath.Join(paths.Root(), "tvbox.json")
		cur := map[string]json.RawMessage{}
		if b, err := os.ReadFile(p); err == nil && len(bytes.TrimSpace(b)) > 0 {
			_ = json.Unmarshal(b, &cur)
		}
		for k, v := range active {
			if k == "parsers" || k == "parses" {
				continue
			}
			cur[k] = v
		}
		b, err := json.MarshalIndent(cur, "", "  ")
		if err != nil {
			return err
		}
		return fsx.WriteFileAtomic(p, b, 0o644)
	}

	return nil
}

func stripAIKey(raw json.RawMessage) json.RawMessage {
	m := map[string]json.RawMessage{}
	if err := json.Unmarshal(raw, &m); err != nil {
		return raw
	}
	delete(m, "api_key")
	b, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return b
}

func mergeAIKeepLocalKey(localRaw, remoteRaw json.RawMessage) json.RawMessage {
	rm := map[string]json.RawMessage{}
	if err := json.Unmarshal(remoteRaw, &rm); err != nil {
		return remoteRaw
	}
	lm := map[string]json.RawMessage{}
	if len(bytes.TrimSpace(localRaw)) > 0 {
		_ = json.Unmarshal(localRaw, &lm)
	}
	if key, ok := lm["api_key"]; ok {
		rm["api_key"] = key
	} else {
		delete(rm, "api_key")
	}
	b, err := json.Marshal(rm)
	if err != nil {
		return remoteRaw
	}
	return b
}
