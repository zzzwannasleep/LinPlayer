package localmedia

import (
	"context"
	"fmt"
	"path"
	"sort"
	"strings"
	"time"

	"linplayer/core/config"
	"linplayer/core/emby"
	"linplayer/core/media"
)

func (a *Adapter) SetFavorite(_ context.Context, s *emby.Session, itemID string, fav bool) error {
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, itemID)
		ws.IsFavorite = fav
		ws.UpdatedAt = time.Now().Unix()
		return true, nil
	})
}

func (a *Adapter) SetPlayed(_ context.Context, s *emby.Session, itemID string, played bool) error {
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, itemID)
		ws.Played = played
		if played {
			ws.ResumeSecs = 0
		}
		ws.UpdatedAt = time.Now().Unix()
		return true, nil
	})
}

func (a *Adapter) HideResume(_ context.Context, s *emby.Session, itemID, seriesID string, hide bool) error {
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		now := time.Now().Unix()
		if itemID != "" {
			ws := ensureWatchState(idx, itemID)
			ws.HiddenResume = hide
			ws.UpdatedAt = now
		}
		if seriesID != "" {
			ws := ensureWatchState(idx, seriesID)
			ws.HiddenResume = hide
			ws.UpdatedAt = now
		}
		return true, nil
	})
}

func (a *Adapter) Permissions(_ context.Context, _ *emby.Session) (map[string]any, error) {
	return map[string]any{
		"can_delete":   false,
		"can_download": true,
		"is_local":     true,
	}, nil
}

func (a *Adapter) Relogin(_ context.Context, _ *config.Account, _, _ string) (string, error) {
	return "", nil
}

func (a *Adapter) Logout(_ context.Context, _ *emby.Session) error { return nil }

// ResolveStream 委托 MediaFS.ResolvePlay 解析播放地址并自动挂载同目录外挂字幕，完整透传直链与 HTTP Headers。
func (a *Adapter) ResolveStream(ctx context.Context, s *emby.Session, itemID, mediaSourceID, versionRegex string) (*emby.PlaybackTarget, error) {
	var bindings []FileBinding
	a.withReadIndex(s, func(idx *MediaIndex) {
		b, _ := bindingsOfItem(idx, itemID)
		bindings = append([]FileBinding(nil), b...)
	})
	if len(bindings) == 0 {
		return nil, fmt.Errorf("localmedia: no playable file for item %s", itemID)
	}
	chosen := bindings[0]
	if mediaSourceID != "" {
		for _, b := range bindings {
			if b.FileID == mediaSourceID {
				chosen = b
				break
			}
		}
	} else if versionRegex != "" {
		texts := make([]string, len(bindings))
		for i, b := range bindings {
			texts[i] = b.FileName
		}
		if i := media.PickIndex(texts, versionRegex); i >= 0 && i < len(bindings) {
			chosen = bindings[i]
		}
	}

	fs, err := a.fsFor(s)
	if err != nil {
		return nil, err
	}
	rp, err := fs.ResolvePlay(ctx, s.Server, FileNode{
		ID:      chosen.FileID,
		Name:    chosen.FileName,
		RelPath: chosen.RelPath,
		Size:    chosen.SizeBytes,
		ModTime: chosen.ModTime,
	})
	if err != nil {
		return nil, err
	}

	extSubs := make([]emby.ExternalSub, 0, len(rp.Subtitles)+len(chosen.ExternalSubs))
	for _, sub := range rp.Subtitles {
		title := ""
		if sub.Title != nil {
			title = *sub.Title
		}
		extSubs = append(extSubs, emby.ExternalSub{
			URL:   sub.URL,
			Title: title,
			Lang:  sub.Language,
		})
	}
	if localFS, ok := fs.(*LocalFS); ok {
		for _, subRel := range chosen.ExternalSubs {
			if abs, err := localFS.ResolveLocalPath(s.Server, subRel); err == nil {
				extSubs = append(extSubs, emby.ExternalSub{
					URL:   abs,
					Title: path.Base(subRel),
				})
			}
		}
	}

	isDV := false
	if chosen.Probed != nil && chosen.Probed.VideoRange == "DV" {
		isDV = true
	} else if chosen.ParsedRange != nil && *chosen.ParsedRange == "DV" {
		isDV = true
	}

	return &emby.PlaybackTarget{
		URL:           rp.URL,
		ItemID:        itemID,
		MediaSourceID: chosen.FileID,
		PlaySessionID: fmt.Sprintf("lm-%d", time.Now().UnixNano()),
		PlayMethod:    "DirectStream",
		IsDolbyVision: isDV,
		SourceName:    chosen.FileName,
		ExternalSubs:  extSubs,
		Headers:       rp.HTTPHeaders,
	}, nil
}

func (a *Adapter) ReportStart(_ context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64) error {
	if target == nil || target.ItemID == "" {
		return nil
	}
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, target.ItemID)
		ws.ResumeSecs = posSecs
		ws.HiddenResume = false
		ws.LastPlayedAt = time.Now().Unix()
		ws.UpdatedAt = ws.LastPlayedAt
		return true, nil
	})
}

func (a *Adapter) ReportProgress(_ context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64, _ bool) error {
	if target == nil || target.ItemID == "" {
		return nil
	}
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, target.ItemID)
		ws.ResumeSecs = posSecs
		ws.LastPlayedAt = time.Now().Unix()
		ws.UpdatedAt = ws.LastPlayedAt
		if dur := itemRuntimeSecs(idx, target.ItemID); dur > 0 && posSecs/dur >= 0.90 {
			ws.Played = true
			ws.ResumeSecs = 0
		}
		return true, nil
	})
}

func (a *Adapter) ReportStopped(_ context.Context, s *emby.Session, target *emby.PlaybackTarget, posSecs float64, finished bool) error {
	if target == nil || target.ItemID == "" {
		return nil
	}
	return a.Store.UpdateIndex(s.Server, func(idx *MediaIndex) (bool, error) {
		ws := ensureWatchState(idx, target.ItemID)
		ws.LastPlayedAt = time.Now().Unix()
		ws.UpdatedAt = ws.LastPlayedAt
		if finished {
			ws.Played = true
			ws.ResumeSecs = 0
		} else {
			ws.ResumeSecs = posSecs
		}
		return true, nil
	})
}

func (a *Adapter) ResolveDownloadURL(ctx context.Context, acc *config.Account, itemID, assetID string) (string, string, error) {
	if acc == nil {
		return "", "", fmt.Errorf("localmedia: nil account")
	}
	sess := &emby.Session{Server: acc.Server, SourceKind: acc.SourceKind()}
	target, err := a.ResolveStream(ctx, sess, itemID, assetID, "")
	if err != nil {
		return "", "", err
	}
	ext := strings.TrimPrefix(strings.ToLower(path.Ext(target.SourceName)), ".")
	return target.URL, ext, nil
}

func ensureWatchState(idx *MediaIndex, itemID string) *WatchState {
	ws, ok := idx.WatchStates[itemID]
	if !ok || ws == nil {
		ws = &WatchState{ItemID: itemID}
		idx.WatchStates[itemID] = ws
	}
	return ws
}

func bindingsOfItem(idx *MediaIndex, itemID string) ([]FileBinding, float64) {
	if m, ok := idx.Movies[itemID]; ok {
		return m.Versions, m.RuntimeSecs
	}
	if ep := findEpisodeByID(idx, itemID); ep != nil {
		return ep.Versions, ep.RuntimeSecs
	}
	if ser, ok := idx.Series[itemID]; ok && ser != nil {
		if ep := pickNextPlayableEpisode(idx, ser); ep != nil {
			return ep.Versions, ep.RuntimeSecs
		}
	}
	if strings.HasPrefix(itemID, "unmatched:") {
		fid := strings.TrimPrefix(itemID, "unmatched:")
		if u, ok := idx.Unmatched[fid]; ok {
			return []FileBinding{*u}, 0
		}
	}
	return nil, 0
}

func pickNextPlayableEpisode(idx *MediaIndex, ser *SeriesItem) *EpisodeItem {
	if ser == nil || len(ser.Seasons) == 0 {
		return nil
	}
	sNums := make([]int, 0, len(ser.Seasons))
	for n := range ser.Seasons {
		sNums = append(sNums, n)
	}
	sort.Ints(sNums)
	var firstPlayable *EpisodeItem
	for _, snNum := range sNums {
		if snNum <= 0 {
			continue
		}
		sn := ser.Seasons[snNum]
		if sn == nil || len(sn.Episodes) == 0 {
			continue
		}
		eNums := make([]int, 0, len(sn.Episodes))
		for e := range sn.Episodes {
			eNums = append(eNums, e)
		}
		sort.Ints(eNums)
		for _, eNum := range eNums {
			ep := sn.Episodes[eNum]
			if ep == nil || len(ep.Versions) == 0 {
				continue
			}
			if firstPlayable == nil {
				firstPlayable = ep
			}
			if ws := idx.WatchStates[ep.ID]; ws == nil || !ws.Played {
				return ep
			}
		}
	}
	if firstPlayable != nil {
		return firstPlayable
	}
	// 兜底：若仅有 Season 0 特别篇
	for _, snNum := range sNums {
		sn := ser.Seasons[snNum]
		if sn == nil {
			continue
		}
		eNums := make([]int, 0, len(sn.Episodes))
		for e := range sn.Episodes {
			eNums = append(eNums, e)
		}
		sort.Ints(eNums)
		for _, eNum := range eNums {
			if ep := sn.Episodes[eNum]; ep != nil && len(ep.Versions) > 0 {
				return ep
			}
		}
	}
	return nil
}

func itemRuntimeSecs(idx *MediaIndex, itemID string) float64 {
	if m, ok := idx.Movies[itemID]; ok {
		return effectiveMovieRuntime(m)
	}
	if ep := findEpisodeByID(idx, itemID); ep != nil {
		return effectiveEpisodeRuntime(ep)
	}
	if strings.HasPrefix(itemID, "unmatched:") {
		fid := strings.TrimPrefix(itemID, "unmatched:")
		if u, ok := idx.Unmatched[fid]; ok {
			return effectiveBindingRuntime(u, 0)
		}
	}
	return 0
}
