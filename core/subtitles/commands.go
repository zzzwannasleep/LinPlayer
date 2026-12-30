package subtitles

import (
	"context"
	"encoding/json"
	"strings"

	"linplayer/core/bus"
	"linplayer/core/config"
)

// RegisterCommands 注册全部 9 条 subtitles.* 跨端命令。
func RegisterCommands() {
	bus.Register("subtitles.search", cmdSearch)
	bus.Register("subtitles.expand", cmdExpand)
	bus.Register("subtitles.download", cmdDownload)
	bus.Register("subtitles.beginVerify", cmdBeginVerify)
	bus.Register("subtitles.verifyChallenge", cmdVerifyChallenge)
	bus.Register("subtitles.getConfig", cmdGetConfig)
	bus.Register("subtitles.setConfig", cmdSetConfig)
	bus.Register("subtitles.cleanup", cmdCleanup)
	bus.Register("subtitles.suggestZh", cmdSuggestZh)
}

func currentConfig() Config {
	return config.Current().PrefsOf().OnlineSubOf()
}

func buildConfigResponse(cfg Config) ConfigResponse {
	return ConfigResponse{
		EnabledSources:         cfg.EnabledSources,
		AssrtToken:             cfg.AssrtToken,
		OpenSubtitlesAPIKey:    cfg.OpenSubtitlesAPIKey,
		OpenSubtitlesUser:      cfg.OpenSubtitlesUser,
		OpenSubtitlesPass:      cfg.OpenSubtitlesPass,
		ZimukuMirror:           cfg.ZimukuMirror,
		SubHDMirror:            cfg.SubHDMirror,
		AutoSuggestZh:          cfg.AutoSuggestZh,
		UsingDefaultAssrtToken: strings.TrimSpace(cfg.AssrtToken) == "",
		AssrtTokenURL:          AssrtTokenURL,
		OpenSubtitlesKeyURL:    OpenSubtitlesKeyURL,
		SourceStatuses:         DefaultService().SourceStatuses(cfg),
	}
}

func decodeArgs[T any](a map[string]any) (T, error) {
	var out T
	if len(a) == 0 {
		return out, nil
	}
	b, err := json.Marshal(a)
	if err != nil {
		return out, err
	}
	err = json.Unmarshal(b, &out)
	return out, err
}

func cmdSearch(ctx context.Context, _ int64, a map[string]any) (any, error) {
	req, err := decodeArgs[SearchRequest](a)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "无效的搜索参数: %v", err)
	}
	res, err := DefaultService().Search(ctx, currentConfig(), req)
	if err != nil && len(res.Hits) == 0 && res.Challenge == nil {
		return nil, bus.NewErr(bus.ENetwork, "%v", err)
	}
	return res, nil
}

func cmdExpand(ctx context.Context, _ int64, a map[string]any) (any, error) {
	req, err := decodeArgs[ExpandRequest](a)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "无效的展开参数: %v", err)
	}
	if strings.TrimSpace(req.HitID) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 hit_id")
	}
	res, err := DefaultService().Expand(ctx, currentConfig(), req)
	if err != nil && res.Challenge == nil {
		return nil, bus.NewErr(bus.ENetwork, "%v", err)
	}
	return res, nil
}

func cmdDownload(ctx context.Context, _ int64, a map[string]any) (any, error) {
	req, err := decodeArgs[DownloadRequest](a)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "无效的下载参数: %v", err)
	}
	if strings.TrimSpace(req.HitID) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 hit_id")
	}
	res, err := DefaultService().Download(ctx, currentConfig(), req)
	if err != nil {
		return nil, bus.NewErr(bus.ENetwork, "%v", err)
	}
	return res, nil
}

func cmdBeginVerify(ctx context.Context, _ int64, a map[string]any) (any, error) {
	req, err := decodeArgs[BeginVerifyRequest](a)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "无效的验证参数: %v", err)
	}
	if strings.TrimSpace(req.Source) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 source")
	}
	res, err := DefaultService().BeginVerify(ctx, currentConfig(), req)
	if err != nil {
		return nil, bus.NewErr(bus.ENetwork, "%v", err)
	}
	return res, nil
}

func cmdVerifyChallenge(ctx context.Context, _ int64, a map[string]any) (any, error) {
	req, err := decodeArgs[VerifyRequest](a)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "无效的验证提交参数: %v", err)
	}
	if strings.TrimSpace(req.ChallengeID) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 challenge_id")
	}
	res, err := DefaultService().VerifyChallenge(ctx, currentConfig(), req)
	if err != nil {
		return nil, bus.NewErr(bus.ENetwork, "%v", err)
	}
	return res, nil
}

func cmdGetConfig(_ context.Context, _ int64, _ map[string]any) (any, error) {
	return buildConfigResponse(currentConfig()), nil
}

func cmdSetConfig(_ context.Context, _ int64, a map[string]any) (any, error) {
	c := config.Current()
	p := c.PrefsOf()
	cur := p.OnlineSubOf()

	if rawSources, ok := a["enabled_sources"]; ok {
		if arr, ok := rawSources.([]any); ok {
			list := make([]string, 0, len(arr))
			for _, item := range arr {
				if s, ok := item.(string); ok {
					list = append(list, s)
				}
			}
			cur.EnabledSources = list
		} else if list, ok := rawSources.([]string); ok {
			cur.EnabledSources = list
		}
	}
	if v, ok := a["assrt_token"].(string); ok {
		cur.AssrtToken = strings.TrimSpace(v)
	}
	if v, ok := a["opensubtitles_api_key"].(string); ok {
		cur.OpenSubtitlesAPIKey = strings.TrimSpace(v)
	}
	if v, ok := a["opensubtitles_user"].(string); ok {
		cur.OpenSubtitlesUser = strings.TrimSpace(v)
	}
	if v, ok := a["opensubtitles_pass"].(string); ok {
		cur.OpenSubtitlesPass = strings.TrimSpace(v)
	}
	if v, ok := a["zimuku_mirror"].(string); ok {
		cur.ZimukuMirror = strings.TrimRight(strings.TrimSpace(v), "/")
	}
	if v, ok := a["subhd_mirror"].(string); ok {
		cur.SubHDMirror = strings.TrimRight(strings.TrimSpace(v), "/")
	}
	if v, ok := a["auto_suggest_zh"].(bool); ok {
		cur.AutoSuggestZh = v
	}

	clamped := cur.Clamped()
	p.OnlineSub = &clamped
	if err := c.SetPrefs(p); err != nil {
		return nil, bus.NewErr(bus.EInternal, "序列化在线字幕配置失败: %v", err)
	}
	if err := c.Save(); err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存在线字幕配置失败: %v", err)
	}
	return buildConfigResponse(clamped), nil
}

func cmdCleanup(_ context.Context, _ int64, a map[string]any) (any, error) {
	req, err := decodeArgs[CleanupRequest](a)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "无效的清理参数: %v", err)
	}
	return DefaultService().Cleanup(req), nil
}

func cmdSuggestZh(ctx context.Context, _ int64, a map[string]any) (any, error) {
	req, err := decodeArgs[SuggestZhRequest](a)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "无效的自动匹配参数: %v", err)
	}
	res, err := DefaultService().SuggestZh(ctx, currentConfig(), req)
	if err != nil {
		return nil, bus.NewErr(bus.ENetwork, "%v", err)
	}
	return res, nil
}
