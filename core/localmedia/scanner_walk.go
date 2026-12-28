package localmedia

import (
	"context"
	"errors"
	"path"
	"sort"
	"strings"
	"sync"
	"time"
)

type discoveredVideo struct {
	RootID        string
	Node          FileNode
	Fingerprint   string
	ExternalSubs  []string
	LocalPoster   string
	LocalBackdrop string
}

func (m *ScanManager) walkRootBatch(
	ctx context.Context,
	fs MediaFS,
	sched *Scheduler,
	rules *CompiledRules,
	serverID, rootID string,
	onDirBatch func([]discoveredVideo),
) error {
	var wg sync.WaitGroup
	var errMu sync.Mutex
	var firstErr error
	recordErr := func(err error) {
		if err == nil {
			return
		}
		errMu.Lock()
		if firstErr == nil {
			firstErr = err
		}
		errMu.Unlock()
	}

	var visit func(dirID string)
	visit = func(dirID string) {
		defer wg.Done()
		if ctx.Err() != nil || sched.IsTripped() {
			return
		}
		var children []FileNode
		err := sched.DoFS(ctx, func(c context.Context) error {
			var e error
			children, e = fs.ListDir(c, serverID, dirID)
			return e
		})
		if err != nil {
			if errors.Is(err, ErrCircuitBroken) || errors.Is(err, context.Canceled) {
				recordErr(err)
			}
			return
		}

		var dirVideos []FileNode
		var dirSubs []FileNode
		var subDirs []FileNode
		var localPoster, localBackdrop string

		for _, ch := range children {
			if ch.IsDir {
				lower := strings.ToLower(ch.Name)
				if lower == "subs" || lower == "subtitles" {
					// 扫描外挂字幕子目录（不递归深入视频）
					if fs.Capabilities().SupportsSubtitle {
						var subChildren []FileNode
						_ = sched.DoFS(ctx, func(c context.Context) error {
							var e error
							subChildren, e = fs.ListDir(c, serverID, ch.ID)
							return e
						})
						for _, sc := range subChildren {
							if !sc.IsDir && IsSubtitleFile(sc.Name) {
								dirSubs = append(dirSubs, sc)
							}
						}
					}
					continue
				}
				if rules.ShouldIgnoreDir(ch.Name) {
					continue
				}
				subDirs = append(subDirs, ch)
				continue
			}

			if IsVideoFile(ch.Name) {
				if !rules.ShouldIgnoreFile(ch.Name, ch.Size) {
					dirVideos = append(dirVideos, ch)
				}
				continue
			}
			if fs.Capabilities().SupportsSubtitle && IsSubtitleFile(ch.Name) {
				dirSubs = append(dirSubs, ch)
				continue
			}
			switch LocalArtworkKind(ch.Name) {
			case "poster":
				if localPoster == "" {
					localPoster = ch.RelPath
				}
			case "backdrop":
				if localBackdrop == "" {
					localBackdrop = ch.RelPath
				}
			}
		}

		if len(dirVideos) > 0 {
			batch := make([]discoveredVideo, 0, len(dirVideos))
			for _, v := range dirVideos {
				matchedSubs := matchSubtitlesForVideo(v.Name, dirSubs)
				batch = append(batch, discoveredVideo{
					RootID:        rootID,
					Node:          v,
					Fingerprint:   ComputeFingerprint(v.RelPath, v.Size, v.ModTime, v.ETag),
					ExternalSubs:  matchedSubs,
					LocalPoster:   localPoster,
					LocalBackdrop: localBackdrop,
				})
			}
			// 大目录分小批（每批 16 个，避免尾部剩 1 个孤立文件影响剧集聚类）即时推送，实现边扫边出海报
			for start := 0; start < len(batch); {
				if ctx.Err() != nil || sched.IsTripped() {
					return
				}
				end := start + maxDirBatchSize
				if end > len(batch) {
					end = len(batch)
				} else if len(batch)-end == 1 {
					// 仅剩 1 个尾文件时并入本批（最多 17 个），保持剧集兄弟上下文完整
					end = len(batch)
				}
				onDirBatch(batch[start:end])
				start = end
			}
		}

		for _, sd := range subDirs {
			wg.Add(1)
			go visit(sd.ID)
		}
	}

	wg.Add(1)
	visit(rootID)
	wg.Wait()
	return firstErr
}

func matchSubtitlesForVideo(videoName string, subs []FileNode) []string {
	if len(subs) == 0 {
		return nil
	}
	vStem := strings.ToLower(strings.TrimSuffix(videoName, path.Ext(videoName)))
	var matched []string
	for _, s := range subs {
		sStem := strings.ToLower(strings.TrimSuffix(s.Name, path.Ext(s.Name)))
		if sStem == vStem || strings.HasPrefix(sStem, vStem+".") || strings.HasPrefix(sStem, vStem+"_") || strings.HasPrefix(sStem, vStem+"-") {
			matched = append(matched, s.RelPath)
		}
	}
	sort.Strings(matched)
	return matched
}

func buildFileBinding(dv discoveredVideo, pf ParsedFile) FileBinding {
	return FileBinding{
		FileID:       dv.Node.ID,
		RootID:       dv.RootID,
		RelPath:      dv.Node.RelPath,
		FileName:     dv.Node.Name,
		SizeBytes:    dv.Node.Size,
		ModTime:      dv.Node.ModTime,
		Fingerprint:  dv.Fingerprint,
		AddedAt:      time.Now().Unix(),
		ExternalSubs: dv.ExternalSubs,
		ParsedHeight: pf.ParsedHeight,
		ParsedRange:  pf.ParsedRange,
		ParsedCodec:  pf.ParsedCodec,
	}
}

func isUnchangedAndMatched(idx *MediaIndex, fileID, fp string) bool {
	itemID, ok := idx.FileMap[fileID]
	if !ok || strings.HasPrefix(itemID, "unmatched:") {
		return false
	}
	b := findBindingForReport(idx, itemID, fileID)
	return b != nil && b.Fingerprint == fp
}

func updateBindingSubs(idx *MediaIndex, fileID string, subs []string) {
	if len(subs) == 0 {
		return
	}
	if b := findBindingForReport(idx, idx.FileMap[fileID], fileID); b != nil {
		b.ExternalSubs = subs
	}
}

func pruneVanishedFiles(idx *MediaIndex, onlineRoots map[string]bool, seenByRoot map[string]map[string]bool) {
	isVanished := func(b FileBinding) bool {
		if !onlineRoots[b.RootID] {
			// 该文件所属根目录离线 → 绝不删除
			return false
		}
		return !seenByRoot[b.RootID][b.FileID]
	}

	for fid, u := range idx.Unmatched {
		if isVanished(*u) {
			delete(idx.Unmatched, fid)
			delete(idx.FileMap, fid)
		}
	}
	for mid, mov := range idx.Movies {
		kept := mov.Versions[:0]
		for _, v := range mov.Versions {
			if isVanished(v) {
				delete(idx.FileMap, v.FileID)
				continue
			}
			kept = append(kept, v)
		}
		if len(kept) == 0 {
			delete(idx.Movies, mid)
		} else {
			mov.Versions = kept
		}
	}
	for sid, ser := range idx.Series {
		for sNum, sn := range ser.Seasons {
			for eNum, ep := range sn.Episodes {
				kept := ep.Versions[:0]
				for _, v := range ep.Versions {
					if isVanished(v) {
						delete(idx.FileMap, v.FileID)
						continue
					}
					kept = append(kept, v)
				}
				if len(kept) == 0 {
					delete(sn.Episodes, eNum)
				} else {
					ep.Versions = kept
				}
			}
			if len(sn.Episodes) == 0 {
				delete(ser.Seasons, sNum)
			}
		}
		if len(ser.Seasons) == 0 {
			delete(idx.Series, sid)
		}
	}
}

func collectBindingsForRematch(idx *MediaIndex, targetID string, fileIDs []string) []FileBinding {
	seen := map[string]bool{}
	var out []FileBinding
	add := func(b FileBinding) {
		if b.FileID == "" || seen[b.FileID] {
			return
		}
		seen[b.FileID] = true
		out = append(out, b)
	}
	for _, fid := range fileIDs {
		if b := findBindingForReport(idx, "", fid); b != nil {
			add(*b)
		}
	}
	if len(out) > 0 || targetID == "" {
		return out
	}
	if strings.HasPrefix(targetID, "unmatched:") {
		fid := strings.TrimPrefix(targetID, "unmatched:")
		if u, ok := idx.Unmatched[fid]; ok {
			add(*u)
		}
		return out
	}
	if m, ok := idx.Movies[targetID]; ok {
		for _, v := range m.Versions {
			add(v)
		}
		return out
	}
	if s, ok := idx.Series[targetID]; ok {
		for _, sn := range s.Seasons {
			for _, ep := range sn.Episodes {
				for _, v := range ep.Versions {
					add(v)
				}
			}
		}
		return out
	}
	if ep := findEpisodeByID(idx, targetID); ep != nil {
		for _, v := range ep.Versions {
			add(v)
		}
	}
	return out
}

func removeFileBindingFromIndex(idx *MediaIndex, fileID string) {
	delete(idx.Unmatched, fileID)
	delete(idx.FileMap, fileID)
	for mid, mov := range idx.Movies {
		kept := mov.Versions[:0]
		for _, v := range mov.Versions {
			if v.FileID != fileID {
				kept = append(kept, v)
			}
		}
		if len(kept) == 0 {
			delete(idx.Movies, mid)
		} else {
			mov.Versions = kept
		}
	}
	for sid, ser := range idx.Series {
		for sNum, sn := range ser.Seasons {
			for eNum, ep := range sn.Episodes {
				kept := ep.Versions[:0]
				for _, v := range ep.Versions {
					if v.FileID != fileID {
						kept = append(kept, v)
					}
				}
				if len(kept) == 0 {
					delete(sn.Episodes, eNum)
				} else {
					ep.Versions = kept
				}
			}
			if len(sn.Episodes) == 0 {
				delete(ser.Seasons, sNum)
			}
		}
		if len(ser.Seasons) == 0 {
			delete(idx.Series, sid)
		}
	}
}
