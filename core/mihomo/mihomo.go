//go:build !no_mihomo

// Package mihomo 将官方 MetaCubeX/mihomo 内核直接内嵌在 LinPlayer 核心层进程内运行。
//
// 相比起外部二进制子进程：
//  1. 无需用户或脚本另行拉取内核，直接随 liblpcore.so 内置在 TV 安装包中；
//  2. 无 Android 10+ W^X / SELinux execve 权限问题，也完全兼容 x86 模拟器的 ARM 转译；
//  3. 内置精简版 geoip.metadb（~409KB），首次冷启动不依赖 GitHub 外网下载 MMDB。
package mihomo

import (
	"context"
	_ "embed"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	mlog "github.com/metacubex/mihomo/log"

	"linplayer/core/bus"
	"linplayer/core/paths"
)

//go:embed geoip.metadb
var embeddedGeoIP []byte

const KernelVersion = "v1.19.35"

const maxLogLines = 120

var (
	mu         sync.Mutex
	running    bool
	controller string
	homeDir    string
	logOnce    sync.Once

	logMu   sync.RWMutex
	logRing []string
)

func init() {
	C.Version = KernelVersion
	C.Meta = true
}

func appendLog(line string) {
	line = strings.TrimSpace(line)
	if line == "" {
		return
	}
	if len(line) > 280 {
		line = line[:280]
	}
	ts := time.Now().Format("15:04:05")
	entry := "[" + ts + "] " + line
	logMu.Lock()
	if len(logRing) >= maxLogLines {
		logRing = append(logRing[1:], entry)
	} else {
		logRing = append(logRing, entry)
	}
	logMu.Unlock()
}

func snapshotLogs() []string {
	logMu.RLock()
	defer logMu.RUnlock()
	out := make([]string, len(logRing))
	copy(out, logRing)
	return out
}

func ensureLogSubscriber() {
	logOnce.Do(func() {
		sub := mlog.Subscribe()
		go func() {
			for ev := range sub {
				appendLog(fmt.Sprintf("%s %s", ev.Type(), ev.Payload))
			}
		}()
	})
}

func ensureHomeFiles(dir string) error {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return fmt.Errorf("创建 Mihomo 目录失败: %w", err)
	}
	mmdbPath := filepath.Join(dir, "geoip.metadb")
	if fi, err := os.Stat(mmdbPath); err != nil || fi.Size() == 0 {
		if err := os.WriteFile(mmdbPath, embeddedGeoIP, 0o644); err != nil {
			return fmt.Errorf("写入内置 geoip.metadb 失败: %w", err)
		}
	}
	return nil
}

// Start 启动或重载内嵌 Mihomo 内核，同时监听本地混合代理端口与 External Controller REST API。
func Start(configYAML, ctrlAddr, secret, customHome string) (map[string]any, error) {
	mu.Lock()
	defer mu.Unlock()

	ensureLogSubscriber()

	dir := strings.TrimSpace(customHome)
	if dir == "" {
		dir = paths.MihomoDir()
	}
	if err := ensureHomeFiles(dir); err != nil {
		appendLog("ERR " + err.Error())
		return nil, err
	}

	raw := strings.TrimSpace(configYAML)
	if raw == "" {
		return nil, fmt.Errorf("缺少 Mihomo 配置内容")
	}

	cfgPath := filepath.Join(dir, "config.yaml")
	if err := os.WriteFile(cfgPath, []byte(raw), 0o600); err != nil {
		appendLog("ERR 写入配置失败: " + err.Error())
		return nil, fmt.Errorf("写入 Mihomo 配置失败: %w", err)
	}

	C.SetHomeDir(dir)
	C.SetConfig(cfgPath)
	C.Version = KernelVersion
	if err := config.Init(dir); err != nil {
		appendLog("ERR 初始化配置目录失败: " + err.Error())
		return nil, fmt.Errorf("初始化 Mihomo 目录失败: %w", err)
	}

	ctrl := strings.TrimSpace(ctrlAddr)
	if ctrl == "" {
		ctrl = "127.0.0.1:19090"
	}

	opts := []hub.Option{
		hub.WithExternalController(ctrl),
		hub.WithSecret(secret),
	}

	appendLog(fmt.Sprintf("正在启动内置 Mihomo 内核 %s (ctrl=%s)", KernelVersion, ctrl))
	if err := hub.Parse([]byte(raw), opts...); err != nil {
		appendLog("ERR 启动失败: " + err.Error())
		return nil, fmt.Errorf("Mihomo 配置解析/启动失败: %w", err)
	}

	running = true
	controller = ctrl
	homeDir = dir
	appendLog(fmt.Sprintf("内置 Mihomo 内核已就绪 (%s)", ctrl))

	return map[string]any{
		"running":    true,
		"version":    KernelVersion,
		"controller": ctrl,
		"home_dir":   dir,
	}, nil
}

// Stop 停止内嵌 Mihomo 监听与控制器。
func Stop() map[string]any {
	mu.Lock()
	defer mu.Unlock()

	if running {
		appendLog("正在停止内置 Mihomo 内核")
		route.ReCreateServer(&route.Config{})
		executor.Shutdown()
		running = false
		controller = ""
		appendLog("内置 Mihomo 内核已停止")
	}
	return map[string]any{
		"running": false,
		"version": KernelVersion,
	}
}

// Status 返回当前运行状态、版本号与控制器地址。
func Status() map[string]any {
	mu.Lock()
	r := running
	c := controller
	h := homeDir
	mu.Unlock()
	return map[string]any{
		"running":    r,
		"version":    KernelVersion,
		"controller": c,
		"home_dir":   h,
	}
}

// RegisterCommands 向核心层命令总线注册 mihomo.* 命令。
func RegisterCommands() {
	bus.Register("mihomo.start", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		yamlStr, _ := a["config_yaml"].(string)
		ctrl, _ := a["controller"].(string)
		secret, _ := a["secret"].(string)
		dir, _ := a["home_dir"].(string)
		out, err := Start(yamlStr, ctrl, secret, dir)
		if err != nil {
			return nil, bus.NewErr(bus.EInvalid, err.Error())
		}
		return out, nil
	})

	bus.Register("mihomo.stop", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return Stop(), nil
	})

	bus.Register("mihomo.status", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return Status(), nil
	})

	bus.Register("mihomo.logs", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return map[string]any{"lines": snapshotLogs()}, nil
	})
}
