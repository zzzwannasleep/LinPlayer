//go:build windows

package player

import "testing"

func TestWindowsSurfaceOptions_包含D3D11零拷贝关键项(t *testing.T) {
	opts := map[string]string{}
	for _, kv := range windowsSurfaceOptions(0x123456) {
		opts[kv[0]] = kv[1]
	}
	for k, want := range map[string]string{
		"wid":          "1193046",
		"force-window": "yes",
		"gpu-api":      "d3d11",
		"gpu-context":  "d3d11",
		"vo":           "gpu-next",
	} {
		if opts[k] != want {
			t.Fatalf("windowsSurfaceOptions[%s] = %q, 期望 %q", k, opts[k], want)
		}
	}
}

func TestSetSurface_拒绝非法kind或空HWND(t *testing.T) {
	if rc := SetSurface(1, 123, 1280, 720); rc == 0 {
		t.Fatalf("Windows 不应接受 kind=1(Android Surface),实得 rc=0")
	}
	if rc := SetSurface(SurfaceKindHWND, 0, 1280, 720); rc == 0 {
		t.Fatalf("HWND=0 必须被拒绝,实得 rc=0")
	}
	if rc := SetSurface(SurfaceKindHWND, -5, 1280, 720); rc == 0 {
		t.Fatalf("负数 HWND 必须被拒绝,实得 rc=0")
	}
	if rc := SetSurface(0, 0, 0, 0); rc != 0 {
		t.Fatalf("未绑定时 kind=0 解绑应幂等返回 0,实得 %d", rc)
	}
}

func TestPlatformOptions_无待绑HWND时不覆盖桌面GL默认项(t *testing.T) {
	pendingWinWid.Store(0)
	if opts := platformOptions(); opts != nil {
		t.Fatalf("未设置 pendingWinWid 时应返回 nil 保持通道 B 默认,实得 %v", opts)
	}
	pendingWinWid.Store(4242)
	defer pendingWinWid.Store(0)
	opts := platformOptions()
	if len(opts) == 0 {
		t.Fatal("设置 pendingWinWid 后 platformOptions 不应为空")
	}
}
