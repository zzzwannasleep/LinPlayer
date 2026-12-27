package player

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"strings"
	"testing"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/paths"
	"linplayer/core/shaders"
)

func waitArnetReadyState(t *testing.T, seqBase int64, level, wantStatus string) ArnetState {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for i := int64(0); time.Now().Before(deadline); i++ {
		r := call(t, seqBase+i, "player.arnetState", nil)
		if !r.OK {
			t.Fatalf("player.arnetState 失败: %s", r.Msg)
		}
		var st ArnetState
		if err := json.Unmarshal(r.Data, &st); err != nil {
			t.Fatal(err)
		}
		for _, lv := range st.Levels {
			if lv.ID == level && lv.Status == wantStatus && !st.Busy {
				return st
			}
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("等待 %s 状态变为 %s 超时", level, wantStatus)
	return ArnetState{}
}

func TestArnetStatePrepareRemoveAndShaderLevels联动(t *testing.T) {
	setup(t)
	resetArnetStateForTest()
	resetShaderMemory()
	curShader.Store("")
	setShaderScope("")

	origWait := shaderWaitWindow
	shaderWaitWindow = 10 * time.Millisecond
	defer func() { shaderWaitWindow = origWait }()

	origDL := arnetDownloadFn
	origPC := precompileArnetFn
	defer func() {
		arnetDownloadFn = origDL
		precompileArnetFn = origPC
		resetArnetStateForTest()
	}()

	// 1. 初始状态：桌面端 8 档全为 not_installed
	r := call(t, 7001, "player.arnetState", nil)
	if !r.OK {
		t.Fatalf("player.arnetState 失败: %s", r.Msg)
	}
	var st ArnetState
	if err := json.Unmarshal(r.Data, &st); err != nil {
		t.Fatal(err)
	}
	if len(st.Levels) != len(shaders.ArnetSpecs()) {
		t.Fatalf("档位数不对: got=%d want=%d", len(st.Levels), len(shaders.ArnetSpecs()))
	}
	for _, lv := range st.Levels {
		if lv.Status != "not_installed" {
			t.Errorf("初始档位 %s 应为 not_installed, 实得 %s", lv.ID, lv.Status)
		}
	}

	// 2. 未就绪时 setShaderLevel 必须拒绝并给出明确中文提示
	r = call(t, 7002, "player.setShaderLevel", map[string]any{"level": "arnet_b8"})
	if r.OK {
		t.Fatal("未就绪的 ARNet 档位不应允许直接启用")
	}
	if !strings.Contains(r.Msg, "画质与补帧") {
		t.Fatalf("错误提示应引导用户去「画质与补帧」页, 实得: %q", r.Msg)
	}

	// 3. 模拟 arnetPrepare 成功流程
	arnetDownloadFn = func(ctx context.Context, dir, id string, onProgress func(done, total int64)) (string, error) {
		if onProgress != nil {
			onProgress(50000, 171068)
			onProgress(171068, 171068)
		}
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return "", err
		}
		p := shaders.ArnetShaderPath(dir, id)
		if err := os.WriteFile(p, []byte("//!HOOK LUMA\n//!WHEN LUMA.w 2048 < LUMA.h 1200 < *\n"), 0o644); err != nil {
			return "", err
		}
		return p, nil
	}
	precompileCalled := false
	precompileArnetFn = func(ctx context.Context, shaderPath string) error {
		precompileCalled = true
		return nil
	}

	r = call(t, 7003, "player.arnetPrepare", map[string]any{"level": "arnet_b8"})
	if !r.OK {
		t.Fatalf("player.arnetPrepare 失败: %s", r.Msg)
	}
	var prep ArnetPrepareResult
	if err := json.Unmarshal(r.Data, &prep); err != nil {
		t.Fatal(err)
	}
	if !prep.Started || prep.Level != "arnet_b8" {
		t.Fatalf("arnetPrepare 回执异常: %+v", prep)
	}

	st = waitArnetReadyState(t, 7100, "arnet_b8", "ready")
	if !precompileCalled {
		t.Fatal("precompileArnetFn 未被调用")
	}

	// 4. 就绪后 player.shaderLevels 中应出现 arnet_b8 (Group: "ARNet")
	r = call(t, 7200, "player.shaderLevels", nil)
	if !r.OK {
		t.Fatalf("player.shaderLevels 失败: %s", r.Msg)
	}
	var levels []ShaderLevel
	if err := json.Unmarshal(r.Data, &levels); err != nil {
		t.Fatal(err)
	}
	foundArnet := false
	for _, lv := range levels {
		if lv.ID == "arnet_b8" {
			foundArnet = true
			if lv.Group != "ARNet" {
				t.Errorf("arnet_b8 的 Group 应为 ARNet, 实得 %q", lv.Group)
			}
		}
	}
	if !foundArnet {
		t.Fatal("就绪的 arnet_b8 未出现在 player.shaderLevels 中")
	}

	// 5. 选中已就绪的 arnet_b8
	r = call(t, 7201, "player.setShaderLevel", map[string]any{"level": "arnet_b8"})
	if !r.OK {
		t.Fatalf("启用已就绪的 arnet_b8 失败: %s", r.Msg)
	}
	if got := currentShaderLevel(); got != "arnet_b8" {
		t.Fatalf("当前档位应为 arnet_b8, 实得 %q", got)
	}
	if got := config.Current().PrefsOf().ShaderLevel; got != "arnet_b8" {
		t.Fatalf("持久化档位应为 arnet_b8, 实得 %q", got)
	}

	// 6. 删除正在使用的 arnet_b8 → 文件移除且自动切回 off
	r = call(t, 7202, "player.arnetRemove", map[string]any{"level": "arnet_b8"})
	if !r.OK {
		t.Fatalf("player.arnetRemove 失败: %s", r.Msg)
	}
	if shaders.IsArnetReady(paths.ArnetDir(), "arnet_b8") {
		t.Fatal("删除后不应仍为 ready")
	}
	if got := currentShaderLevel(); got != "off" {
		t.Fatalf("删除当前档位后应切回 off, 实得 %q", got)
	}
	if got := config.Current().PrefsOf().ShaderLevel; got != "off" {
		t.Fatalf("删除当前档位后持久化配置应切回 off, 实得 %q", got)
	}
}

func TestArnetPrepare编译失败与ApplySavedShader回落不覆盖偏好(t *testing.T) {
	setup(t)
	resetArnetStateForTest()
	curShader.Store("")
	setShaderScope("")

	origDL := arnetDownloadFn
	origPC := precompileArnetFn
	defer func() {
		arnetDownloadFn = origDL
		precompileArnetFn = origPC
		resetArnetStateForTest()
	}()

	// 模拟下载成功但预编译失败
	arnetDownloadFn = func(ctx context.Context, dir, id string, onProgress func(done, total int64)) (string, error) {
		_ = os.MkdirAll(dir, 0o755)
		p := shaders.ArnetShaderPath(dir, id)
		_ = os.WriteFile(p, []byte("// broken"), 0o644)
		return p, nil
	}
	precompileArnetFn = func(ctx context.Context, shaderPath string) error {
		return errors.New("mock d3d11 compile error")
	}

	r := call(t, 7301, "player.arnetPrepare", map[string]any{"level": "arnet_b32"})
	if !r.OK {
		t.Fatalf("player.arnetPrepare 启动失败: %s", r.Msg)
	}
	st := waitArnetReadyState(t, 7310, "arnet_b32", "failed")
	for _, lv := range st.Levels {
		if lv.ID == "arnet_b32" && !strings.Contains(lv.Error, "mock d3d11 compile error") {
			t.Fatalf("失败原因未回显: %+v", lv)
		}
	}

	// 起播恢复未就绪的 arnet_b64 时：进程回落 off，但持久化偏好不被抹掉
	c := config.Current()
	p := c.PrefsOf()
	p.ShaderLevel = "arnet_b64"
	if err := c.SetPrefs(p); err != nil {
		t.Fatal(err)
	}
	curShader.Store("")
	applySavedShader("arnet_b64")
	if got := currentShaderLevel(); got != "off" {
		t.Fatalf("未就绪档位起播应回落 off, 实得 %q", got)
	}
	if got := config.Current().PrefsOf().ShaderLevel; got != "arnet_b64" {
		t.Fatalf("起播回落不应覆盖持久化偏好, 实得 %q", got)
	}

	// 未知档位必须返回 EInvalid
	r = call(t, 7399, "player.arnetPrepare", map[string]any{"level": "arnet_unknown"})
	if r.OK || r.Code != bus.EInvalid {
		t.Fatalf("未知档位应返回 EInvalid, 实得 ok=%v code=%s", r.OK, r.Code)
	}
}
