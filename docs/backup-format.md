# 备份文件格式(`.lpbak`)

> 一个文件装走「服务器 + 设置」。PC 端和移动端读写的是**同一份**;
> 第三方播放器只要能读 CommonConfig 容器,就能拿到服务器和凭据。
>
> 实现:`core/config/backup.go`(内容)· `core/config/transfer.go`(容器与加密)
> · 命令 `prefs.backupExport` / `prefs.backupPreview` / `prefs.backupImport`。

---

## 1. 为什么不是自己发明一种格式

容器**原样复用** Richasy/Rodel 的 `CommonConfig` —— 也就是 LinPlayer 扫码搬配置
(`LPSYNC1:` 那条路)一直在用的那一个,一个字节都没改。

自己发明一种的成本不是「多写一个解析器」,是**互通这件事从此没有对手**:
用户换播放器时只能一台一台手输服务器。共用容器换来的是，任何已经实现
CommonConfig 的客户端把 `.lpbak` 当配置文件喂进去就能用，它只需要无视
一个多出来的键。

二维码那条路和这条路的区别只有两点：二维码 **gzip + base64url + `LPSYNC1:` 前缀**
（要塞进码里），且**只装账号**；备份文件是**明文 JSON**（用户会打开看一眼），
且多一个 `linplayer_settings` 段。

## 2. 文件长什么样

```jsonc
{
  "from": "LinPlayer",
  "version": "1.0",
  "export_time": 1757300000,          // Unix 秒
  "configs": [                        // 一个账号一条，AES-256-CBC/PKCS7 后 base64
    "3q2+7wAAAAA...",
    "..."
  ],
  "_key": "TGluUGxheWVyLWNvbW1vbi1jb25maWcta2V5LXYxIQA=",   // base64，32 字节
  "linplayer_settings": { /* 见 §4，非本 App 可整段忽略 */ }
}
```

顶层键**就这六个**。多出来的第七个键会被我们的导入器接受但忽略；
少了 `configs` 且少了 `linplayer_settings` 会被拒（那不是一份备份）。

## 3. 解开一条 `configs`

1. base64 解码。
2. AES-256-**CBC** 解密，**IV = 密钥的前 16 字节**（Richasy 的约定，不是全零也不是随机）。
3. 去 PKCS#7 填充。**每一个填充字节都要校验** —— 只看最后一个的话，
   任意一段乱码有 1/16 的概率被当成合法明文，解出来的是垃圾账号。
4. 得到一段 JSON：

```jsonc
{
  "type": "emby",
  "id": "https://example.invalid",     // 以 server 为身份，导入时按它去重
  "name": "用户名",
  "url": "https://example.invalid",
  "username": "用户名",
  "user_id": "…",
  "access_token": "…",
  "linplayer": {                        // 我们的扩展段，别家可以整段忽略
    "name": "备注名", "remark": null, "icon_url": null, "password": "…",
    "lines": [...], "active_line": 0, "allow_insecure_tls": false,
    "source_kind": "emby",              // 网盘 / 局域网账号靠它和 source 才完整
    "source": { }
  }
}
```

**别家客户端只需要 `url` / `username` / `access_token` 这三项**；
`linplayer` 段缺失时我们这边全部走默认值。

### 密钥这件事要说清楚

`_key` **随文件一起走**。所以这不是加密，是**混淆**：它挡的是「随手打开文件
看见明文密码」，挡不住「照着这份文档解开」。真正的保护只有一条 ——
**别把带账号的备份文件发出去**。导出界面上那句警示就是为这个存在的。

想分享设置又不想给凭据：导出时把「包含服务器地址与账号密码」取消勾选，
`configs` 会是空数组。

## 4. `linplayer_settings`

我们自己的设置。第三方**应当整段忽略**。

```jsonc
{
  "theme": "dark",
  "companion_enabled": true,
  "prefs": { /* core/config/prefs.go 的 Prefs，原样 */ },
  "danmaku_sources": [...],
  "proxy": {...},
  "sync_trakt": {...},       // 仅含账号导出时携带
  "sync_bangumi": {...}      // 仅含账号导出时携带
}
```

### 「仅导出设置」自动剥离的 6 类敏感凭据（S-1）

当 `prefs.backupExport` 传入 `accounts=false` 时，核心层调用 `SanitizeSettingsForShare` 自动剥离以下 6 类凭据，并在返回值 `stripped_secrets` 中准确上报被剥离的类别键名；同时在返回前对导出 JSON 执行二次断言扫描，确保零明文凭据外泄：

| `stripped_secrets` 键名 | 剥离内容 | 保留内容 |
|---|---|---|
| `trakt_token` | 整段移除 `sync_trakt` | — |
| `bangumi_token` | 整段移除 `sync_bangumi` | — |
| `proxy_credentials` | 清空 `proxy.username` / `proxy.password` | `type` / `host` / `port` / `proxy_media` |
| `ai_api_key` | 移除 `prefs.ai_translate.api_key` | 服务商、模型、地址、样式与术语表 |
| `calendar_unlock_order` | 移除 `prefs.calendar_unlock_order` | — |
| `uhd_danmaku_token` | 移除 `uhd-builtin` 或 URL 含 `/api/v1/danmu/<token>`、凭据参数（`token`/`key`/`api_key`/`authorization`）、userinfo 的弹幕源，以及含 `token`/`app_secret` 的源 | 其余公开自定义弹幕源 |

### 里面**故意没有**的两样

| 字段 | 为什么不带 |
|---|---|
| `device_id` | 这台机器的身份。两台机器顶着同一个 id 连同一台 Emby，会话会互相踢掉——而报出来的现象是「一登录另一台就掉线」，谁也想不到是备份带的。 |
| `active` | 账号列表的**下标**。导入是合并不是覆盖，合并之后同一个下标指的不是同一台服务器了。 |

### 还原时会被摘掉的三个键

`prefs` 里的 `ui_font` / `screenshot_dir` / `external_player` 装的是**绝对路径**。
还原时判一下**路径还在不在**：

- 还原到**同一台机器**（备份的主要用途）→ 路径都在，一个都不摘。
- 跨设备 → 摘掉。留着的表现是：设置页上明明写着一个外部播放器路径，点了没反应。

## 5. 导入的规矩

**原位合并，不是覆盖。** 按规范化服务器地址 `CanonicalServer(url)`（去空白、小写、去默认端口 `:80`/`:443`、去尾斜杠）去重：

- 同服已存在：**保持原索引位置**，仅用导入项的非空凭据（`token` / `user_id` / `user_name` / `password`）更新；本地已有的 `name` / `remark` / `icon_url` / `allow_insecure_tls` / `active_line` 默认保留；`lines` 按归一化 URL 并集只增不删；扩展键 `rest`（含 `uhd_mode` / `source_kind` / `source`）按键级合并，旧备份缺键绝不抹掉本地值。
- 新服务器：追加到列表末尾。
- **活跃账号锚定**：合并前后按当前活跃账号的 `CanonicalKey()` 重定位 `active` 下标，杜绝下标漂移；仅当此前 `active == nil` 且合并后列表非空时才指向 `0`。

设置段采用**存在性区分与段级 merge**：

- `theme` 与 `companion_enabled` 使用指针反序列化，备份缺失字段不会覆盖本地值（不会把电视扫码遥控静默关掉）。
- 显式 JSON `null` 会被过滤，不会清空本地已登录的同步账号、代理或弹幕源。
- `prefs` 在本地现有 JSON 对象上逐键 merge，保留导入文件中不存在的新键与本机状态。
- 支持通过 `sections` 对象细粒度勾选导入范围（`accounts`、`prefs`、`danmaku_sources`、`proxy`、`sync_accounts`、`companion`、`theme`）。
- 导入落盘后自动刷新内存态（代理、TLS 自签名白名单、更新缓存）。

解不开的**单条跳过**并上报跳过计数 `skipped_accounts` / `skipped`，不让整次导入失败：文件里可能混着别家客户端写的条目。

`LPSYNC1:` 二维码载荷在解压前校验 base64 长度上限（4MB），解压时套用 `io.LimitReader(zr, 8MB+1)` 防止 gzip bomb；读取本地备份文件限制不超过 16MB。

## 6. 命令

| 命令 | 参数 | 返回 |
|---|---|---|
| `prefs.backupExport` | `accounts?` `settings?`（都默认 true）、`path?`（给了就核心层直接落盘） | `{content?, path?, filename, bytes, accounts?, stripped_secrets?, warning?}` |
| `prefs.backupPreview` | `content?` 或 `path?` | `{from, export_time, accounts, has_accounts, account_names?, skipped_accounts?, has_settings, has_prefs, has_danmaku, has_proxy, has_sync_accounts, has_companion, has_theme, warnings?}` |
| `prefs.backupImport` | `content?` 或 `path?`、`accounts?` `settings?`、`sections?` | `{imported, skipped?, total, settings_restored}` |

`backupPreview` 存在的理由：**还原是不可逆的**。用户选错一个文件，
合并进来的账号只能一台一台删回去，所以写之前先让他看清楚要还原什么。

导入器也认二维码那条路的 `LPSYNC1:` 文本 —— 用户把出码时复制的那段
存成 `.txt` 再来导入是完全会发生的事，而报「不是备份文件」帮不了他。
