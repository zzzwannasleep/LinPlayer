package localmedia

import (
	"fmt"
	"strings"
	"time"
)

// MediaInfoReport 播放期由播放器（libmpv / Media3）异步上报的真实媒体元信息（SPEC §7）。
type MediaInfoReport struct {
	ServerID     string        `json:"server_id"`
	ItemID       string        `json:"item_id"`
	FileID       string        `json:"file_id"`
	DurationSecs float64       `json:"duration_secs"`
	VideoWidth   int64         `json:"video_width"`
	VideoHeight  int64         `json:"video_height"`
	VideoCodec   string        `json:"video_codec"`
	VideoRange   string        `json:"video_range"`
	Bitrate      int64         `json:"bitrate"`
	Container    string        `json:"container"`
	AudioTracks  []ProbedTrack `json:"audio_tracks,omitempty"`
	SubTracks    []ProbedTrack `json:"sub_tracks,omitempty"`
}

// ReportMediaInfo 将播放期探测到的真实轨道与时长合并到对应 FileBinding.Probed。
// 幂等保护：若该 FileBinding 已有同指纹的 Probed 记录，直接跳过落盘并返回 updated=false。
func ReportMediaInfo(store *Store, rep MediaInfoReport) (bool, error) {
	if store == nil {
		store = DefaultStore()
	}
	if strings.TrimSpace(rep.ServerID) == "" {
		return false, fmt.Errorf("localmedia: missing server_id")
	}
	if strings.TrimSpace(rep.FileID) == "" && strings.TrimSpace(rep.ItemID) == "" {
		return false, fmt.Errorf("localmedia: missing file_id and item_id")
	}

	updated := false
	err := store.UpdateIndex(rep.ServerID, func(idx *MediaIndex) (bool, error) {
		binding := findBindingForReport(idx, rep.ItemID, rep.FileID)
		if binding == nil {
			return false, nil
		}
		// 幂等：指纹未变且已回填过有效信息时，避免重复写盘
		if binding.Probed != nil &&
			binding.Probed.Fingerprint == binding.Fingerprint &&
			(binding.Probed.DurationSecs > 0 || binding.Probed.VideoHeight > 0) {
			return false, nil
		}

		binding.Probed = &ProbedMediaInfo{
			ProbedAt:     time.Now().Unix(),
			Fingerprint:  binding.Fingerprint,
			DurationSecs: rep.DurationSecs,
			VideoWidth:   rep.VideoWidth,
			VideoHeight:  rep.VideoHeight,
			VideoCodec:   strings.TrimSpace(rep.VideoCodec),
			VideoRange:   normalizeVideoRange(rep.VideoRange),
			Bitrate:      rep.Bitrate,
			Container:    strings.TrimSpace(rep.Container),
			AudioTracks:  rep.AudioTracks,
			SubTracks:    rep.SubTracks,
		}
		updated = true
		return true, nil
	})
	return updated, err
}

func findBindingForReport(idx *MediaIndex, itemID, fileID string) *FileBinding {
	if idx == nil {
		return nil
	}
	// 1. 优先在指定 itemID 下查找
	if itemID != "" {
		if m, ok := idx.Movies[itemID]; ok {
			if b := pickBindingInSlice(m.Versions, fileID); b != nil {
				return b
			}
		}
		if ep := findEpisodeByID(idx, itemID); ep != nil {
			if b := pickBindingInSlice(ep.Versions, fileID); b != nil {
				return b
			}
		}
		if strings.HasPrefix(itemID, "unmatched:") {
			fid := strings.TrimPrefix(itemID, "unmatched:")
			if u, ok := idx.Unmatched[fid]; ok {
				return u
			}
		}
	}
	// 2. 回退按 fileID 全局检索
	if fileID != "" {
		if u, ok := idx.Unmatched[fileID]; ok {
			return u
		}
		for _, m := range idx.Movies {
			if b := pickBindingInSlice(m.Versions, fileID); b != nil {
				return b
			}
		}
		for _, s := range idx.Series {
			for _, sn := range s.Seasons {
				for _, ep := range sn.Episodes {
					if b := pickBindingInSlice(ep.Versions, fileID); b != nil {
						return b
					}
				}
			}
		}
	}
	return nil
}

func pickBindingInSlice(versions []FileBinding, fileID string) *FileBinding {
	if len(versions) == 0 {
		return nil
	}
	if fileID == "" {
		return &versions[0]
	}
	for i := range versions {
		if versions[i].FileID == fileID {
			return &versions[i]
		}
	}
	return nil
}

func normalizeVideoRange(r string) string {
	s := strings.ToUpper(strings.TrimSpace(r))
	switch {
	case s == "" || s == "SDR":
		return "SDR"
	case strings.Contains(s, "DV") || strings.Contains(s, "DOVI") || strings.Contains(s, "DOLBY"):
		return "DV"
	case strings.Contains(s, "HDR10+"):
		return "HDR10+"
	case strings.Contains(s, "HDR"):
		return "HDR10"
	case strings.Contains(s, "HLG"):
		return "HLG"
	default:
		return s
	}
}
