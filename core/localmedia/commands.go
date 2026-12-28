package localmedia

import (
	"context"
	"encoding/json"
	"sort"
	"strings"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/emby"
)

// RegisterCommands 注册全部 13 条 localmedia.* Bus 命令，并登记 LocalFS 与 local emby.Backend。
func RegisterCommands() {
	RegisterFS(NewLocalFS())
	emby.RegisterBackend("local", DefaultAdapter())

	bus.Register("localmedia.getSettings", cmdGetSettings)
	bus.Register("localmedia.setSettings", cmdSetSettings)
	bus.Register("localmedia.getSourceConfig", cmdGetSourceConfig)
	bus.Register("localmedia.setSourceConfig", cmdSetSourceConfig)
	bus.Register("localmedia.scan", cmdScan)
	bus.Register("localmedia.cancelScan", cmdCancelScan)
	bus.Register("localmedia.scanStatus", cmdScanStatus)
	bus.Register("localmedia.unmatched", cmdUnmatched)
	bus.Register("localmedia.aiRecognizeUnmatched", cmdAIRecognizeUnmatched)
	bus.Register("localmedia.searchMatch", cmdSearchMatch)
	bus.Register("localmedia.applyMatch", cmdApplyMatch)
	bus.Register("localmedia.reportMediaInfo", cmdReportMediaInfo)
	bus.Register("localmedia.refreshRules", cmdRefreshRules)
}

type settingsResponse struct {
	Threads         int    `json:"threads"`
	AIMode          string `json:"ai_mode"`
	AIModelOverride string `json:"ai_model_override"`
	RulesURL        string `json:"rules_url"`
	RulesVersion    string `json:"rules_version"`
	RulesUpdatedAt  int64  `json:"rules_updated_at"`
}

func buildSettingsResponse(g GlobalSettings) settingsResponse {
	r := CurrentRules()
	return settingsResponse{
		Threads:         g.Threads,
		AIMode:          g.AIMode,
		AIModelOverride: g.AIModelOverride,
		RulesURL:        g.RulesURL,
		RulesVersion:    r.Pack.Version,
		RulesUpdatedAt:  r.UpdatedAt,
	}
}

func cmdGetSettings(_ context.Context, _ int64, _ map[string]any) (any, error) {
	return buildSettingsResponse(DefaultStore().GetSettings()), nil
}

func cmdSetSettings(_ context.Context, _ int64, a map[string]any) (any, error) {
	cur := DefaultStore().GetSettings()
	if v, ok := argInt(a, "threads"); ok {
		cur.Threads = ClampThreads(v)
	}
	if v, ok := argStr(a, "ai_mode"); ok {
		mode := strings.ToLower(strings.TrimSpace(v))
		switch mode {
		case AIModeOff, AIModeFallback, AIModeAlways:
			cur.AIMode = mode
		default:
			return nil, bus.NewErr(bus.EInvalid, "无效的 ai_mode: %s", v)
		}
	}
	if v, ok := argStr(a, "ai_model_override"); ok {
		cur.AIModelOverride = strings.TrimSpace(v)
	}
	if v, ok := argStr(a, "rules_url"); ok {
		cur.RulesURL = strings.TrimSpace(v)
	}
	saved, err := DefaultStore().SaveSettings(cur)
	if err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存刮削设置失败: %v", err)
	}
	return buildSettingsResponse(saved), nil
}

func cmdGetSourceConfig(_ context.Context, _ int64, a map[string]any) (any, error) {
	sid, _ := argStr(a, "server_id")
	if strings.TrimSpace(sid) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 server_id")
	}
	return DefaultStore().GetSourceConfig(sid), nil
}

func cmdSetSourceConfig(_ context.Context, _ int64, a map[string]any) (any, error) {
	sid, _ := argStr(a, "server_id")
	if strings.TrimSpace(sid) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 server_id")
	}
	cur := DefaultStore().GetSourceConfig(sid)
	if v, ok := a["enabled"].(bool); ok {
		cur.Enabled = v
	}
	if rawRoots, ok := a["scan_roots"]; ok {
		if list, ok := toStringSlice(rawRoots); ok {
			cur.ScanRoots = list
		}
	}
	if rawNames, ok := a["scan_root_names"].(map[string]any); ok {
		names := make(map[string]string, len(rawNames))
		for k, v := range rawNames {
			if s, ok := v.(string); ok && strings.TrimSpace(s) != "" {
				names[k] = strings.TrimSpace(s)
			}
		}
		cur.ScanRootNames = names
	}
	if v, ok := argStr(a, "default_view"); ok {
		dv := strings.ToLower(strings.TrimSpace(v))
		if dv != "library" && dv != "folder" {
			return nil, bus.NewErr(bus.EInvalid, "无效的 default_view: %s", v)
		}
		cur.DefaultView = dv
	}
	saved, err := DefaultStore().SaveSourceConfig(sid, cur)
	if err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存源刮削配置失败: %v", err)
	}
	return saved, nil
}

func cmdScan(_ context.Context, _ int64, a map[string]any) (any, error) {
	sid, _ := argStr(a, "server_id")
	if strings.TrimSpace(sid) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 server_id")
	}
	full, _ := a["full"].(bool)
	started, err := DefaultScanner().StartScan(context.Background(), sid, full)
	if err != nil {
		return nil, bus.NewErr(bus.EInternal, "启动扫描失败: %v", err)
	}
	return map[string]any{"started": started}, nil
}

func cmdCancelScan(_ context.Context, _ int64, a map[string]any) (any, error) {
	sid, _ := argStr(a, "server_id")
	if strings.TrimSpace(sid) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 server_id")
	}
	canceled := DefaultScanner().CancelScan(sid)
	return map[string]any{"canceled": canceled}, nil
}

func cmdScanStatus(_ context.Context, _ int64, a map[string]any) (any, error) {
	sid, _ := argStr(a, "server_id")
	if strings.TrimSpace(sid) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 server_id")
	}
	return DefaultScanner().Status(sid), nil
}

func cmdUnmatched(_ context.Context, _ int64, a map[string]any) (any, error) {
	sid, _ := argStr(a, "server_id")
	if strings.TrimSpace(sid) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 server_id")
	}
	var all []FileBinding
	DefaultStore().WithReadIndex(sid, func(idx *MediaIndex) {
		all = make([]FileBinding, 0, len(idx.Unmatched))
		for _, u := range idx.Unmatched {
			all = append(all, *u)
		}
	})
	sort.Slice(all, func(i, j int) bool { return all[i].RelPath < all[j].RelPath })
	total := len(all)
	start, _ := argInt(a, "start")
	limit, hasLimit := argInt(a, "limit")
	if start < 0 {
		start = 0
	}
	if start > total {
		start = total
	}
	end := total
	if hasLimit && limit > 0 && start+limit < end {
		end = start + limit
	}
	items := all[start:end]
	if items == nil {
		items = []FileBinding{}
	}
	return map[string]any{"items": items, "total": total}, nil
}

func cmdAIRecognizeUnmatched(_ context.Context, _ int64, a map[string]any) (any, error) {
	sid, _ := argStr(a, "server_id")
	sid = strings.TrimSpace(sid)
	if sid == "" {
		if acc := config.Current().ActiveAccount(); acc != nil {
			sid = strings.TrimSpace(acc.Server)
		}
	}
	if sid == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 server_id 且当前无活跃源")
	}
	started, total, err := DefaultScanner().AIRecognizeUnmatched(context.Background(), sid)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "%s", err.Error())
	}
	return map[string]any{"started": started, "total": total}, nil
}

func cmdSearchMatch(ctx context.Context, _ int64, a map[string]any) (any, error) {
	query, _ := argStr(a, "query")
	if strings.TrimSpace(query) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 query")
	}
	mediaType, _ := argStr(a, "media_type")
	year, _ := argInt(a, "year")
	cands, err := DefaultScanner().TMDB.Search(ctx, query, mediaType, year)
	if err != nil {
		return nil, bus.NewErr(bus.EUpstream, "TMDB 搜索失败: %v", err)
	}
	if cands == nil {
		cands = []MatchCandidate{}
	}
	return map[string]any{"candidates": cands}, nil
}

func cmdApplyMatch(ctx context.Context, _ int64, a map[string]any) (any, error) {
	sid, _ := argStr(a, "server_id")
	if strings.TrimSpace(sid) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 server_id")
	}
	targetID, _ := argStr(a, "target_id")
	fileIDs, _ := toStringSlice(a["file_ids"])
	mediaType, _ := argStr(a, "media_type")
	tmdbID, ok := argInt64(a, "tmdb_id")
	if !ok || tmdbID <= 0 {
		return nil, bus.NewErr(bus.EInvalid, "缺少有效的 tmdb_id")
	}
	season, _ := argInt(a, "season")
	episode, _ := argInt(a, "episode")

	newID, err := DefaultScanner().ApplyManualMatch(ctx, sid, targetID, fileIDs, mediaType, tmdbID, season, episode)
	if err != nil {
		return nil, bus.NewErr(bus.EUpstream, "应用匹配失败: %v", err)
	}
	return map[string]any{"ok": true, "new_item_id": newID}, nil
}

func cmdReportMediaInfo(_ context.Context, _ int64, a map[string]any) (any, error) {
	raw, err := json.Marshal(a)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "参数序列化失败: %v", err)
	}
	var rep MediaInfoReport
	if err := json.Unmarshal(raw, &rep); err != nil {
		return nil, bus.NewErr(bus.EInvalid, "参数解析失败: %v", err)
	}
	updated, err := ReportMediaInfo(DefaultStore(), rep)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "%v", err)
	}
	return map[string]any{"updated": updated}, nil
}

func cmdRefreshRules(ctx context.Context, _ int64, _ map[string]any) (any, error) {
	g := DefaultStore().GetSettings()
	ver, updated, err := RefreshRules(ctx, g.RulesURL, nil)
	if err != nil {
		return nil, bus.NewErr(bus.EUpstream, "更新规则包失败: %v", err)
	}
	return map[string]any{"version": ver, "updated": updated}, nil
}

func argStr(a map[string]any, k string) (string, bool) {
	v, ok := a[k].(string)
	return v, ok
}

func argInt(a map[string]any, k string) (int, bool) {
	switch v := a[k].(type) {
	case float64:
		return int(v), true
	case int:
		return v, true
	case int64:
		return int(v), true
	default:
		return 0, false
	}
}

func argInt64(a map[string]any, k string) (int64, bool) {
	switch v := a[k].(type) {
	case float64:
		return int64(v), true
	case int:
		return int64(v), true
	case int64:
		return v, true
	default:
		return 0, false
	}
}

func toStringSlice(v any) ([]string, bool) {
	switch list := v.(type) {
	case []string:
		return list, true
	case []any:
		out := make([]string, 0, len(list))
		for _, item := range list {
			if s, ok := item.(string); ok {
				out = append(out, s)
			}
		}
		return out, true
	default:
		return nil, false
	}
}
