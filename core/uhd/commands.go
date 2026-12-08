package uhd

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"

	"linplayer/core/account"
	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/net/localserve"
	"linplayer/core/net/tlspolicy"
)

func strArg(a map[string]any, k string) string {
	v, _ := a[k].(string)
	return v
}

func intArg(a map[string]any, k string, def int) int {
	if v, ok := a[k].(float64); ok {
		return int(v)
	}
	return def
}

func int64Arg(a map[string]any, k string, def int64) int64 {
	if v, ok := a[k].(float64); ok {
		return int64(v)
	}
	return def
}

func boolArg(a map[string]any, k string) (bool, bool) {
	v, ok := a[k].(bool)
	return v, ok
}

func classifyUHDErr(err error) error {
	if err == nil {
		return nil
	}
	if ae, ok := err.(*APIError); ok {
		switch ae.Status {
		case 400:
			return bus.NewErr(bus.EInvalid, "%s", ae.Msg)
		case 401, 403:
			return bus.NewErr(bus.EAuth, "%s", ae.Msg)
		case 404:
			return bus.NewErr(bus.ENotFound, "%s", ae.Msg)
		case 409:
			return bus.NewErr(bus.EInvalid, "%s", ae.Msg)
		case 429:
			return &bus.Err{Code: bus.EUpstream, Msg: ae.Msg, Retryable: true}
		default:
			if ae.Status >= 500 {
				return &bus.Err{Code: bus.EUpstream, Msg: ae.Msg, Retryable: true}
			}
			return bus.NewErr(bus.EUpstream, "%s", ae.Msg)
		}
	}
	return &bus.Err{Code: bus.ENetwork, Msg: err.Error(), Retryable: true}
}

func activeUHDAccount(a map[string]any) (*config.Account, error) {
	c := config.Current()
	var acc *config.Account
	if sid := strArg(a, "server_id"); sid != "" {
		acc = c.Resolve(sid)
	} else {
		acc = c.ActiveAccount()
	}
	if acc == nil || !acc.IsUHD() {
		return nil, bus.NewErr(bus.EAuth, "当前没有活跃的 UHD 账号")
	}
	return acc, nil
}

func teamAPIKeyOf(acc *config.Account) string {
	if acc == nil {
		return ""
	}
	raw := acc.RestValue("uhd_team_api_key")
	if len(raw) == 0 {
		return ""
	}
	var s string
	if json.Unmarshal(raw, &s) == nil {
		return strings.TrimSpace(s)
	}
	return ""
}

func finalizeUHDLogin(ctx context.Context, uhdBase, username, password, displayName, token, expiresAt string) (map[string]any, error) {
	c := config.Current()
	acc := config.Account{
		Server:   uhdBase,
		Token:    token,
		UserName: strings.TrimSpace(username),
		Name:     strings.TrimSpace(displayName),
	}
	if acc.Name == "" {
		acc.Name = "UHD"
	}
	if password != "" {
		pw := password
		acc.Password = &pw
	}
	acc.SetRestValue("source_kind", "uhd")
	acc.SetRestValue("uhd_mode", "normal")
	if expiresAt != "" {
		acc.SetRestValue("uhd_expires_at", expiresAt)
	}

	// 登录后立即拉取 UHD 播放线路（UHD_BASE -> API_BASE）
	_, _ = defaultAdapter.SyncLines(ctx, &acc)
	apiBase := acc.ActiveLineURL()

	// 顺手获取 user_id 与当前馆模式（失败不阻断登录）
	if tr, err := defaultAdapter.client.Traffic(ctx, apiBase, token); err == nil && tr != nil && tr.UserID != "" {
		acc.UserID = tr.UserID
	} else if sub, err := defaultAdapter.client.Subscription(ctx, apiBase, token); err == nil && sub != nil && sub.UserID != "" {
		acc.UserID = sub.UserID
	}
	if acc.UserID == "" {
		if acc.UserName != "" {
			acc.UserID = acc.UserName
		} else {
			acc.UserID = "uhd-user"
		}
	}
	if lib, err := defaultAdapter.client.LibraryPrefs(ctx, apiBase, token); err == nil && lib != nil && lib.Preferences.Mode != "" {
		acc.SetRestValue("uhd_mode", lib.Preferences.Mode)
	}

	c.Upsert(acc)
	// Upsert 保留旧 rest 时要确保 source_kind 写入为 uhd
	if saved := c.Find(uhdBase); saved != nil {
		saved.SetRestValue("source_kind", "uhd")
		if len(acc.Lines) > 0 {
			saved.Lines = acc.Lines
			saved.ActiveLine = acc.ActiveLine
		}
		if acc.UserID != "" {
			saved.UserID = acc.UserID
		}
		if acc.UserName != "" {
			saved.UserName = acc.UserName
		}
		if displayName != "" {
			saved.Name = strings.TrimSpace(displayName)
		}
	}
	if err := c.Save(); err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存 UHD 账号失败: %v", err)
	}

	account.SyncImageAllowlist()
	tlspolicy.Set(c.InsecureHosts())
	localserve.AllowDefault(uhdBase, http.Header{"Authorization": {token}})
	for _, l := range acc.Lines {
		localserve.AllowDefault(l.URL, http.Header{"Authorization": {token}})
	}
	// 自动将 UHD 官方弹幕 API 回填到软件弹幕源配置，用户无需手动复制填写
	danmuURL := SyncDanmuSource(&acc)

	return map[string]any{
		"server":      uhdBase,
		"api_base":    apiBase,
		"danmu_url":   danmuURL,
		"user_id":     acc.UserID,
		"user_name":   acc.UserName,
		"expires_at":  expiresAt,
		"line_count":  len(acc.Lines),
		"source_kind": "uhd",
	}, nil
}

// RegisterCommands 注册全套 uhd.* 命令并激活 UHD 适配钩子。
func RegisterCommands() {
	initAdapter()

	// ---- 1. 认证与授权 ----
	bus.Register("uhd.login", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		uhdBase, err := NormBase(strArg(a, "server"))
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "%v", err)
		}
		user := strings.TrimSpace(strArg(a, "username"))
		pass := strArg(a, "password")
		if user == "" || pass == "" {
			return nil, bus.NewErr(bus.EInvalid, "请填写用户名和密码")
		}
		res, err := defaultAdapter.client.Login(ctx, uhdBase, user, pass)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return finalizeUHDLogin(ctx, uhdBase, user, pass, strArg(a, "name"), res.Token, res.ExpiresAt)
	})

	bus.Register("uhd.loginCode", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		uhdBase, err := NormBase(strArg(a, "server"))
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "%v", err)
		}
		code := strArg(a, "code")
		res, err := defaultAdapter.client.LoginCode(ctx, uhdBase, code)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return finalizeUHDLogin(ctx, uhdBase, "", "", strArg(a, "name"), res.Token, res.ExpiresAt)
	})

	bus.Register("uhd.buildAuthorizeUrl", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		authURL, state, err := BuildAuthorizeURL(strArg(a, "server"), strArg(a, "callback"), strArg(a, "client"))
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "%v", err)
		}
		return map[string]any{"url": authURL, "state": state}, nil
	})

	bus.Register("uhd.logout", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		WatchParty().Disconnect("已退出登录")
		_ = defaultAdapter.client.Logout(ctx, acc.ActiveLineURL(), acc.Token)
		return map[string]any{"ok": true}, nil
	})

	// ---- 2. 流量与套餐 ----
	bus.Register("uhd.traffic", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		// 顺便刷新并确保 UHD 弹幕 API 已回填到当前活动线路
		SyncDanmuSource(acc)
		out, err := defaultAdapter.client.Traffic(ctx, acc.ActiveLineURL(), acc.Token)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		if out != nil && out.UserID != "" && acc.UserID != out.UserID {
			acc.UserID = out.UserID
			_ = config.Current().Save()
		}
		return out, nil
	})

	bus.Register("uhd.subscription", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		out, err := defaultAdapter.client.Subscription(ctx, acc.ActiveLineURL(), acc.Token)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return out, nil
	})

	// ---- 3. 馆模式（普通馆/动画馆）与个人合集排列 ----
	bus.Register("uhd.getLibraryPrefs", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		out, err := defaultAdapter.client.LibraryPrefs(ctx, acc.ActiveLineURL(), acc.Token)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		if out != nil && out.Preferences.Mode != "" {
			acc.SetRestValue("uhd_mode", out.Preferences.Mode)
			_ = config.Current().Save()
		}
		return out, nil
	})

	bus.Register("uhd.setLibraryPrefs", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		mode := strArg(a, "mode")
		if mode != "normal" && mode != "anime" {
			mode = "normal"
		}
		var ids []string
		includeIDs := false
		if raw, exists := a["collection_ids"]; exists && raw != nil {
			includeIDs = true
			ids = []string{}
			if arr, ok := raw.([]any); ok {
				for _, x := range arr {
					if s, ok := x.(string); ok && s != "" {
						ids = append(ids, s)
					}
				}
			}
		}
		out, err := defaultAdapter.client.UpdateLibraryPrefs(ctx, acc.ActiveLineURL(), acc.Token, mode, ids, includeIDs)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		if out != nil && out.Mode != "" {
			acc.SetRestValue("uhd_mode", out.Mode)
		} else {
			acc.SetRestValue("uhd_mode", mode)
		}
		_ = config.Current().Save()
		return out, nil
	})

	// ---- 4. 30 日热播与 7 日放送日历 ----
	bus.Register("uhd.hot", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		mode := strArg(a, "mode")
		if mode == "" {
			mode = AccountMode(acc)
		}
		items, err := defaultAdapter.client.Hot(ctx, acc.ActiveLineURL(), acc.Token, mode, strArg(a, "type"), intArg(a, "limit", 30))
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		apiBase := acc.ActiveLineURL()
		mapped := make([]any, 0, len(items))
		for _, m := range items {
			mapped = append(mapped, defaultAdapter.summaryToEmbyItem(apiBase, m))
		}
		return mapped, nil
	})

	bus.Register("uhd.calendarDays", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		mode := strArg(a, "mode")
		if mode == "" {
			mode = AccountMode(acc)
		}
		days, err := defaultAdapter.client.CalendarDays(ctx, acc.ActiveLineURL(), acc.Token, mode)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return days, nil
	})

	bus.Register("uhd.calendarItems", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		mode := strArg(a, "mode")
		if mode == "" {
			mode = AccountMode(acc)
		}
		wd := intArg(a, "weekday", 1)
		items, err := defaultAdapter.client.CalendarItems(ctx, acc.ActiveLineURL(), acc.Token, mode, wd)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		apiBase := acc.ActiveLineURL()
		for i := range items {
			defaultAdapter.remember(items[i].ID, itemMeta{Kind: "tv"})
			items[i].PosterURL = ResolveImageURL(apiBase, items[i].PosterURL)
			items[i].FanartURL = ResolveImageURL(apiBase, items[i].FanartURL)
		}
		return items, nil
	})

	// ---- 5. 线路测速（MEDIA_BASE）----
	bus.Register("uhd.speedTestNetworkInfo", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		mediaBase, err := defaultAdapter.ResolveMediaBase(ctx, acc, strArg(a, "domain_id"))
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		info, err := defaultAdapter.client.SpeedTestNetworkInfo(ctx, mediaBase, acc.Token)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return info, nil
	})

	bus.Register("uhd.speedTestRun", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		domainID := strArg(a, "domain_id")
		domainName := strArg(a, "domain_name")
		if domainID == "" {
			domainID = acc.ActiveLineID()
		}
		if domainName == "" {
			for _, l := range acc.Lines {
				if l.ID == domainID {
					domainName = l.Name
					break
				}
			}
		}
		sizeMiB := intArg(a, "size_mib", 32)
		mediaBase, err := defaultAdapter.ResolveMediaBase(ctx, acc, domainID)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		res, err := defaultAdapter.client.RunSpeedTest(ctx, mediaBase, acc.Token, domainID, domainName, sizeMiB,
			func(downloaded, total int64, instMbps float64) {
				bus.Emit("uhd.speedTestProgress", map[string]any{
					"domain_id":        domainID,
					"downloaded_bytes": downloaded,
					"total_bytes":      total,
					"inst_mbps":        instMbps,
				}, "uhd.speedTestProgress")
			})
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return res, nil
	})

	// ---- 6. 同看（Watch Party HTTP + WebSocket）----
	bus.Register("uhd.watchPartyCreate", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		apiBase := acc.ActiveLineURL()
		assetID := strings.TrimSpace(strArg(a, "asset_id"))
		itemID := strings.TrimSpace(strArg(a, "item_id"))

		// 若传了 item_id，校验传入的 asset_id 是否真的属于该条目（防止残留旧片源 ID 导致 404）；
		// 未命中或未传 asset_id 时，依次尝试 Movie -> Episode -> TV 首季首集解析有效 video asset_id。
		if itemID != "" {
			resolveItemAssets := func(id string) *AssetResponse {
				if ar, aerr := defaultAdapter.client.MovieAssets(ctx, apiBase, acc.Token, id); aerr == nil && ar != nil && len(ar.Videos) > 0 {
					return ar
				}
				if ar, aerr := defaultAdapter.client.EpisodeAssets(ctx, apiBase, acc.Token, id); aerr == nil && ar != nil && len(ar.Videos) > 0 {
					return ar
				}
				// 兜底：若传进来的是剧集 Series ID，自动取第一季第一集
				if seasons, serr := defaultAdapter.client.TVSeasons(ctx, apiBase, acc.Token, id); serr == nil && len(seasons) > 0 {
					if eps, eerr := defaultAdapter.client.SeasonEpisodes(ctx, apiBase, acc.Token, id, seasons[0].ID, 1, 20); eerr == nil && eps != nil && len(eps.Items) > 0 {
						if ar, aerr := defaultAdapter.client.EpisodeAssets(ctx, apiBase, acc.Token, eps.Items[0].ID); aerr == nil && ar != nil && len(ar.Videos) > 0 {
							return ar
						}
					}
				}
				return nil
			}
			if ar := resolveItemAssets(itemID); ar != nil {
				matched := false
				if assetID != "" {
					for _, v := range ar.Videos {
						if v.AssetID == assetID {
							matched = true
							break
						}
					}
				}
				if !matched {
					assetID = ar.Videos[0].AssetID
				}
			}
		}
		if assetID == "" {
			return nil, bus.NewErr(bus.EInvalid, "缺少有效视频版本（请先选择具体影片或分集）")
		}
		// 确保 acc.UserID 是真实 ULID，才能准确判定房主身份
		if acc.UserID == "" || acc.UserID == acc.UserName {
			if tr, terr := defaultAdapter.client.Traffic(ctx, apiBase, acc.Token); terr == nil && tr != nil && tr.UserID != "" {
				acc.UserID = tr.UserID
				_ = config.Current().Save()
			}
		}
		created, err := defaultAdapter.client.WatchPartyCreate(ctx, apiBase, acc.Token, assetID, intArg(a, "max_members", 10))
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		if err := WatchParty().Connect(apiBase, acc.Token, acc.UserID, created.ID, created.Invite); err != nil {
			return nil, bus.NewErr(bus.ENetwork, "房间已创建（邀请码 %s），但实时通道连接失败: %v", created.Invite, err)
		}
		return created, nil
	})

	bus.Register("uhd.watchPartyJoin", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		apiBase := acc.ActiveLineURL()
		invite := strings.ReplaceAll(strings.TrimSpace(strArg(a, "invite")), " ", "")
		if invite == "" {
			return nil, bus.NewErr(bus.EInvalid, "请输入 8 位邀请码")
		}
		if acc.UserID == "" || acc.UserID == acc.UserName {
			if tr, terr := defaultAdapter.client.Traffic(ctx, apiBase, acc.Token); terr == nil && tr != nil && tr.UserID != "" {
				acc.UserID = tr.UserID
				_ = config.Current().Save()
			}
		}
		joined, err := defaultAdapter.client.WatchPartyJoin(ctx, apiBase, acc.Token, invite)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		if err := WatchParty().Connect(apiBase, acc.Token, acc.UserID, joined.ID, invite); err != nil {
			return nil, bus.NewErr(bus.ENetwork, "已加入房间，但实时通道连接失败: %v", err)
		}
		return joined, nil
	})

	bus.Register("uhd.watchPartyStatus", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return WatchParty().Snapshot(), nil
	})

	bus.Register("uhd.watchPartyControl", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		payload := map[string]any{}
		for k, v := range a {
			payload[k] = v
		}
		if err := WatchParty().Send(payload); err != nil {
			return nil, bus.NewErr(bus.ENetwork, "%v", err)
		}
		return map[string]any{"ok": true}, nil
	})

	bus.Register("uhd.watchPartyLeave", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			WatchParty().Disconnect("已离开房间")
			return map[string]any{"ok": true}, nil
		}
		roomID := strArg(a, "room_id")
		if roomID == "" {
			if snap := WatchParty().Snapshot(); snap != nil {
				roomID = snap.ID
			}
		}
		if roomID != "" {
			_ = defaultAdapter.client.WatchPartyLeave(ctx, acc.ActiveLineURL(), acc.Token, roomID)
		}
		WatchParty().Disconnect("已离开房间")
		return map[string]any{"ok": true}, nil
	})

	bus.Register("uhd.watchPartyKick", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		roomID := strArg(a, "room_id")
		if roomID == "" {
			if snap := WatchParty().Snapshot(); snap != nil {
				roomID = snap.ID
			}
		}
		if err := defaultAdapter.client.WatchPartyKick(ctx, acc.ActiveLineURL(), acc.Token, roomID, strArg(a, "user_id")); err != nil {
			return nil, classifyUHDErr(err)
		}
		return map[string]any{"ok": true}, nil
	})

	bus.Register("uhd.watchPartySetLocked", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		roomID := strArg(a, "room_id")
		if roomID == "" {
			if snap := WatchParty().Snapshot(); snap != nil {
				roomID = snap.ID
			}
		}
		locked, _ := boolArg(a, "locked")
		if err := defaultAdapter.client.WatchPartySetLocked(ctx, acc.ActiveLineURL(), acc.Token, roomID, locked); err != nil {
			return nil, classifyUHDErr(err)
		}
		return map[string]any{"locked": locked}, nil
	})

	bus.Register("uhd.watchPartyTransferHost", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		roomID := strArg(a, "room_id")
		if roomID == "" {
			if snap := WatchParty().Snapshot(); snap != nil {
				roomID = snap.ID
			}
		}
		if err := defaultAdapter.client.WatchPartyTransferHost(ctx, acc.ActiveLineURL(), acc.Token, roomID, strArg(a, "user_id")); err != nil {
			return nil, classifyUHDErr(err)
		}
		return map[string]any{"ok": true}, nil
	})

	bus.Register("uhd.watchPartyClose", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			WatchParty().Disconnect("已解散房间")
			return map[string]any{"ok": true}, nil
		}
		roomID := strArg(a, "room_id")
		if roomID == "" {
			if snap := WatchParty().Snapshot(); snap != nil {
				roomID = snap.ID
			}
		}
		if roomID != "" {
			if err := defaultAdapter.client.WatchPartyClose(ctx, acc.ActiveLineURL(), acc.Token, roomID); err != nil {
				return nil, classifyUHDErr(err)
			}
		}
		WatchParty().Disconnect("已解散房间")
		return map[string]any{"ok": true}, nil
	})

	// ---- 7. 团队管理 v2（/api/v2/team/*）----
	bus.Register("uhd.teamSetApiKey", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return nil, err
		}
		key := strings.TrimSpace(strArg(a, "api_key"))
		acc.SetRestValue("uhd_team_api_key", key)
		if err := config.Current().Save(); err != nil {
			return nil, bus.NewErr(bus.EInternal, "保存团队 API Key 失败: %v", err)
		}
		return map[string]any{"has_key": key != ""}, nil
	})

	bus.Register("uhd.teamHasApiKey", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return map[string]any{"has_key": false}, nil
		}
		return map[string]any{"has_key": teamAPIKeyOf(acc) != ""}, nil
	})

	requireTeam := func(a map[string]any) (string, string, error) {
		acc, err := activeUHDAccount(a)
		if err != nil {
			return "", "", err
		}
		key := teamAPIKeyOf(acc)
		if key == "" {
			return "", "", bus.NewErr(bus.EAuth, "请先填写团队主的平台 API Key（账号安全页生成，不能使用流媒体 Token）")
		}
		return acc.ActiveLineURL(), key, nil
	}

	bus.Register("uhd.teamOverview", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		out, err := defaultAdapter.client.TeamOverview(ctx, base, key)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return out, nil
	})

	bus.Register("uhd.teamUpdateSettings", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		var limitPtr *int
		if v, ok := a["active_video_delivery_limit"].(float64); ok {
			n := int(v)
			limitPtr = &n
		}
		var dlPtr *bool
		if v, ok := boolArg(a, "allow_download"); ok {
			dlPtr = &v
		}
		out, err := defaultAdapter.client.TeamUpdateSettings(ctx, base, key, limitPtr, dlPtr)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return out, nil
	})

	bus.Register("uhd.teamCollections", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		out, err := defaultAdapter.client.TeamCollections(ctx, base, key)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		for i := range out {
			out[i].PosterURL = ResolveImageURL(base, out[i].PosterURL)
		}
		return out, nil
	})

	bus.Register("uhd.teamUploadCollectionCover", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		id := strArg(a, "collection_id")
		fp := strArg(a, "file_path")
		if id == "" || fp == "" {
			return nil, bus.NewErr(bus.EInvalid, "缺少 collection_id 或 file_path")
		}
		poster, err := defaultAdapter.client.TeamUploadCollectionCover(ctx, base, key, id, fp)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return map[string]any{"poster_url": ResolveImageURL(base, poster)}, nil
	})

	bus.Register("uhd.teamDeleteCollectionCover", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		if err := defaultAdapter.client.TeamDeleteCollectionCover(ctx, base, key, strArg(a, "collection_id")); err != nil {
			return nil, classifyUHDErr(err)
		}
		return map[string]any{"ok": true}, nil
	})

	bus.Register("uhd.teamMembers", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		var expPtr *bool
		if v, ok := boolArg(a, "expired"); ok {
			expPtr = &v
		}
		out, err := defaultAdapter.client.TeamMembers(ctx, base, key,
			strArg(a, "q"), expPtr, strArg(a, "sort_by"), strArg(a, "sort_order"),
			intArg(a, "limit", 50), strArg(a, "cursor"))
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return out, nil
	})

	bus.Register("uhd.teamCreateMember", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		in := CreateTeamMemberInput{
			Username:          strings.TrimSpace(strArg(a, "username")),
			Password:          strArg(a, "password"),
			ExpiresAt:         strings.TrimSpace(strArg(a, "expires_at")),
			TrafficLimitBytes: int64Arg(a, "traffic_limit_bytes", 0),
		}
		if v, ok := a["renew_day"].(float64); ok && int(v) >= 1 && int(v) <= 31 {
			n := int(v)
			in.RenewDay = &n
		}
		if v, ok := a["active_video_delivery_limit"].(float64); ok {
			n := int(v)
			in.ActiveVideoDeliveryLimit = &n
		}
		if v, ok := boolArg(a, "allow_download"); ok {
			in.AllowDownload = &v
		}
		out, err := defaultAdapter.client.TeamCreateMember(ctx, base, key, in)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return out, nil
	})

	bus.Register("uhd.teamGetMember", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		out, err := defaultAdapter.client.TeamGetMember(ctx, base, key, strArg(a, "member_id"))
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return out, nil
	})

	bus.Register("uhd.teamUpdateMember", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		in := UpdateTeamMemberInput{}
		if v := strings.TrimSpace(strArg(a, "expires_at")); v != "" {
			in.ExpiresAt = &v
		}
		if v, ok := a["traffic_limit_bytes"].(float64); ok && v > 0 {
			n := int64(v)
			in.TrafficLimitBytes = &n
		}
		if v, ok := a["renew_day"].(float64); ok && int(v) >= 1 && int(v) <= 31 {
			n := int(v)
			in.RenewDay = &n
		}
		if v, ok := a["active_video_delivery_limit"].(float64); ok {
			n := int(v)
			in.ActiveVideoDeliveryLimit = &n
		}
		if v, ok := boolArg(a, "allow_download"); ok {
			in.AllowDownload = &v
		}
		out, err := defaultAdapter.client.TeamUpdateMember(ctx, base, key, strArg(a, "member_id"), in)
		if err != nil {
			return nil, classifyUHDErr(err)
		}
		return out, nil
	})

	bus.Register("uhd.teamDeleteMember", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		if err := defaultAdapter.client.TeamDeleteMember(ctx, base, key, strArg(a, "member_id")); err != nil {
			return nil, classifyUHDErr(err)
		}
		return map[string]any{"ok": true}, nil
	})

	bus.Register("uhd.teamSetMemberPassword", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		if err := defaultAdapter.client.TeamSetMemberPassword(ctx, base, key, strArg(a, "member_id"), strArg(a, "password")); err != nil {
			return nil, classifyUHDErr(err)
		}
		return map[string]any{"ok": true}, nil
	})

	bus.Register("uhd.teamSetMemberTraffic", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		base, key, err := requireTeam(a)
		if err != nil {
			return nil, err
		}
		if err := defaultAdapter.client.TeamSetMemberTraffic(ctx, base, key, strArg(a, "member_id"), int64Arg(a, "traffic_used_bytes", 0)); err != nil {
			return nil, classifyUHDErr(err)
		}
		return map[string]any{"ok": true}, nil
	})
}
