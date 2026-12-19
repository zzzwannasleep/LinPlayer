package history

// `emby.watchHistory*` 命令。
//
// ★ 命令名归在 `emby.*` 而不是 `history.*` —— 这是**契约里定死的**
// (`docs/go-migration/COMMANDS.md`),不是随手划的。改名会让三端绑定一起对不上。

import (
	"context"
	"encoding/json"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/emby"
	"linplayer/core/system"
)

// HistoryListItem 面向 UI 的观看历史列表项：完全保留 Record 原有 JSON 字段，
// 并增量附带 server_name（来源已移除时为「已移除服务器」并置 removed=true）。
type HistoryListItem struct {
	Record
	ServerName string `json:"server_name"`
	Removed    bool   `json:"removed,omitempty"`
}

func identityServerOf(s *emby.Session) string {
	if s == nil {
		return ""
	}
	return ResolveCanonicalServer(config.Snapshot(), s.Server)
}

func resolveAccountByServer(cfg *config.AppConfig, rawServer string) *config.Account {
	if cfg == nil || rawServer == "" {
		return nil
	}
	if acc := cfg.Resolve(rawServer); acc != nil {
		return acc
	}
	want := config.CanonicalServer(rawServer)
	for i := range cfg.AccountList {
		acc := &cfg.AccountList[i]
		if config.CanonicalServer(acc.Server) == want {
			return acc
		}
		for _, l := range acc.Lines {
			if config.CanonicalServer(l.URL) == want {
				return acc
			}
		}
		if config.CanonicalServer(acc.ActiveLineURL()) == want {
			return acc
		}
	}
	return nil
}

func decorateRecords(records []Record) []HistoryListItem {
	cfg := config.Snapshot()
	out := make([]HistoryListItem, 0, len(records))
	for _, r := range records {
		srv := ServerFromScope(r.ScopeKey)
		item := HistoryListItem{Record: r}
		if acc := resolveAccountByServer(cfg, srv); acc != nil {
			item.ServerName = acc.DisplayName()
		} else {
			item.ServerName = "已移除服务器"
			item.Removed = true
		}
		out = append(out, item)
	}
	return out
}

var store *Store

// Store 返回进程级的那一个。播放链路要用它落记录。
func Shared() *Store {
	if store == nil {
		store = Default()
	}
	return store
}

// SetShared 换掉进程级实例。**只给测试用。**
func SetShared(s *Store) { store = s }

// markPlayedLocally 用户在界面上手动标了「已看 / 未看」之后,把本地观看记录也改掉。
//
// ☠☠ **不改的后果是两条静默的错路**:
//
//	· 跨服续播:本地记录还停在旧进度上,换一台服务器接着看会从那个旧位置起播
//	· 跨服回传:把那个旧进度写回**别人的服务器**
//
// 两条都不报错,用户只会觉得「标了没用」。
//
// ★ 要先把条目**带 HistoryFields 取回来**:少了 ProviderIds / PresentationUniqueKey / Path,
//
//	指纹会静默降级到「剧名+季集号」,记录落到一个和播放时不同的 canonicalKey 上 ——
//	于是本地存了两条,而续播读的是另一条。
//
// ★ 取不到就**只写服务器不写本地**,并且留一条日志。悄悄失败的话,
//
//	本地和服务器从此对不上,而没有任何东西说过这件事。
func markPlayedLocally(ctx context.Context, s *emby.Session, itemID string, played bool) {
	it, err := emby.NewClient(system.Version).ItemForHistory(ctx, s, itemID)
	if err != nil || it == nil {
		bus.Logf("warn", "标记已看/未看:本地记录没跟上(取条目失败 item=%s): %v", itemID, err)
		return
	}
	cand := CandidateFromItem(*it)
	if _, ok := MediaKindFromItemType(cand.Type); !ok {
		return // 剧 / 季 / 合集这类不落记录,和 Capture 的口径一致
	}
	rec := Shared().Capture(CaptureOpts{
		ScopeKey:     ScopeKey(identityServerOf(s), s.UserID),
		Candidate:    cand,
		SeriesTmdbID: seriesTmdbOf(ctx, s, cand),
		Source:       SourceInternal,
		ForcePlayed:  &played,
		Force:        true, // 用户的动作,不许被 10 秒节流吃掉
	})
	if rec != nil {
		SharedWriteback().EnqueueFromRecord(*rec)
	}
}

// seriesTmdbOf 分集要带剧的 TMDB id,否则跨服匹配降级。取不到就算了(返回 nil)。
func seriesTmdbOf(ctx context.Context, s *emby.Session, c Candidate) *string {
	if c.SeriesID == nil || *c.SeriesID == "" {
		return nil
	}
	return emby.NewClient(system.Version).SeriesTmdbID(ctx, s, *c.SeriesID)
}

// RegisterCommands 由 lp_init 调用。
func RegisterCommands() {
	store = Default()
	if migrated, merged, err := store.MigrateScopes(config.Snapshot().AccountList); err != nil {
		bus.Logf("warn", "watch_history 启动 ScopeKey 迁移失败: %v", err)
	} else if migrated > 0 || merged > 0 {
		bus.Logf("info", "watch_history 启动 ScopeKey 迁移完成: migrated=%d merged=%d", migrated, merged)
	}
	emby.OnPlayedChanged = markPlayedLocally
	SharedWriteback().Start()

	// watchHistoryList 观看记录列表。
	//
	// current_only=true 只看当前服务器的;false 给全部(设置页的「观看记录」页要全部,
	// 因为跨服记录正是那一页存在的理由)。
	bus.Register("emby.watchHistoryList", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		if only, _ := a["current_only"].(bool); only {
			acc := config.Snapshot().ActiveAccount()
			if acc == nil {
				return []HistoryListItem{}, nil
			}
			return decorateRecords(Shared().LoadScope(ScopeKey(acc.Server, acc.UserID))), nil
		}
		return decorateRecords(Shared().LoadAll()), nil
	})

	bus.Register("emby.watchHistoryDelete", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		id, _ := a["record_id"].(string)
		if id == "" {
			return nil, bus.NewErr(bus.EInvalid, "缺少 record_id")
		}
		if err := Shared().DeleteRecord(id); err != nil {
			return nil, bus.NewErr(bus.EInternal, "删除失败: %v", err)
		}
		return map[string]any{"deleted": id}, nil
	})

	// watchHistoryClear 清空。
	//
	// ★ 这是**不可逆**的:观看记录只在本地,删了服务器上也没有备份。
	//   调用方必须先弹二次确认 —— 核心层这里不拦(拦了就没法做「设置页里带确认的清空」),
	//   但返回体里带上删了多少条,让 UI 能说清楚。
	bus.Register("emby.watchHistoryClear", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		n := len(Shared().LoadAll())
		if err := Shared().ClearAll(); err != nil {
			return nil, bus.NewErr(bus.EInternal, "清空失败: %v", err)
		}
		return map[string]any{"cleared": n}, nil
	})

	registerRestoreCommands()
	registerWritebackCommands()
}

// sessionOf 从参数里取会话;缺了就回落到当前活跃账号。
//
// ★ HTTP 请求地址使用 acc.ActiveLineURL()（兼容备用线与 CF 优选），
//   而 ScopeKey 统一通过 identityServerOf(s) 还原为账号规范主键 acc.Server。
func sessionOf(a map[string]any) (*emby.Session, error) {
	get := func(k string) string { v, _ := a[k].(string); return v }
	s := &emby.Session{
		Server: get("server"), Token: get("token"),
		UserID: get("user_id"), DeviceID: get("device_id"),
	}
	if s.Server != "" && s.UserID != "" {
		return s, nil
	}
	c := config.Snapshot()
	acc := c.ActiveAccount()
	if acc == nil {
		return nil, bus.NewErr(bus.EInvalid, "没有活跃的服务器账号")
	}
	return &emby.Session{
		Server: acc.ActiveLineURL(), Token: acc.Token,
		UserID: acc.UserID, DeviceID: c.DeviceID,
		SourceKind: acc.SourceKind(),
	}, nil
}

func intArg(a map[string]any, key string, def int) int {
	switch v := a[key].(type) {
	case float64:
		return int(v)
	case int:
		return v
	case int64:
		return int(v)
	case json.Number:
		if i, err := v.Int64(); err == nil {
			return int(i)
		}
	}
	return def
}

func registerRestoreCommands() {
	// emby.watchHistoryScanRestore —— 换服 / 重装后把本地记录推回服务器（支持 offset/limit 分页）。
	//
	// ★★ 报告里的 errors / truncated / next_offset / total_records 一定要透出去。
	// ★ prompt_candidates 是**要用户拍板**的那一批(可能匹配但不确定),
	//   调用方拿去逐条问,确认了再调 watchHistoryRestoreCandidate。
	bus.Register("emby.watchHistoryScanRestore", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		s, err := sessionOf(a)
		if err != nil {
			return nil, err
		}
		offset := intArg(a, "offset", 0)
		limit := intArg(a, "limit", MaxScanRecords)
		return ScanRestorePage(ctx, emby.Default(), s, Shared(), ScopeKey(identityServerOf(s), s.UserID), offset, limit), nil
	})

	// emby.watchHistoryRestoreCandidate —— 用户确认了某条候选,真的写回去。
	bus.Register("emby.watchHistoryRestoreCandidate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		raw, err := json.Marshal(a["candidate"])
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "candidate 不合法: %v", err)
		}
		var cand RestoreCandidate
		if json.Unmarshal(raw, &cand) != nil || cand.MatchedItem.ID == "" {
			return nil, bus.NewErr(bus.EInvalid, "candidate 不合法(缺 matched_item.id)")
		}
		s, err := sessionOf(a)
		if err != nil {
			return nil, err
		}
		done, err := RestoreOne(ctx, emby.Default(), s, Shared(), cand)
		if err != nil {
			return nil, bus.NewErr(bus.ENetwork, "%v", err)
		}
		// ★ 「写成功了」和「没什么可写」要分开:后者不是失败,
		//   但界面不能说「已恢复」——那条记录压根没有进度可写。
		return map[string]any{"restored": done}, nil
	})
}
