package cloudsync

import (
	"context"
	"encoding/json"
	"errors"

	"linplayer/core/bus"
)

// RegisterCommands 注册全部 sync.webdav* Bus 命令（SPEC §4.7）。
func RegisterCommands() {
	bus.Register("sync.webdavGetConfig", cmdGetConfig)
	bus.Register("sync.webdavSetConfig", cmdSetConfig)
	bus.Register("sync.webdavTest", cmdTest)
	bus.Register("sync.webdavResolveInitial", cmdResolveInitial)
	bus.Register("sync.webdavSyncNow", cmdSyncNow)
	bus.Register("sync.webdavStatus", cmdStatus)
	bus.Register("sync.webdavChangePassphrase", cmdChangePassphrase)
	bus.Register("sync.webdavDisable", cmdDisable)
	bus.Register("sync.webdavDisconnect", cmdDisconnect)
	bus.Register("sync.webdavResetBackoff", cmdResetBackoff)
}

func decodeArgs(args map[string]any, dst any) error {
	if args == nil {
		return nil
	}
	b, err := json.Marshal(args)
	if err != nil {
		return err
	}
	return json.Unmarshal(b, dst)
}

func mapEngineErr(err error) error {
	if err == nil {
		return nil
	}
	switch {
	case IsAuthError(err):
		return bus.NewErr(bus.EAuth, "%v", err)
	case errors.Is(err, ErrInvalidPassphrase), errors.Is(err, ErrTamperedCiphertext):
		return bus.NewErr(bus.EAuth, "%v", err)
	case errors.Is(err, ErrSchemaTooHigh), errors.Is(err, ErrNeedsInitialChoice):
		return bus.NewErr(bus.EUnsupported, "%v", err)
	default:
		return bus.NewErr(bus.ENetwork, "%v", err)
	}
}

func cmdGetConfig(_ context.Context, _ int64, _ map[string]any) (any, error) {
	return Default().GetConfig(), nil
}

func cmdSetConfig(ctx context.Context, _ int64, args map[string]any) (any, error) {
	var p SetConfigParams
	if err := decodeArgs(args, &p); err != nil {
		return nil, bus.NewErr(bus.EInvalid, "参数解析失败: %v", err)
	}
	cfg, summary, err := Default().SetConfig(ctx, p)
	if err != nil {
		return nil, bus.NewErr(bus.EInvalid, "%v", err)
	}
	res := map[string]any{
		"config":               cfg,
		"enabled":              cfg.Enabled,
		"endpoint":             cfg.Endpoint,
		"username":             cfg.Username,
		"has_password":         cfg.HasPassword,
		"has_passphrase":       cfg.HasPassphrase,
		"wifi_only":            cfg.WifiOnly,
		"scopes":               cfg.Scopes,
		"last_sync_at":         cfg.LastSyncAt,
		"last_state":           cfg.LastState,
		"last_error":           cfg.LastError,
		"warning":              cfg.Warning,
		"etag_supported":       cfg.ETagSupported,
		"needs_initial_choice": cfg.NeedsInitialChoice,
	}
	if summary != nil {
		res["remote_summary"] = summary
	}
	return res, nil
}

func cmdTest(ctx context.Context, _ int64, args map[string]any) (any, error) {
	var p struct {
		Endpoint   string  `json:"endpoint"`
		Username   string  `json:"username"`
		Password   *string `json:"password,omitempty"`
		Passphrase *string `json:"passphrase,omitempty"`
	}
	if err := decodeArgs(args, &p); err != nil {
		return nil, bus.NewErr(bus.EInvalid, "参数解析失败: %v", err)
	}
	res, err := Default().TestConnection(ctx, p.Endpoint, p.Username, p.Password, p.Passphrase)
	if err != nil {
		return nil, mapEngineErr(err)
	}
	return res, nil
}

func cmdResolveInitial(ctx context.Context, _ int64, args map[string]any) (any, error) {
	var p struct {
		Mode string `json:"mode"`
	}
	if err := decodeArgs(args, &p); err != nil {
		return nil, bus.NewErr(bus.EInvalid, "参数解析失败: %v", err)
	}
	st, err := Default().ResolveInitial(ctx, p.Mode)
	if err != nil {
		return st, mapEngineErr(err)
	}
	return st, nil
}

func cmdSyncNow(ctx context.Context, _ int64, args map[string]any) (any, error) {
	var p struct {
		ForceFull bool `json:"force_full"`
	}
	_ = decodeArgs(args, &p)
	st, err := Default().SyncNow(ctx, p.ForceFull)
	if err != nil {
		if errors.Is(err, ErrNeedsInitialChoice) {
			return st, nil
		}
		return st, mapEngineErr(err)
	}
	return st, nil
}

func cmdStatus(_ context.Context, _ int64, _ map[string]any) (any, error) {
	return Default().Status(), nil
}

func cmdChangePassphrase(ctx context.Context, _ int64, args map[string]any) (any, error) {
	var p struct {
		OldPassphrase string `json:"old_passphrase"`
		NewPassphrase string `json:"new_passphrase"`
	}
	if err := decodeArgs(args, &p); err != nil {
		return nil, bus.NewErr(bus.EInvalid, "参数解析失败: %v", err)
	}
	if err := Default().ChangePassphrase(ctx, p.OldPassphrase, p.NewPassphrase); err != nil {
		return nil, mapEngineErr(err)
	}
	return map[string]any{"ok": true}, nil
}

func cmdDisable(_ context.Context, _ int64, args map[string]any) (any, error) {
	var p struct {
		WipeLocalState bool `json:"wipe_local_state"`
	}
	_ = decodeArgs(args, &p)
	return Default().Disable(p.WipeLocalState), nil
}

func cmdDisconnect(_ context.Context, _ int64, args map[string]any) (any, error) {
	var p struct {
		WipeLocalState *bool `json:"wipe_local_state"`
	}
	_ = decodeArgs(args, &p)
	wipe := true
	if p.WipeLocalState != nil {
		wipe = *p.WipeLocalState
	}
	return Default().Disable(wipe), nil
}

func cmdResetBackoff(_ context.Context, _ int64, _ map[string]any) (any, error) {
	return Default().ResetBackoff(), nil
}
