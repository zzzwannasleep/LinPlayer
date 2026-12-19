package cloudsync

import (
	"bytes"
	"encoding/json"
	"math"
	"strings"
	"time"
)

const (
	// HistoryTieWindowMs 观看记录平局保护窗口：双方物理时间相差在 60s 内时启用已看/进度保护（SPEC §4.4）。
	HistoryTieWindowMs int64 = 60 * 1000

	// DefaultTombstoneMaxAge Tombstone 垃圾回收窗口：90 天（SPEC §4.4）。
	DefaultTombstoneMaxAge = 90 * 24 * time.Hour
)

// Entry 是 Envelope 中单条记录/键的带 HLC 逻辑时钟封装，支持 Tombstone 删除语义。
type Entry struct {
	HLC     string          `json:"hlc"`
	Deleted bool            `json:"deleted"`
	Value   json.RawMessage `json:"value"`
}

// Envelope 通用同步信封结构（SPEC §4.4）。
type Envelope struct {
	Entries map[string]Entry `json:"entries"`
}

// NewEnvelope 创建一个空 Envelope。
func NewEnvelope() Envelope {
	return Envelope{Entries: map[string]Entry{}}
}

// Clone 深拷贝一个 Envelope。
func (e Envelope) Clone() Envelope {
	out := Envelope{Entries: make(map[string]Entry, len(e.Entries))}
	for k, v := range e.Entries {
		var valCopy json.RawMessage
		if v.Value != nil {
			valCopy = make(json.RawMessage, len(v.Value))
			copy(valCopy, v.Value)
		}
		out.Entries[k] = Entry{
			HLC:     v.HLC,
			Deleted: v.Deleted,
			Value:   valCopy,
		}
	}
	return out
}

// SetEntry 写入一条活跃值记录。
func (e *Envelope) SetEntry(key string, val any, hlc string) error {
	if e.Entries == nil {
		e.Entries = map[string]Entry{}
	}
	raw, err := json.Marshal(val)
	if err != nil {
		return err
	}
	e.Entries[key] = Entry{
		HLC:     hlc,
		Deleted: false,
		Value:   raw,
	}
	return nil
}

// SetTombstone 写入一条删除墓碑（deleted: true, value: null），防止离线端同步复活。
func (e *Envelope) SetTombstone(key string, hlc string) {
	if e.Entries == nil {
		e.Entries = map[string]Entry{}
	}
	e.Entries[key] = Entry{
		HLC:     hlc,
		Deleted: true,
		Value:   json.RawMessage("null"),
	}
}

// MergeResult 描述一次按 key 合并的结果及双方是否需要更新。
type MergeResult struct {
	Merged      Envelope
	NeedApply   bool // 合并结果与 local 不同（需要应用到本地存储）
	NeedUpload  bool // 合并结果与 remote 不同（需要推送到云端）
}

// MergeEnvelopes 对本地与远端 Envelope 按 key 独立执行 HLC + Tombstone 合并（SPEC §4.4）。
//
// 规则：
//  1. 仅一侧存在：保留该侧（含 tombstone）。
//  2. 两侧均存在：
//     - 对 domain == "history" 且两侧均未删除、物理时间相差 <= 60s 时：
//       Played=true 优先于 false；均未看完时取较大 LastPositionTicks。
//     - 其余情况：HLC 全序大者胜；较新侧若为 deleted: true，则墓碑胜出，彻底防删除复活。
//     - HLC 完全相同时：deleted: true 优先。
func MergeEnvelopes(local, remote Envelope, domain string) MergeResult {
	res := MergeResult{Merged: NewEnvelope()}
	seen := make(map[string]struct{}, len(local.Entries)+len(remote.Entries))

	for k, lv := range local.Entries {
		seen[k] = struct{}{}
		rv, inRemote := remote.Entries[k]
		if !inRemote {
			res.Merged.Entries[k] = cloneEntry(lv)
			res.NeedUpload = true
			continue
		}
		winner := pickWinner(lv, rv, domain)
		res.Merged.Entries[k] = cloneEntry(winner)
		if !entriesEqual(winner, lv) {
			res.NeedApply = true
		}
		if !entriesEqual(winner, rv) {
			res.NeedUpload = true
		}
	}

	for k, rv := range remote.Entries {
		if _, ok := seen[k]; ok {
			continue
		}
		res.Merged.Entries[k] = cloneEntry(rv)
		res.NeedApply = true
	}

	return res
}

type historyProbe struct {
	Played            bool  `json:"played"`
	LastPositionTicks int64 `json:"last_position_ticks"`
}

func pickWinner(l, r Entry, domain string) Entry {
	if domain == "history" && !l.Deleted && !r.Deleted {
		hl, errl := ParseHLC(l.HLC)
		hr, errr := ParseHLC(r.HLC)
		if errl == nil && errr == nil && absDiffInt64(hl.WallMs, hr.WallMs) <= HistoryTieWindowMs {
			var pl, pr historyProbe
			okl := json.Unmarshal(l.Value, &pl) == nil
			okr := json.Unmarshal(r.Value, &pr) == nil
			if okl && okr {
				if pl.Played != pr.Played {
					w := l
					if pr.Played {
						w = r
					}
					w.HLC = MaxHLC(l.HLC, r.HLC)
					return w
				}
				if !pl.Played && !pr.Played && pl.LastPositionTicks != pr.LastPositionTicks {
					w := l
					if pr.LastPositionTicks > pl.LastPositionTicks {
						w = r
					}
					w.HLC = MaxHLC(l.HLC, r.HLC)
					return w
				}
			}
		}
	}

	cmp := CompareHLC(l.HLC, r.HLC)
	if cmp > 0 {
		return l
	}
	if cmp < 0 {
		return r
	}
	if l.Deleted != r.Deleted {
		if l.Deleted {
			return l
		}
		return r
	}
	// 完全相同 HLC 且删除状态一致：按规范 JSON 字典序确定性裁决，保证任意端合并结果一致。
	if bytes.Compare(compactJSON(l.Value), compactJSON(r.Value)) >= 0 {
		return l
	}
	return r
}

// LinkEdgeKey 将无向换源链路规范化为唯一边键。
func LinkEdgeKey(from, to string) (key string, normFrom string, normTo string, ok bool) {
	a := strings.TrimSpace(from)
	b := strings.TrimSpace(to)
	if a == "" || b == "" || a == "#" || b == "#" || a == b {
		return "", "", "", false
	}
	if a > b {
		a, b = b, a
	}
	return "link:" + a + "<->" + b, a, b, true
}

// SourceLinkEdge 表示 source_links 的一条无向边值。
type SourceLinkEdge struct {
	From string `json:"from"`
	To   string `json:"to"`
}

// MergeSourceLinks 对换源链路执行边级并集 + Tombstone 合并。
func MergeSourceLinks(local, remote Envelope) MergeResult {
	return MergeEnvelopes(local, remote, "source_links")
}

// TombstoneRef 描述被记录在集中归档索引 tombstones.enc 中的墓碑元信息。
type TombstoneRef struct {
	Blob        string `json:"blob"`
	Key         string `json:"key"`
	HLC         string `json:"hlc"`
	DeletedAtMs int64  `json:"deleted_at_ms"`
}

// TombstoneGC 清理满足以下全部条件的过期墓碑（SPEC §4.4）：
//  1. entry.Deleted == true
//  2. nowMs - wallMs(entry.HLC) > maxAge.Milliseconds()（默认 90 天）
//  3. minDeviceLastSyncMs > wallMs(entry.HLC)（所有已知活跃设备均晚于该墓碑完成过同步）
//
// 若 minDeviceLastSyncMs <= 0（尚无有效活跃设备同步水位），为安全起见不执行任何回收。
func TombstoneGC(env *Envelope, nowMs int64, minDeviceLastSyncMs int64, maxAge time.Duration) int {
	if env == nil || len(env.Entries) == 0 || minDeviceLastSyncMs <= 0 {
		return 0
	}
	if maxAge <= 0 {
		maxAge = DefaultTombstoneMaxAge
	}
	maxAgeMs := maxAge.Milliseconds()
	removed := 0
	for k, e := range env.Entries {
		if !e.Deleted {
			continue
		}
		h, err := ParseHLC(e.HLC)
		if err != nil {
			continue
		}
		if nowMs-h.WallMs <= maxAgeMs {
			continue
		}
		if minDeviceLastSyncMs <= h.WallMs {
			continue
		}
		delete(env.Entries, k)
		removed++
	}
	return removed
}

// HasStaleDevice 判断设备是否超过 90 天未同步，用于触发「建议按云端为准」提示。
func HasStaleDevice(lastSyncMs, nowMs int64) bool {
	if lastSyncMs <= 0 || nowMs <= lastSyncMs {
		return false
	}
	return nowMs-lastSyncMs > DefaultTombstoneMaxAge.Milliseconds()
}

func cloneEntry(e Entry) Entry {
	var v json.RawMessage
	if e.Value != nil {
		v = make(json.RawMessage, len(e.Value))
		copy(v, e.Value)
	}
	return Entry{
		HLC:     e.HLC,
		Deleted: e.Deleted,
		Value:   v,
	}
}

func entriesEqual(a, b Entry) bool {
	if a.HLC != b.HLC || a.Deleted != b.Deleted {
		return false
	}
	return bytes.Equal(compactJSON(a.Value), compactJSON(b.Value))
}

func compactJSON(raw json.RawMessage) []byte {
	t := bytes.TrimSpace(raw)
	if len(t) == 0 {
		return []byte("null")
	}
	var buf bytes.Buffer
	if err := json.Compact(&buf, t); err != nil {
		return t
	}
	return buf.Bytes()
}

func absDiffInt64(a, b int64) int64 {
	if a >= b {
		return a - b
	}
	d := b - a
	if d < 0 {
		return math.MaxInt64
	}
	return d
}
