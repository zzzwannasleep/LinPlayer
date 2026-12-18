//go:build no_mihomo

package mihomo

import (
	"context"
	"fmt"

	"linplayer/core/bus"
)

const KernelVersion = "disabled"

// Start 在未编入 Mihomo 内核的构建（如移动端）中返回明确错误。
func Start(configYAML, ctrlAddr, secret, customHome string) (map[string]any, error) {
	return nil, fmt.Errorf("当前构建未内置 Mihomo 内核")
}

// Stop 在未编入 Mihomo 内核的构建中为空操作。
func Stop() map[string]any {
	return map[string]any{
		"running": false,
		"version": KernelVersion,
	}
}

// Status 返回未运行状态。
func Status() map[string]any {
	return map[string]any{
		"running":    false,
		"version":    KernelVersion,
		"controller": "",
		"home_dir":   "",
	}
}

// RegisterCommands 注册空实现命令，避免前端误调用时出现未知命令错误。
func RegisterCommands() {
	bus.Register("mihomo.start", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return nil, bus.NewErr(bus.EInvalid, "当前构建未内置 Mihomo 内核")
	})
	bus.Register("mihomo.stop", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return Stop(), nil
	})
	bus.Register("mihomo.status", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return Status(), nil
	})
	bus.Register("mihomo.logs", func(ctx context.Context, seq int64, a map[string]any) (any, error) {
		return map[string]any{"lines": []string{}}, nil
	})
}
