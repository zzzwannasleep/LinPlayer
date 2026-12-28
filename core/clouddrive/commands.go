package clouddrive

import (
	"context"
	"errors"
	"strings"
	"sync"

	"linplayer/core/bus"
	"linplayer/core/clouddrive/drivers/aliyun"
	"linplayer/core/clouddrive/drivers/baidu"
	"linplayer/core/clouddrive/drivers/cloud139"
	"linplayer/core/clouddrive/drivers/cloud189"
	"linplayer/core/clouddrive/drivers/openlist"
	"linplayer/core/clouddrive/drivers/overseas"
	"linplayer/core/clouddrive/drivers/pan115"
	"linplayer/core/clouddrive/drivers/pan123"
	"linplayer/core/clouddrive/drivers/pikpak"
	"linplayer/core/clouddrive/drivers/quark"
	"linplayer/core/clouddrive/drivers/thunder"
	"linplayer/core/httpx"
	"linplayer/core/source"
)

var (
	smsMu       sync.Mutex
	smsSessions = map[string]map[string]string{}
)

// RegisterDrivers registers all built-in cloud drive drivers into both the clouddrive
// registry and source.Register. Safe to call multiple times (idempotent).
func RegisterDrivers() {
	Register(openlist.New(PersistExtraUpdates))
	Register(pan115.New(PersistExtraUpdates))
	Register(quark.NewQuark(PersistExtraUpdates))
	Register(quark.NewUC(PersistExtraUpdates))
	Register(aliyun.New(PersistExtraUpdates))
	Register(baidu.New(PersistExtraUpdates))
	Register(pan123.New(PersistExtraUpdates))
	Register(cloud189.New(PersistExtraUpdates))
	Register(cloud139.New(PersistExtraUpdates))
	Register(thunder.New(PersistExtraUpdates))
	Register(pikpak.New(PersistExtraUpdates))
	Register(overseas.NewOneDrive(PersistExtraUpdates))
	Register(overseas.NewGDrive(PersistExtraUpdates))
}

// RegisterCommands registers all cloud drive drivers and all 11 clouddrive.* Bus commands.
func RegisterCommands() {
	RegisterDrivers()

	bus.Register("clouddrive.listDrivers", cmdListDrivers)
	bus.Register("clouddrive.startQR", cmdStartQR)
	bus.Register("clouddrive.pollQR", cmdPollQR)
	bus.Register("clouddrive.cancelQR", cmdCancelQR)
	bus.Register("clouddrive.loginPassword", cmdLoginPassword)
	bus.Register("clouddrive.sendSMS", cmdSendSMS)
	bus.Register("clouddrive.loginSMS", cmdLoginSMS)
	bus.Register("clouddrive.loginCookie", cmdLoginCookie)
	bus.Register("clouddrive.loginToken", cmdLoginToken)
	bus.Register("clouddrive.listSpaces", cmdListSpaces)
	bus.Register("clouddrive.setSpace", cmdSetSpace)
}

func cmdListDrivers(_ context.Context, _ int64, _ map[string]any) (any, error) {
	return map[string]any{
		"drivers": DriverMetas(),
	}, nil
}

func cmdStartQR(ctx context.Context, _ int64, args map[string]any) (any, error) {
	kind := strArg(args, "kind")
	if kind == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 kind")
	}
	qrClient := strArg(args, "qr_client")
	if qrClient == "" {
		qrClient = strArg(args, "login_mode")
	}
	res, err := defaultQRManager.Start(ctx, httpx.Client(), kind, qrClient)
	if err != nil {
		return nil, classifyErr(err)
	}
	return res, nil
}

func cmdPollQR(ctx context.Context, _ int64, args map[string]any) (any, error) {
	sid := strArg(args, "session_id")
	if sid == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 session_id")
	}
	res, err := defaultQRManager.Poll(ctx, httpx.Client(), sid)
	if err != nil {
		return nil, classifyErr(err)
	}
	return res, nil
}

func cmdCancelQR(_ context.Context, _ int64, args map[string]any) (any, error) {
	sid := strArg(args, "session_id")
	if sid == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 session_id")
	}
	defaultQRManager.Cancel(sid)
	return map[string]any{"ok": true}, nil
}

func cmdLoginPassword(ctx context.Context, _ int64, args map[string]any) (any, error) {
	kind := strArg(args, "kind")
	if kind == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 kind")
	}
	d, ok := GetDriver(kind)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "不支持的网盘类型: %s", kind)
	}
	pd, ok := d.(PasswordAuthDriver)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "该网盘不支持账号密码登录: %s", kind)
	}
	res, err := pd.LoginPassword(ctx, httpx.Client(),
		strArg(args, "base_url"),
		strArg(args, "username"),
		strArg(args, "password"),
		strMapArg(args, "extra"))
	if err != nil {
		return nil, classifyErr(err)
	}
	acc, err := SaveLoginAccount(kind, res)
	if err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存账号失败: %v", err)
	}
	return map[string]any{"account": acc}, nil
}

func cmdSendSMS(ctx context.Context, _ int64, args map[string]any) (any, error) {
	kind := strArg(args, "kind")
	phone := strArg(args, "phone")
	if kind == "" || phone == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 kind 或 phone")
	}
	d, ok := GetDriver(kind)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "不支持的网盘类型: %s", kind)
	}
	sd, ok := d.(SMSAuthDriver)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "该网盘不支持短信登录: %s", kind)
	}
	res, err := sd.SendSMS(ctx, httpx.Client(), phone)
	if err != nil {
		return nil, classifyErr(err)
	}
	smsMu.Lock()
	smsSessions[res.SessionID] = res.State
	smsMu.Unlock()
	return map[string]any{
		"session_id":    res.SessionID,
		"cooldown_secs": res.CooldownSecs,
	}, nil
}

func cmdLoginSMS(ctx context.Context, _ int64, args map[string]any) (any, error) {
	kind := strArg(args, "kind")
	sid := strArg(args, "session_id")
	phone := strArg(args, "phone")
	code := strArg(args, "code")
	if kind == "" || phone == "" || code == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少必要参数")
	}
	d, ok := GetDriver(kind)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "不支持的网盘类型: %s", kind)
	}
	sd, ok := d.(SMSAuthDriver)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "该网盘不支持短信登录: %s", kind)
	}
	smsMu.Lock()
	st := smsSessions[sid]
	smsMu.Unlock()

	res, err := sd.LoginSMS(ctx, httpx.Client(), sid, phone, code, st)
	if err != nil {
		return nil, classifyErr(err)
	}
	smsMu.Lock()
	delete(smsSessions, sid)
	smsMu.Unlock()
	acc, err := SaveLoginAccount(kind, res)
	if err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存账号失败: %v", err)
	}
	return map[string]any{"account": acc}, nil
}

func cmdLoginCookie(ctx context.Context, _ int64, args map[string]any) (any, error) {
	kind := strArg(args, "kind")
	cookie := strArg(args, "cookie")
	if kind == "" || strings.TrimSpace(cookie) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 kind 或 cookie")
	}
	d, ok := GetDriver(kind)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "不支持的网盘类型: %s", kind)
	}
	cd, ok := d.(CookieAuthDriver)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "该网盘不支持 Cookie 登录: %s", kind)
	}
	res, err := cd.LoginCookie(ctx, httpx.Client(), cookie, strArg(args, "name"), strMapArg(args, "extra"))
	if err != nil {
		return nil, classifyErr(err)
	}
	acc, err := SaveLoginAccount(kind, res)
	if err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存账号失败: %v", err)
	}
	return map[string]any{"account": acc}, nil
}

func cmdLoginToken(ctx context.Context, _ int64, args map[string]any) (any, error) {
	kind := strArg(args, "kind")
	rt := strArg(args, "refresh_token")
	if kind == "" || strings.TrimSpace(rt) == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 kind 或 refresh_token")
	}
	d, ok := GetDriver(kind)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "不支持的网盘类型: %s", kind)
	}
	td, ok := d.(TokenAuthDriver)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "该网盘不支持 Token 登录: %s", kind)
	}
	authProxyBase := strArg(args, "auth_proxy_base")
	if authProxyBase == "" {
		authProxyBase = strArg(args, "base_url")
	}
	res, err := td.LoginToken(ctx, httpx.Client(), rt, authProxyBase, strArg(args, "name"))
	if err != nil {
		return nil, classifyErr(err)
	}
	acc, err := SaveLoginAccount(kind, res)
	if err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存账号失败: %v", err)
	}
	return map[string]any{"account": acc}, nil
}

func cmdListSpaces(ctx context.Context, _ int64, args map[string]any) (any, error) {
	serverID := strArg(args, "server_id")
	kind, srv, err := LoadAccountServer(serverID)
	if err != nil {
		return nil, err
	}
	d, ok := GetDriver(kind)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "不支持的网盘类型: %s", kind)
	}
	sd, ok := d.(SpaceDriver)
	if !ok {
		return map[string]any{"spaces": []Space{}}, nil
	}
	spaces, err := sd.ListSpaces(ctx, httpx.Client(), srv)
	if err != nil {
		return nil, classifyErr(err)
	}
	if spaces == nil {
		spaces = []Space{}
	}
	return map[string]any{"spaces": spaces}, nil
}

func cmdSetSpace(ctx context.Context, _ int64, args map[string]any) (any, error) {
	serverID := strArg(args, "server_id")
	spaceID := strArg(args, "space_id")
	if spaceID == "" {
		return nil, bus.NewErr(bus.EInvalid, "缺少 space_id")
	}
	kind, srv, err := LoadAccountServer(serverID)
	if err != nil {
		return nil, err
	}
	d, ok := GetDriver(kind)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "不支持的网盘类型: %s", kind)
	}
	sd, ok := d.(SpaceDriver)
	if !ok {
		return nil, bus.NewErr(bus.EUnsupported, "该网盘不支持多空间切换: %s", kind)
	}
	updates, err := sd.SetSpace(ctx, srv, spaceID)
	if err != nil {
		return nil, classifyErr(err)
	}
	if err := PersistExtraUpdates(srv.ID, updates); err != nil {
		return nil, bus.NewErr(bus.EInternal, "保存空间设置失败: %v", err)
	}
	return map[string]any{"ok": true}, nil
}

func classifyErr(err error) error {
	if err == nil {
		return nil
	}
	if be, ok := err.(*bus.Err); ok {
		return be
	}
	if source.IsAuthErr(err) {
		return &bus.Err{Code: bus.EAuth, Msg: err.Error()}
	}
	if source.IsUnsupported(err) {
		return &bus.Err{Code: bus.EUnsupported, Msg: err.Error()}
	}
	if errors.Is(err, ErrCircuitOpen) || errors.Is(err, ErrRateLimited) {
		return &bus.Err{Code: bus.EUpstream, Msg: "请求过于频繁，已触发网盘限流保护，请稍后重试", Detail: err.Error(), Retryable: true}
	}
	return &bus.Err{Code: bus.EUpstream, Msg: err.Error(), Retryable: true}
}

func strArg(a map[string]any, k string) string {
	if a == nil {
		return ""
	}
	if v, ok := a[k].(string); ok {
		return v
	}
	return ""
}

func strMapArg(a map[string]any, k string) map[string]string {
	if a == nil {
		return nil
	}
	raw, ok := a[k].(map[string]any)
	if !ok {
		return nil
	}
	out := make(map[string]string, len(raw))
	for mk, mv := range raw {
		if s, ok := mv.(string); ok {
			out[mk] = s
		}
	}
	return out
}
