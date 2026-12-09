package prefs

import (
	"context"
	"strings"
	"sync"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/transcribe"
)

// AsrSettings 设置页展示与编辑本地 AI 听译的完整载荷。
type AsrSettings struct {
	Enabled       bool                        `json:"enabled"`
	DefaultModel  string                      `json:"default_model"`
	Backend       string                      `json:"backend"`
	Language      string                      `json:"language"`
	AutoTranslate bool                        `json:"auto_translate"`
	MirrorBase    string                      `json:"mirror_base"`
	Models        []transcribe.ModelInfo      `json:"models"`
	Engine        transcribe.EngineStatusInfo `json:"engine"`
	Hardware      transcribe.HardwareInfo     `json:"hardware"`
	LegacyModels  []transcribe.LegacyModelInfo `json:"legacy_models"`
}

func asrSettingsSnapshot(p config.Prefs) AsrSettings {
	c := p.ASROf()
	return AsrSettings{
		Enabled:       c.Enabled,
		DefaultModel:  c.DefaultModel,
		Backend:       c.Backend,
		Language:      c.Language,
		AutoTranslate: c.AutoTranslate,
		MirrorBase:    c.MirrorBase,
		Models:        transcribe.ListModelInfos(),
		Engine:        transcribe.CurrentEngineStatus(),
		Hardware:      transcribe.ProbeHardware(p.GPURenderActive()),
		LegacyModels:  transcribe.LegacyModelFiles(),
	}
}

var asrDownloadMu sync.Mutex

func registerASRCommands() {
	bus.Register("prefs.getAsr", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		p := config.Current().PrefsOf()
		return asrSettingsSnapshot(p), nil
	})

	bus.Register("prefs.setAsr", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		c := config.Current()
		p := c.PrefsOf()
		cur := p.ASROf()

		if v, ok := a["enabled"].(bool); ok {
			cur.Enabled = v
		}
		if v, ok := a["default_model"].(string); ok {
			m, err := transcribe.ModelOf(strings.TrimSpace(v))
			if err != nil {
				return nil, bus.NewErr(bus.EInvalid, "%v", err)
			}
			cur.DefaultModel = string(m)
		}
		if v, ok := a["backend"].(string); ok {
			b := strings.ToLower(strings.TrimSpace(v))
			if b != "auto" && b != "cpu" && b != "gpu" {
				return nil, bus.NewErr(bus.EInvalid, "推理后端仅支持 auto / cpu / gpu")
			}
			cur.Backend = b
		}
		if v, ok := a["language"].(string); ok {
			l := strings.ToLower(strings.TrimSpace(v))
			switch l {
			case "auto", "ja", "ko", "en", "zh":
				cur.Language = l
			default:
				return nil, bus.NewErr(bus.EInvalid, "源语种仅支持 auto / ja / ko / en / zh")
			}
		}
		if v, ok := a["auto_translate"].(bool); ok {
			cur.AutoTranslate = v
		}
		if v, ok := a["mirror_base"].(string); ok {
			cur.MirrorBase = strings.TrimRight(strings.TrimSpace(v), "/")
		}

		clamped := cur.Clamped()
		p.ASR = &clamped
		if err := save(c, p); err != nil {
			return nil, err
		}
		return asrSettingsSnapshot(p), nil
	})

	bus.Register("prefs.probeAsrHardware", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		p := config.Current().PrefsOf()
		return map[string]any{
			"hardware": transcribe.ProbeHardware(p.GPURenderActive()),
			"engine":   transcribe.CurrentEngineStatus(),
		}, nil
	})

	bus.Register("prefs.downloadAsrEngine", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		mode, _ := a["mode"].(string)
		mode = strings.ToLower(strings.TrimSpace(mode))
		if mode != "cpu" && mode != "gpu" && mode != "both" {
			return nil, bus.NewErr(bus.EInvalid, "mode 仅支持 cpu / gpu / both")
		}
		if !asrDownloadMu.TryLock() {
			return nil, bus.NewErr(bus.EInvalid, "已有 ASR 下载任务正在进行，请稍候")
		}
		defer asrDownloadMu.Unlock()

		var lastPct int64 = -1
		err := transcribe.DownloadEngine(ctx, mode, func(stage string, done, total int64) {
			var pct int64
			if total > 0 {
				pct = done * 100 / total
			}
			if pct != lastPct {
				lastPct = pct
				bus.Emit("prefs.asrDownloadProgress", map[string]any{
					"kind":    "engine",
					"target":  mode,
					"stage":   stage,
					"done":    done,
					"total":   total,
					"percent": pct,
				}, "")
			}
		})
		if err != nil {
			return nil, bus.NewErr(bus.EUpstream, "%v", err)
		}
		p := config.Current().PrefsOf()
		return asrSettingsSnapshot(p), nil
	})

	bus.Register("prefs.downloadAsrModel", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		key, _ := a["model"].(string)
		m, err := transcribe.ModelOf(strings.TrimSpace(key))
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "%v", err)
		}
		mirror, _ := a["mirror_base"].(string)
		if strings.TrimSpace(mirror) == "" {
			mirror = config.Current().PrefsOf().ASROf().MirrorBase
		}
		if !asrDownloadMu.TryLock() {
			return nil, bus.NewErr(bus.EInvalid, "已有 ASR 下载任务正在进行，请稍候")
		}
		defer asrDownloadMu.Unlock()

		var lastPct int64 = -1
		_, err = transcribe.Download(ctx, m, mirror, func(done, total int64) {
			var pct int64
			if total > 0 {
				pct = done * 100 / total
			}
			if pct != lastPct {
				lastPct = pct
				bus.Emit("prefs.asrDownloadProgress", map[string]any{
					"kind":    "model",
					"target":  string(m),
					"stage":   "正在下载 " + m.DisplayName(),
					"done":    done,
					"total":   total,
					"percent": pct,
				}, "")
			}
		})
		if err != nil {
			return nil, bus.NewErr(bus.EUpstream, "%v", err)
		}
		p := config.Current().PrefsOf()
		return asrSettingsSnapshot(p), nil
	})

	bus.Register("prefs.deleteAsrModel", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		key, _ := a["model"].(string)
		m, err := transcribe.ModelOf(strings.TrimSpace(key))
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, "%v", err)
		}
		if err := transcribe.Delete(m); err != nil {
			return nil, bus.NewErr(bus.EInternal, "%v", err)
		}
		p := config.Current().PrefsOf()
		return asrSettingsSnapshot(p), nil
	})

	bus.Register("prefs.purgeLegacyWhisperModels", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		removed, freed, err := transcribe.PurgeLegacyModels()
		if err != nil {
			return nil, bus.NewErr(bus.EInternal, "%v", err)
		}
		p := config.Current().PrefsOf()
		return map[string]any{
			"removed":     removed,
			"freed_bytes": freed,
			"settings":    asrSettingsSnapshot(p),
		}, nil
	})
}
