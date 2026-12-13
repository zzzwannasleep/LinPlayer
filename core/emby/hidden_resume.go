package emby

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"linplayer/core/paths"
)

// hiddenResumeStore 维护「从继续观看移除」的持久化屏蔽表（按 server+user 隔离）。
//
// 为什么需要这一层：
//  1. 首页把「继续观看 (Resume)」和「接下来看 (NextUp)」合并成同一行后，
//     Emby 对单集调 HideFromResume 只会把它从 Resume 拿掉，NextUp 紧接着又把同部剧放回末尾；
//  2. UHD 后端没有原生的 HideFromResume 接口，必须靠本地状态在不改动「已看」记录的前提下隐藏；
//  3. 当用户重新播放该片或该剧（或在其他设备有更新的 LastPlayedAt）时自动解除隐藏。
var (
	hiddenMu     sync.RWMutex
	hiddenByUser = map[string]map[string]int64{} // scope -> ("item:<id>" | "series:<id>") -> hiddenAtUnix
	knownSeries  = map[string]map[string]string{} // scope -> itemID -> seriesID
)

func hiddenScope(s *Session) string {
	if s == nil {
		return ""
	}
	srv := strings.TrimRight(strings.ToLower(strings.TrimSpace(s.Server)), "/")
	return srv + "|" + strings.TrimSpace(s.UserID)
}

func itemKey(id string) string   { return "item:" + strings.TrimSpace(id) }
func seriesKey(id string) string { return "series:" + strings.TrimSpace(id) }

// LoadHiddenResume 开机从 hidden_resume.json 读取；缺失或损坏时静默为空。
func LoadHiddenResume() {
	b, err := os.ReadFile(paths.HiddenResumeFile())
	if err != nil || len(b) == 0 {
		return
	}
	var loaded map[string]map[string]int64
	if json.Unmarshal(b, &loaded) != nil || loaded == nil {
		return
	}
	hiddenMu.Lock()
	hiddenByUser = loaded
	hiddenMu.Unlock()
}

// resetHiddenResumeForTest 仅供单测清空状态。
func resetHiddenResumeForTest() {
	hiddenMu.Lock()
	hiddenByUser = map[string]map[string]int64{}
	knownSeries = map[string]map[string]string{}
	hiddenMu.Unlock()
}

func saveHiddenResumeLocked() {
	snap := make(map[string]map[string]int64, len(hiddenByUser))
	for sc, m := range hiddenByUser {
		if len(m) == 0 {
			continue
		}
		cp := make(map[string]int64, len(m))
		for k, v := range m {
			cp[k] = v
		}
		snap[sc] = cp
	}
	b, err := json.MarshalIndent(snap, "", "  ")
	if err != nil {
		return
	}
	f := paths.HiddenResumeFile()
	if err := os.MkdirAll(filepath.Dir(f), 0o755); err != nil {
		return
	}
	tmp := f + ".tmp"
	if os.WriteFile(tmp, b, 0o600) == nil {
		_ = os.Rename(tmp, f)
	}
}

// RememberResumeItems 记录列表里出现过的 episode -> seriesID 映射，
// 让只传 item_id 的旧端（PC / 手机）调 emby.hideResume 时也能自动联动隐藏所属剧集的 NextUp。
func RememberResumeItems(s *Session, items []Item) {
	sc := hiddenScope(s)
	if sc == "" || len(items) == 0 {
		return
	}
	hiddenMu.Lock()
	m := knownSeries[sc]
	if m == nil {
		m = map[string]string{}
		knownSeries[sc] = m
	}
	if len(m) > 2000 {
		m = map[string]string{}
		knownSeries[sc] = m
	}
	for _, it := range items {
		if it.ID != "" && it.SeriesID != nil && strings.TrimSpace(*it.SeriesID) != "" {
			m[it.ID] = strings.TrimSpace(*it.SeriesID)
		}
	}
	hiddenMu.Unlock()
}

// ResolveKnownSeriesID 查最近见过的 itemID -> seriesID 映射。
func ResolveKnownSeriesID(s *Session, itemID string) string {
	sc := hiddenScope(s)
	if sc == "" || itemID == "" {
		return ""
	}
	hiddenMu.RLock()
	defer hiddenMu.RUnlock()
	if m := knownSeries[sc]; m != nil {
		return m[itemID]
	}
	return ""
}

// SetHiddenResume 加入或移除继续观看隐藏项并落盘。
func SetHiddenResume(s *Session, itemID, seriesID string, hide bool) {
	sc := hiddenScope(s)
	if sc == "" {
		return
	}
	itemID = strings.TrimSpace(itemID)
	seriesID = strings.TrimSpace(seriesID)
	if itemID == "" && seriesID == "" {
		return
	}
	hiddenMu.Lock()
	m := hiddenByUser[sc]
	if hide {
		if m == nil {
			m = map[string]int64{}
			hiddenByUser[sc] = m
		}
		now := time.Now().Unix()
		if itemID != "" {
			m[itemKey(itemID)] = now
		}
		if seriesID != "" {
			m[seriesKey(seriesID)] = now
		}
	} else if m != nil {
		if itemID != "" {
			delete(m, itemKey(itemID))
		}
		if seriesID != "" {
			delete(m, seriesKey(seriesID))
		}
		if len(m) == 0 {
			delete(hiddenByUser, sc)
		}
	}
	saveHiddenResumeLocked()
	hiddenMu.Unlock()
}

// UnhideResumeOnPlay 用户重新播放或修改已看状态时，自动把对应条目/剧集从隐藏表中拿掉。
func UnhideResumeOnPlay(s *Session, itemID, seriesID string) {
	sc := hiddenScope(s)
	if sc == "" {
		return
	}
	itemID = strings.TrimSpace(itemID)
	seriesID = strings.TrimSpace(seriesID)
	hiddenMu.Lock()
	m := hiddenByUser[sc]
	if m == nil {
		hiddenMu.Unlock()
		return
	}
	changed := false
	if itemID != "" {
		if _, ok := m[itemKey(itemID)]; ok {
			delete(m, itemKey(itemID))
			changed = true
		}
		if _, ok := m[seriesKey(itemID)]; ok {
			delete(m, seriesKey(itemID))
			changed = true
		}
	}
	if seriesID != "" {
		if _, ok := m[seriesKey(seriesID)]; ok {
			delete(m, seriesKey(seriesID))
			changed = true
		}
	}
	if changed {
		if len(m) == 0 {
			delete(hiddenByUser, sc)
		}
		saveHiddenResumeLocked()
	}
	hiddenMu.Unlock()
}

// HiddenResumeAt 查该条目或所属剧集是否处于隐藏状态，返回隐藏时间戳（unix 秒）。
func HiddenResumeAt(s *Session, itemID, seriesID string) (int64, bool) {
	sc := hiddenScope(s)
	if sc == "" {
		return 0, false
	}
	hiddenMu.RLock()
	defer hiddenMu.RUnlock()
	m := hiddenByUser[sc]
	if len(m) == 0 {
		return 0, false
	}
	var latest int64
	found := false
	if itemID != "" {
		if ts, ok := m[itemKey(itemID)]; ok {
			latest = ts
			found = true
		}
		if ts, ok := m[seriesKey(itemID)]; ok && (!found || ts > latest) {
			latest = ts
			found = true
		}
	}
	if seriesID != "" {
		if ts, ok := m[seriesKey(seriesID)]; ok && (!found || ts > latest) {
			latest = ts
			found = true
		}
	}
	return latest, found
}

// FilterHiddenResume 从继续观看 / 接下来看列表里剔除已隐藏的条目或整部剧。
func FilterHiddenResume(s *Session, items []Item) []Item {
	sc := hiddenScope(s)
	if sc == "" || len(items) == 0 {
		return items
	}
	hiddenMu.RLock()
	m := hiddenByUser[sc]
	if len(m) == 0 {
		hiddenMu.RUnlock()
		return items
	}
	out := make([]Item, 0, len(items))
	for _, it := range items {
		if _, ok := m[itemKey(it.ID)]; ok {
			continue
		}
		if _, ok := m[seriesKey(it.ID)]; ok {
			continue
		}
		if it.SeriesID != nil && *it.SeriesID != "" {
			if _, ok := m[seriesKey(*it.SeriesID)]; ok {
				continue
			}
		}
		out = append(out, it)
	}
	hiddenMu.RUnlock()
	return out
}
