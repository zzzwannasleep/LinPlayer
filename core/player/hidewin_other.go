//go:build !windows

package player

import "os/exec"

func hideCmdWindow(*exec.Cmd) {}
