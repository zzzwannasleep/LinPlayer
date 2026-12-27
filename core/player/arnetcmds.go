package player

// ARNet 实时神经网络超分辨率命令层：
//   - player.arnetState   查询显卡信息、任务状态、当前档位及各档就绪情况
//   - player.arnetPrepare 异步下载 + SHA256 校验 + 守卫改写 + 离屏预编译，持续推送 player.arnetProgress
//   - player.arnetRemove  删除本地着色器与就绪标记，若当前选中则自动切回 off

import (
	"context"
	"fmt"
	"os"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/interp"
	"linplayer/core/paths"
	"linplayer/core/shaders"
)

// ArnetLevelState 单个 ARNet 档位在设置页展示的状态。
type ArnetLevelState struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Subtitle string `json:"subtitle"`
	Category string `json:"category"`
	Bytes    int64  `json:"bytes"`
	Status   string `json:"status"` // "not_installed" | "downloading" | "compiling" | "ready" | "failed"
	Selected bool   `json:"selected"`
	Error    string `json:"error"`
}

// ArnetState player.arnetState 的返回结构。
type ArnetState struct {
	GPU         string            `json:"gpu"`
	Busy        bool              `json:"busy"`
	ActiveLevel string            `json:"active_level"`
	Levels      []ArnetLevelState `json:"levels"`
}

// ArnetPrepareResult player.arnetPrepare 的同步回执。
type ArnetPrepareResult struct {
	Started      bool   `json:"started"`
	Level        string `json:"level"`
	AlreadyReady bool   `json:"already_ready,omitempty"`
}

// ArnetProgressEvent player.arnetProgress 总线推送结构。
type ArnetProgressEvent struct {
	Level   string `json:"level"`
	Stage   string `json:"stage"` // "downloading" | "compiling" | "ready" | "failed"
	Done    int64  `json:"done"`
	Total   int64  `json:"total"`
	Message string `json:"message"`
}

var (
	arnetMu        sync.Mutex
	arnetBusy      bool
	arnetBusyLevel string
	arnetBusyStage string
	arnetLastErr   = map[string]string{}

	// 测试可替换的钩子，避免单测依赖外网与真实 GPU 驱动。
	arnetDownloadFn   = shaders.DownloadArnet
	precompileArnetFn = precompileArnetShader
)

func resetArnetStateForTest() {
	arnetMu.Lock()
	arnetBusy = false
	arnetBusyLevel = ""
	arnetBusyStage = ""
	arnetLastErr = map[string]string{}
	arnetMu.Unlock()
}

func emitArnetProgress(ev ArnetProgressEvent) {
	bus.Emit("player.arnetProgress", ev, "player.arnetProgress")
}

func registerArnetCommands() {
	// player.arnetState 查询当前 ARNet 档位清单与就绪状态。
	bus.Register("player.arnetState", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		gpuName := ""
		if name, _, err := interp.Device(); err == nil {
			gpuName = name
		}
		active := currentShaderLevel()
		dir := paths.ArnetDir()
		specs := shaders.ArnetSpecs()

		arnetMu.Lock()
		busy := arnetBusy
		busyLevel := arnetBusyLevel
		busyStage := arnetBusyStage
		errs := make(map[string]string, len(arnetLastErr))
		for k, v := range arnetLastErr {
			errs[k] = v
		}
		arnetMu.Unlock()

		levels := make([]ArnetLevelState, 0, len(specs))
		for _, sp := range specs {
			st := "not_installed"
			errMsg := ""
			switch {
			case busy && busyLevel == sp.ID:
				st = busyStage
			case shaders.IsArnetReady(dir, sp.ID):
				st = "ready"
			case errs[sp.ID] != "":
				st = "failed"
				errMsg = errs[sp.ID]
			}
			levels = append(levels, ArnetLevelState{
				ID:       sp.ID,
				Name:     sp.Name,
				Subtitle: sp.Subtitle,
				Category: sp.Category,
				Bytes:    sp.Bytes,
				Status:   st,
				Selected: active == sp.ID,
				Error:    errMsg,
			})
		}

		return ArnetState{
			GPU:         gpuName,
			Busy:        busy,
			ActiveLevel: active,
			Levels:      levels,
		}, nil
	})

	// player.arnetPrepare 异步下载、校验、守卫改写并预编译指定 ARNet 档位。
	bus.Register("player.arnetPrepare", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		level, _ := a["level"].(string)
		spec, ok := shaders.ArnetSpecOf(level)
		if !ok {
			return nil, bus.NewErr(bus.EInvalid, "未知的 ARNet 档位: %s", level)
		}
		if shaders.CurrentTier() == shaders.TierMedium && !spec.AllowMedium {
			return nil, bus.NewErr(bus.EInvalid, "当前设备不支持该 ARNet 档位: %s", level)
		}
		dir := paths.ArnetDir()

		arnetMu.Lock()
		if shaders.IsArnetReady(dir, spec.ID) {
			delete(arnetLastErr, spec.ID)
			arnetMu.Unlock()
			emitArnetProgress(ArnetProgressEvent{
				Level:   spec.ID,
				Stage:   "ready",
				Done:    spec.Bytes,
				Total:   spec.Bytes,
				Message: "已就绪",
			})
			return ArnetPrepareResult{Started: false, Level: spec.ID, AlreadyReady: true}, nil
		}
		if arnetBusy {
			curBusy := arnetBusyLevel
			arnetMu.Unlock()
			return nil, bus.NewErr(bus.EInvalid, "已有 ARNet 档位正在准备中: %s", curBusy)
		}
		arnetBusy = true
		arnetBusyLevel = spec.ID
		arnetBusyStage = "downloading"
		delete(arnetLastErr, spec.ID)
		arnetMu.Unlock()

		go runArnetPrepare(spec, dir)
		return ArnetPrepareResult{Started: true, Level: spec.ID}, nil
	})

	// player.arnetRemove 删除指定 ARNet 档位文件与就绪标记；若当前正在使用则自动切回 off。
	bus.Register("player.arnetRemove", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		level, _ := a["level"].(string)
		spec, ok := shaders.ArnetSpecOf(level)
		if !ok {
			return nil, bus.NewErr(bus.EInvalid, "未知的 ARNet 档位: %s", level)
		}

		arnetMu.Lock()
		if arnetBusy && arnetBusyLevel == spec.ID {
			arnetMu.Unlock()
			return nil, bus.NewErr(bus.EInvalid, "该档位正在下载或编译中，暂不可删除")
		}
		delete(arnetLastErr, spec.ID)
		arnetMu.Unlock()

		if err := shaders.RemoveArnet(paths.ArnetDir(), spec.ID); err != nil {
			return nil, bus.NewErr(bus.EInternal, "删除 ARNet 文件失败: %v", err)
		}

		// 若当前生效或持久化的档位正好是被删的档位，自动切回 off。
		activeMatch := currentShaderLevel() == spec.ID
		c := config.Current()
		p := c.PrefsOf()
		prefChanged := false
		if p.ShaderLevel == spec.ID {
			p.ShaderLevel = "off"
			prefChanged = true
		}
		if len(p.ShaderBySeries) > 0 {
			var cloned map[string]string
			for k, v := range p.ShaderBySeries {
				if v == spec.ID {
					if cloned == nil {
						cloned = make(map[string]string, len(p.ShaderBySeries))
						for ck, cv := range p.ShaderBySeries {
							cloned[ck] = cv
						}
					}
					cloned[k] = "off"
					prefChanged = true
				}
			}
			if cloned != nil {
				p.ShaderBySeries = cloned
			}
		}
		if prefChanged {
			if err := c.SetPrefs(p); err == nil {
				_ = c.Save()
			}
		}
		if activeMatch {
			setProp("glsl-shader-opts", "")
			setProp("glsl-shaders", "")
			curShader.Store("off")
		}

		return map[string]any{"removed": true, "level": spec.ID}, nil
	})
}

func runArnetPrepare(spec shaders.ArnetSpec, dir string) {
	defer func() {
		arnetMu.Lock()
		arnetBusy = false
		arnetBusyLevel = ""
		arnetBusyStage = ""
		arnetMu.Unlock()
	}()

	fail := func(err error) {
		msg := err.Error()
		arnetMu.Lock()
		arnetLastErr[spec.ID] = msg
		arnetMu.Unlock()
		bus.Logf("warn", "ARNet 档位 %s 准备失败: %s", spec.ID, msg)
		emitArnetProgress(ArnetProgressEvent{
			Level:   spec.ID,
			Stage:   "failed",
			Total:   spec.Bytes,
			Message: msg,
		})
	}

	emitArnetProgress(ArnetProgressEvent{
		Level:   spec.ID,
		Stage:   "downloading",
		Done:    0,
		Total:   spec.Bytes,
		Message: "正在下载 0%",
	})

	lastEmit := time.Time{}
	shaderPath, err := arnetDownloadFn(context.Background(), dir, spec.ID, func(done, total int64) {
		if total <= 0 {
			total = spec.Bytes
		}
		if time.Since(lastEmit) < 150*time.Millisecond && done < total {
			return
		}
		lastEmit = time.Now()
		pct := int64(0)
		if total > 0 {
			pct = done * 100 / total
			if pct > 100 {
				pct = 100
			}
		}
		emitArnetProgress(ArnetProgressEvent{
			Level:   spec.ID,
			Stage:   "downloading",
			Done:    done,
			Total:   total,
			Message: fmt.Sprintf("正在下载 %d%%", pct),
		})
	})
	if err != nil {
		fail(err)
		return
	}

	arnetMu.Lock()
	arnetBusyStage = "compiling"
	arnetMu.Unlock()

	emitArnetProgress(ArnetProgressEvent{
		Level:   spec.ID,
		Stage:   "compiling",
		Done:    spec.Bytes,
		Total:   spec.Bytes,
		Message: "正在预编译着色器缓存…",
	})

	_ = os.MkdirAll(paths.ShaderCacheDir(), 0o755)
	if err := precompileArnetFn(context.Background(), shaderPath); err != nil {
		fail(err)
		return
	}

	if err := shaders.WriteArnetReadyMark(dir, spec.ID, precompileArnetVO()); err != nil {
		fail(err)
		return
	}

	arnetMu.Lock()
	delete(arnetLastErr, spec.ID)
	arnetMu.Unlock()

	bus.Logf("info", "ARNet 档位 %s 下载并预编译就绪", spec.ID)
	emitArnetProgress(ArnetProgressEvent{
		Level:   spec.ID,
		Stage:   "ready",
		Done:    spec.Bytes,
		Total:   spec.Bytes,
		Message: "已就绪",
	})
}
