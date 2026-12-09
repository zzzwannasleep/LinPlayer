package translate

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"linplayer/core/paths"
)

// CacheDir 返回 AI 翻译本地缓存目录（userdata/cache/subs/ai）。
func CacheDir() string {
	return filepath.Join(paths.CacheDir(), "subs", "ai")
}

// CacheKey 计算译文缓存键：sha256(规范化原文哈希 + 目标语言 + 术语表)。
// 故意不把样式编号/排布方案绑死到译文 JSON 缓存键中，从而让用户在播放页
// 秒切 5 套样式或 2 种排布时零重译、零 Token 消耗。
func CacheKey(doc *Document, targetLang, glossary string) string {
	h := sha256.New()
	if doc != nil {
		h.Write([]byte(doc.ContentHash()))
	}
	h.Write([]byte("|lang=" + normalizeTargetLang(targetLang)))
	h.Write([]byte("|glossary=" + strings.TrimSpace(glossary)))
	return hex.EncodeToString(h.Sum(nil))[:24]
}

// RenderCacheKey 计算包含样式与排布的 ASS 输出文件缓存键（与 SPEC §4.3 一致）。
func RenderCacheKey(doc *Document, targetLang string, stylePreset int, layoutOrder, bilingualMode, glossary string, applyPreset bool) string {
	h := sha256.New()
	if doc != nil {
		h.Write([]byte(doc.ContentHash()))
	}
	fmt.Fprintf(h, "|lang=%s|style=%d|layout=%s|bi=%s|preset=%v|glossary=%s",
		normalizeTargetLang(targetLang), stylePreset, layoutOrder, bilingualMode, applyPreset, strings.TrimSpace(glossary))
	return hex.EncodeToString(h.Sum(nil))[:24]
}

// CachedTranslations 落盘的译文缓存记录。
type CachedTranslations struct {
	TargetLang   string         `json:"target_lang"`
	TotalCues    int            `json:"total_cues"`
	Complete     bool           `json:"complete"`
	Translations map[int]string `json:"translations"`
}

// LoadCachedTranslations 读取已有译文缓存；未命中或损坏时返回 nil, false。
func LoadCachedTranslations(dir, key string) (*CachedTranslations, bool) {
	if dir == "" {
		dir = CacheDir()
	}
	p := filepath.Join(dir, key+".trans.json")
	b, err := os.ReadFile(p)
	if err != nil {
		return nil, false
	}
	var rec CachedTranslations
	if err := json.Unmarshal(b, &rec); err != nil || len(rec.Translations) == 0 {
		return nil, false
	}
	return &rec, true
}

// SaveCachedTranslations 原子写入译文缓存（仅在完整完成或确认有效片段时调用，避免中途取消污染）。
func SaveCachedTranslations(dir, key string, rec CachedTranslations) error {
	if dir == "" {
		dir = CacheDir()
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	b, err := json.Marshal(rec)
	if err != nil {
		return err
	}
	return WriteFileAtomic(filepath.Join(dir, key+".trans.json"), b)
}

// MediaCueEntry 单条字幕在持久化媒体缓存中的记录（跨断点/回跳/重开复用）。
type MediaCueEntry struct {
	StartSec   float64 `json:"s"`
	EndSec     float64 `json:"e"`
	Text       string  `json:"t"`
	PrefixTags string  `json:"p,omitempty"`
	Trans      string  `json:"tr,omitempty"`
}

// MediaCueCache 按影片+语言+术语表维度的跨片断增量缓存。
type MediaCueCache struct {
	TargetLang string                   `json:"target_lang"`
	Entries    map[string]MediaCueEntry `json:"entries"`
}

// MediaCacheKey 生成按影片+源语种+目标语种+术语表区分的持久化缓存键。
func MediaCacheKey(mediaID, srcLang, targetLang, glossary string) string {
	h := sha256.New()
	fmt.Fprintf(h, "media=%s|src=%s|lang=%s|glossary=%s",
		strings.TrimSpace(mediaID),
		strings.ToLower(strings.TrimSpace(srcLang)),
		normalizeTargetLang(targetLang),
		strings.TrimSpace(glossary),
	)
	return hex.EncodeToString(h.Sum(nil))[:24]
}

// CueSignature 生成单条字幕的稳定去重签名（精确到 0.1s + 单行化原文）。
func CueSignature(c Cue) string {
	return fmt.Sprintf("%.1f|%.1f|%s", c.StartSec, c.EndSec, flattenSingleLine(c.Text))
}

// LoadMediaCueCache 读取按影片维度的跨段译文缓存。
func LoadMediaCueCache(dir, key string) *MediaCueCache {
	if dir == "" {
		dir = CacheDir()
	}
	p := filepath.Join(dir, key+".cuecache.json")
	b, err := os.ReadFile(p)
	if err != nil {
		return &MediaCueCache{Entries: map[string]MediaCueEntry{}}
	}
	var rec MediaCueCache
	if err := json.Unmarshal(b, &rec); err != nil || rec.Entries == nil {
		return &MediaCueCache{Entries: map[string]MediaCueEntry{}}
	}
	return &rec
}

// SaveMediaCueCache 原子落盘按影片维度的跨段译文缓存。
func SaveMediaCueCache(dir, key string, rec *MediaCueCache) error {
	if rec == nil || len(rec.Entries) == 0 {
		return nil
	}
	if dir == "" {
		dir = CacheDir()
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	b, err := json.Marshal(rec)
	if err != nil {
		return err
	}
	return WriteFileAtomic(filepath.Join(dir, key+".cuecache.json"), b)
}

// WriteFileAtomic 写临时文件后原子替换，确保 mpv sub-reload 永不读到半截 ASS 文件。
func WriteFileAtomic(path string, data []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		// Windows 上目标文件被占用时兜底覆盖写
		if err2 := os.WriteFile(path, data, 0o644); err2 != nil {
			_ = os.Remove(tmp)
			return err2
		}
		_ = os.Remove(tmp)
	}
	return nil
}
