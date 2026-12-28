package uhd

import (
	"context"
	"fmt"
	"net/url"
	"regexp"
	"strings"

	"linplayer/core/config"
	"linplayer/core/emby"
)

func (a *Adapter) fetchAssets(ctx context.Context, s *emby.Session, itemID string) (kind string, assets *AssetResponse, err error) {
	kind = a.resolveKind(ctx, s, itemID)
	switch kind {
	case "episode":
		ar, err := a.client.EpisodeAssets(ctx, s.Server, s.Token, itemID)
		return "episode", ar, err
	default:
		ar, err := a.client.MovieAssets(ctx, s.Server, s.Token, itemID)
		if err != nil {
			// 若缓存误判为 movie，再试一次 episode
			if ar2, err2 := a.client.EpisodeAssets(ctx, s.Server, s.Token, itemID); err2 == nil {
				a.remember(itemID, itemMeta{Kind: "episode"})
				return "episode", ar2, nil
			}
			return "movie", nil, err
		}
		return "movie", ar, nil
	}
}

func (a *Adapter) MediaVersions(ctx context.Context, s *emby.Session, itemID, versionRegex string) ([]emby.MediaVersion, error) {
	_, assets, err := a.fetchAssets(ctx, s, itemID)
	if err != nil || assets == nil {
		return nil, err
	}
	var re *regexp.Regexp
	if strings.TrimSpace(versionRegex) != "" {
		re, _ = regexp.Compile("(?i)" + versionRegex)
	}
	out := make([]emby.MediaVersion, 0, len(assets.Videos))
	preferredIdx := -1
	for i, v := range assets.Videos {
		streams := make([]emby.StreamInfo, 0, 1+len(v.AudioTracks)+len(v.SubtitleTracks)+len(assets.Subtitles))
		w, h := v.Width, v.Height
		if h == 0 && v.Resolution > 0 {
			h = int64(v.Resolution)
		}
		var vbr *int64
		if v.VideoBitRate > 0 {
			b := v.VideoBitRate
			vbr = &b
		} else if v.BitRate > 0 {
			b := v.BitRate
			vbr = &b
		}
		streams = append(streams, emby.StreamInfo{
			Index:         0,
			Type:          "Video",
			Codec:         v.Encoding,
			Profile:       strPtr(v.Profile),
			Width:         &w,
			Height:        &h,
			Bitrate:       vbr,
			FrameRate:     parseFrameRate(v.FrameRate),
			VideoRange:    strPtr(v.VideoRange),
			VideoRangeTyp: videoRangeTypeOf(v),
			IsDefault:     true,
		})
		for _, at := range v.AudioTracks {
			var br, ch *int64
			if at.BitRate > 0 {
				b := at.BitRate
				br = &b
			}
			if at.Channels > 0 {
				c := at.Channels
				ch = &c
			}
			disp := strings.TrimSpace(strings.Join(nonEmptySlice(at.Title, at.Language, at.CodecName, at.ChannelLayout), " · "))
			streams = append(streams, emby.StreamInfo{
				Index:         at.Index,
				Type:          "Audio",
				Codec:         at.CodecName,
				Title:         strPtr(at.Title),
				DisplayTitle:  strPtr(disp),
				Language:      strPtr(at.Language),
				Bitrate:       br,
				Channels:      ch,
				ChannelLayout: strPtr(at.ChannelLayout),
				IsDefault:     at.IsDefault,
			})
		}
		for _, st := range v.SubtitleTracks {
			disp := strings.TrimSpace(strings.Join(nonEmptySlice(st.Title, st.Language, st.CodecName), " · "))
			streams = append(streams, emby.StreamInfo{
				Index:        st.Index,
				Type:         "Subtitle",
				Codec:        st.CodecName,
				Title:        strPtr(st.Title),
				DisplayTitle: strPtr(disp),
				Language:     strPtr(st.Language),
				IsDefault:    st.IsDefault,
				IsExternal:   false,
			})
		}
		for j, ext := range assets.Subtitles {
			lang := strings.Join(ext.Languages, ",")
			title := firstNonEmpty(ext.DisplayName, ext.Name, lang)
			streams = append(streams, emby.StreamInfo{
				Index:        int64(1000 + j),
				Type:         "Subtitle",
				Codec:        ext.Format,
				Title:        strPtr(title),
				DisplayTitle: strPtr(title),
				Language:     strPtr(lang),
				IsExternal:   true,
				DeliveryURL:  strPtr(ext.PlayURL),
			})
		}
		name := firstNonEmpty(v.DisplayName, v.Name, v.AssetID)
		if preferredIdx < 0 && re != nil && re.MatchString(name) {
			preferredIdx = i
		}
		var sz, br *int64
		if v.FileSize > 0 {
			n := v.FileSize
			sz = &n
		}
		if v.BitRate > 0 {
			n := v.BitRate
			br = &n
		}
		out = append(out, emby.MediaVersion{
			ID:          v.AssetID,
			Name:        name,
			Container:   strPtr(v.Container),
			SizeBytes:   sz,
			Bitrate:     br,
			RuntimeSecs: float64(v.Duration),
			Streams:     streams,
		})
	}
	if preferredIdx >= 0 && preferredIdx < len(out) {
		out[preferredIdx].Preferred = true
	}
	return out, nil
}

func nonEmptySlice(vals ...string) []string {
	out := make([]string, 0, len(vals))
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			out = append(out, strings.TrimSpace(v))
		}
	}
	return out
}

func (a *Adapter) SetFavorite(ctx context.Context, s *emby.Session, itemID string, fav bool) error {
	kind := a.resolveKind(ctx, s, itemID)
	if kind == "episode" || kind == "season" {
		if m, ok := a.lookup(itemID); ok && m.SeriesID != "" {
			itemID = m.SeriesID
			kind = "tv"
		}
	}
	if kind != "movie" && kind != "tv" && kind != "person" {
		kind = "movie"
	}
	return a.client.SetFavorite(ctx, s.Server, s.Token, kind, itemID, fav)
}

func (a *Adapter) SetPlayed(ctx context.Context, s *emby.Session, itemID string, played bool) error {
	a.invalidateStatesCache()
	kind := a.resolveKind(ctx, s, itemID)
	if kind != "movie" && kind != "tv" && kind != "season" && kind != "episode" {
		kind = "movie"
	}
	if err := a.client.SetPlayed(ctx, s.Server, s.Token, kind, itemID, played); err != nil {
		return err
	}
	if m, ok := a.lookup(itemID); ok && m.SeriesID != "" {
		emby.UnhideResumeOnPlay(s, itemID, m.SeriesID)
	}
	return nil
}

func (a *Adapter) HideResume(ctx context.Context, s *emby.Session, itemID, seriesID string, hide bool) error {
	a.invalidateStatesCache()
	if seriesID == "" {
		if m, ok := a.lookup(itemID); ok && m.SeriesID != "" {
			seriesID = m.SeriesID
		}
	}
	if seriesID != "" {
		emby.SetHiddenResume(s, itemID, seriesID, hide)
	}
	return nil
}

func (a *Adapter) Permissions(ctx context.Context, s *emby.Session) (map[string]any, error) {
	sub, err := a.client.Subscription(ctx, s.Server, s.Token)
	if err != nil {
		return map[string]any{"is_admin": false, "can_download": true}, nil
	}
	return map[string]any{
		"is_admin":     false,
		"can_download": sub.AllowDownload,
	}, nil
}

func (a *Adapter) Relogin(ctx context.Context, acc *config.Account, username, password string) (string, error) {
	res, err := a.client.Login(ctx, acc.Server, username, password)
	if err != nil {
		return "", err
	}
	return res.Token, nil
}

func (a *Adapter) Logout(ctx context.Context, s *emby.Session) error {
	return a.client.Logout(ctx, s.Server, s.Token)
}

func appendQueryToken(baseURL, relPath, key, token string) string {
	full := ResolveImageURL(baseURL, relPath)
	if token == "" {
		return full
	}
	sep := "?"
	if strings.Contains(full, "?") {
		sep = "&"
	}
	return full + sep + key + "=" + url.QueryEscape(token)
}

func (a *Adapter) ResolveStream(ctx context.Context, s *emby.Session, itemID, mediaSourceID, versionRegex string) (*emby.PlaybackTarget, error) {
	kind, assets, err := a.fetchAssets(ctx, s, itemID)
	if err != nil {
		return nil, err
	}
	if assets == nil || len(assets.Videos) == 0 {
		return nil, fmt.Errorf("当前条目没有可播放的视频资源")
	}

	var chosen *VideoAsset
	if mediaSourceID != "" {
		for i := range assets.Videos {
			if assets.Videos[i].AssetID == mediaSourceID {
				chosen = &assets.Videos[i]
				break
			}
		}
	}
	if chosen == nil && strings.TrimSpace(versionRegex) != "" {
		if re, err := regexp.Compile("(?i)" + versionRegex); err == nil {
			for i := range assets.Videos {
				if re.MatchString(firstNonEmpty(assets.Videos[i].DisplayName, assets.Videos[i].Name)) {
					chosen = &assets.Videos[i]
					break
				}
			}
		}
	}
	if chosen == nil {
		chosen = &assets.Videos[0]
	}

	mediaBase := s.Server
	if acc := config.Current().Resolve(s.Server); acc != nil {
		if mb, rerr := a.ResolveMediaBase(ctx, acc, acc.ActiveLineID()); rerr == nil && mb != "" {
			mediaBase = mb
		}
	}

	playURL := appendQueryToken(mediaBase, chosen.PlayURL, "token", s.Token)
	subs := make([]emby.ExternalSub, 0, len(assets.Subtitles))
	for _, sub := range assets.Subtitles {
		lang := strings.Join(sub.Languages, ",")
		subs = append(subs, emby.ExternalSub{
			URL:   appendQueryToken(mediaBase, sub.PlayURL, "token", s.Token),
			Title: firstNonEmpty(sub.DisplayName, sub.Name, lang, "外挂字幕"),
			Lang:  strPtr(lang),
		})
	}

	uhdItemType := "movie"
	if kind == "episode" {
		uhdItemType = "episode"
	}

	return &emby.PlaybackTarget{
		URL:           playURL,
		ItemID:        itemID,
		MediaSourceID: chosen.AssetID,
		PlaySessionID: chosen.AssetID,
		PlayMethod:    "DirectStream",
		IsDolbyVision: chosen.DolbyVision != nil,
		ExternalSubs:  subs,
		Headers: map[string]string{
			"Authorization": s.Token,
		},
		UHDItemType: uhdItemType,
		UHDAssetID:  chosen.AssetID,
	}, nil
}

func (a *Adapter) ReportStart(ctx context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64) error {
	if target == nil || target.UHDAssetID == "" {
		return nil
	}
	if m, ok := a.lookup(target.ItemID); ok && m.SeriesID != "" {
		emby.UnhideResumeOnPlay(s, target.ItemID, m.SeriesID)
	}
	// UHD 没有单独的 start 端点，起播时若位置 > 3s 可直接上报一次 progress
	if posSecs > 3 {
		_, err := a.client.ReportPlayback(ctx, s.Server, s.Token, "progress", target.UHDItemType, target.ItemID, target.UHDAssetID, int64(posSecs*1000))
		return err
	}
	return nil
}

func (a *Adapter) ReportProgress(ctx context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64, paused bool) error {
	if target == nil || target.UHDAssetID == "" {
		return nil
	}
	if m, ok := a.lookup(target.ItemID); ok && m.SeriesID != "" {
		emby.UnhideResumeOnPlay(s, target.ItemID, m.SeriesID)
	}
	_, err := a.client.ReportPlayback(ctx, s.Server, s.Token, "progress", target.UHDItemType, target.ItemID, target.UHDAssetID, int64(posSecs*1000))
	return err
}

func (a *Adapter) ReportStopped(ctx context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64, finished bool) error {
	a.invalidateStatesCache()
	if target == nil || target.UHDAssetID == "" {
		return nil
	}
	if m, ok := a.lookup(target.ItemID); ok && m.SeriesID != "" {
		emby.UnhideResumeOnPlay(s, target.ItemID, m.SeriesID)
	}
	action := "stopped"
	if finished {
		action = "finished"
	}
	_, err := a.client.ReportPlayback(ctx, s.Server, s.Token, action, target.UHDItemType, target.ItemID, target.UHDAssetID, int64(posSecs*1000))
	return err
}

func (a *Adapter) ResolveDownloadURL(ctx context.Context, acc *config.Account, itemID, assetID string) (string, string, error) {
	sess := &emby.Session{
		Server:     acc.ActiveLineURL(),
		Token:      acc.Token,
		UserID:     acc.UserID,
		SourceKind: "uhd",
	}
	_, assets, err := a.fetchAssets(ctx, sess, itemID)
	if err != nil {
		return "", "", err
	}
	if assets == nil || len(assets.Videos) == 0 {
		return "", "", fmt.Errorf("未找到可下载的视频资源")
	}
	chosen := &assets.Videos[0]
	if assetID != "" {
		for i := range assets.Videos {
			if assets.Videos[i].AssetID == assetID {
				chosen = &assets.Videos[i]
				break
			}
		}
	}
	mediaBase, err := a.ResolveMediaBase(ctx, acc, acc.ActiveLineID())
	if err != nil || mediaBase == "" {
		mediaBase = acc.ActiveLineURL()
	}
	return appendQueryToken(mediaBase, chosen.DownloadURL, "api_key", acc.Token), chosen.Container, nil
}
