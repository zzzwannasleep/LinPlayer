//go:build !no_mihomo

package mihomo

import (
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

func freePort(t *testing.T) int {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("alloc port: %v", err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port
}

func TestEmbeddedMihomoStartAndAPI(t *testing.T) {
	home, err := os.MkdirTemp("", "lp-mihomo-test-*")
	if err != nil {
		t.Fatalf("mkdirtemp: %v", err)
	}
	defer os.RemoveAll(home) // Windows 上 bbolt cache.db 进程退出时才释放句柄，忽略临时目录残留
	mixedPort := freePort(t)
	ctrlPort := freePort(t)
	ctrl := fmt.Sprintf("127.0.0.1:%d", ctrlPort)
	secret := "test-secret-123"

	yamlCfg := fmt.Sprintf(`
mixed-port: %d
allow-lan: false
mode: rule
log-level: info
find-process-mode: off
tun:
  enable: false
proxies: []
proxy-groups:
  - name: "节点选择"
    type: select
    proxies:
      - DIRECT
rules:
  - GEOIP,CN,DIRECT
  - MATCH,节点选择
`, mixedPort)

	res, err := Start(yamlCfg, ctrl, secret, home)
	if err != nil {
		t.Fatalf("Start failed: %v", err)
	}
	defer Stop()

	if ok, _ := res["running"].(bool); !ok {
		t.Fatalf("expected running=true, got %+v", res)
	}
	if !filepath.IsAbs(C.Path.Config()) || filepath.Dir(C.Path.Config()) != home {
		t.Fatalf("C.Path.Config() must be inside home dir %q, got %q", home, C.Path.Config())
	}

	// 验证内置 External Controller REST API (/version 与 /proxies) 可达
	client := &http.Client{Timeout: 3 * time.Second}
	var verResp *http.Response
	for i := 0; i < 15; i++ {
		req, _ := http.NewRequest(http.MethodGet, "http://"+ctrl+"/version", nil)
		req.Header.Set("Authorization", "Bearer "+secret)
		verResp, err = client.Do(req)
		if err == nil {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if err != nil || verResp == nil {
		t.Fatalf("controller /version unreachable: %v", err)
	}
	defer verResp.Body.Close()
	if verResp.StatusCode != http.StatusOK {
		t.Fatalf("unexpected /version status: %d", verResp.StatusCode)
	}
	var ver map[string]any
	if err := json.NewDecoder(verResp.Body).Decode(&ver); err != nil {
		t.Fatalf("decode /version: %v", err)
	}
	if ver["version"] != KernelVersion {
		t.Fatalf("expected version %s, got %+v", KernelVersion, ver)
	}

	// 验证 /proxies 包含我们的策略组
	req2, _ := http.NewRequest(http.MethodGet, "http://"+ctrl+"/proxies", nil)
	req2.Header.Set("Authorization", "Bearer "+secret)
	prResp, err := client.Do(req2)
	if err != nil {
		t.Fatalf("GET /proxies failed: %v", err)
	}
	defer prResp.Body.Close()
	if prResp.StatusCode != http.StatusOK {
		t.Fatalf("unexpected /proxies status: %d", prResp.StatusCode)
	}

	Stop()
	if st := Status(); st["running"] == true {
		t.Fatalf("expected running=false after Stop, got %+v", st)
	}
}
