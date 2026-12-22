// mihomo-bin 是 TV 端独立运行的 Mihomo 代理内核可执行入口。
//
// 产物命名为 libmihomo.so 并打进 :tv 模块的 jniLibs/<abi>/，由 Android TV 端
// MihomoManager 通过 ProcessBuilder 拉起子进程运行：
//  1. 主库 liblpcore.so 彻底剥离 Mihomo（-tags no_mihomo），立省 ~44MB；
//  2. 子进程独立享受 GOMEMLIMIT / GOGC 内存限制，避免与主进程/播放器争抢堆内存；
//  3. 监听 SIGINT/SIGTERM 与 stdin EOF，父进程退出时自动释放端口、杜绝孤儿进程。
package main

import (
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"

	"linplayer/core/mihomo"
)

func main() {
	dir := flag.String("d", "", "mihomo home directory")
	cfgPath := flag.String("f", "", "mihomo config yaml file path")
	extCtl := flag.String("ext-ctl", "127.0.0.1:19090", "external controller address")
	secret := flag.String("secret", "", "external controller secret")
	showVersion := flag.Bool("v", false, "print kernel version and exit")
	flag.Parse()

	if *showVersion {
		fmt.Printf("linplayer-mihomo %s\n", mihomo.KernelVersion)
		os.Exit(0)
	}

	cfgFile := strings.TrimSpace(*cfgPath)
	if cfgFile == "" {
		fmt.Fprintln(os.Stderr, "mihomo-bin: missing required flag -f <configYaml>")
		os.Exit(2)
	}

	raw, err := os.ReadFile(cfgFile)
	if err != nil {
		fmt.Fprintf(os.Stderr, "mihomo-bin: read config %q failed: %v\n", cfgFile, err)
		os.Exit(1)
	}

	homeDir := strings.TrimSpace(*dir)
	if homeDir == "" {
		homeDir = filepath.Dir(cfgFile)
	}

	info, err := mihomo.Start(string(raw), strings.TrimSpace(*extCtl), *secret, homeDir)
	if err != nil {
		fmt.Fprintf(os.Stderr, "mihomo-bin: start failed: %v\n", err)
		os.Exit(1)
	}
	fmt.Fprintf(
		os.Stdout,
		"mihomo-bin: started version=%v controller=%v home=%v\n",
		info["version"],
		info["controller"],
		info["home_dir"],
	)

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)

	eofCh := make(chan struct{})
	go func() {
		defer close(eofCh)
		_, _ = io.Copy(io.Discard, os.Stdin)
	}()

	select {
	case sig := <-sigCh:
		fmt.Fprintf(os.Stdout, "mihomo-bin: received signal %v, shutting down\n", sig)
	case <-eofCh:
		fmt.Fprintln(os.Stdout, "mihomo-bin: stdin EOF, shutting down")
	}

	mihomo.Stop()
	os.Exit(0)
}
