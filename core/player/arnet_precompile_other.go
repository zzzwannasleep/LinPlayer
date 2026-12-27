//go:build !windows

package player

import "context"

func precompileArnetVO() string { return "" }

// precompileArnetShader 非 Windows 端无独立离屏预编译通道，
// 下载校验并改写落盘后直接标记就绪，首次播片时由 mpv 实时编译写入 ShaderCacheDir。
func precompileArnetShader(ctx context.Context, shaderPath string) error {
	return nil
}
