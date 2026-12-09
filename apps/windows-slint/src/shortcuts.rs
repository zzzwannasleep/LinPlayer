use std::collections::HashMap;

use serde_json::{Map, Value};

/// 快捷键与鼠标手势命令注册表(严格对齐 UI_PC.md §5.1)。
/// - combo 口径: 全小写, 修饰键固定顺序 `ctrl+alt+shift+meta`
/// - 鼠标手势使用 `mouse:*` 伪 combo, 不可改键, 永远不会与键盘事件冲突。
#[derive(Clone, Debug)]
pub struct ShortcutDef {
    pub id: &'static str,
    pub scope: &'static str, // "global" | "player" | "mouse"
    pub scope_label: &'static str,
    pub label: &'static str,
    pub default_combo: &'static str,
    pub editable: bool,
}

pub const SHORTCUT_DEFS: &[ShortcutDef] = &[
    // 全局
    ShortcutDef { id: "global.search", scope: "global", scope_label: "全局", label: "快捷搜索浮层", default_combo: "ctrl+k", editable: true },
    ShortcutDef { id: "global.refresh", scope: "global", scope_label: "全局", label: "刷新当前页", default_combo: "f5", editable: true },
    ShortcutDef { id: "global.back", scope: "global", scope_label: "全局", label: "返回上一层", default_combo: "alt+left", editable: true },
    ShortcutDef { id: "global.theme", scope: "global", scope_label: "全局", label: "切换深色 / 浅色", default_combo: "alt+t", editable: true },
    ShortcutDef { id: "global.hints", scope: "global", scope_label: "全局", label: "按键提示层", default_combo: ";", editable: true },
    ShortcutDef { id: "global.help", scope: "global", scope_label: "全局", label: "快捷键一览", default_combo: "shift+?", editable: true },
    ShortcutDef { id: "nav.1", scope: "global", scope_label: "页面", label: "切换到首页", default_combo: "alt+1", editable: true },
    ShortcutDef { id: "nav.2", scope: "global", scope_label: "页面", label: "切换到媒体库", default_combo: "alt+2", editable: true },
    ShortcutDef { id: "nav.3", scope: "global", scope_label: "页面", label: "切换到探索(收藏/榜单/日历/聚合)", default_combo: "alt+3", editable: true },
    ShortcutDef { id: "nav.4", scope: "global", scope_label: "页面", label: "切换到下载", default_combo: "alt+4", editable: true },
    ShortcutDef { id: "nav.5", scope: "global", scope_label: "页面", label: "切换到插件", default_combo: "alt+5", editable: true },
    ShortcutDef { id: "nav.6", scope: "global", scope_label: "页面", label: "切换到服务器", default_combo: "alt+6", editable: true },
    ShortcutDef { id: "nav.7", scope: "global", scope_label: "页面", label: "切换到设置", default_combo: "alt+7", editable: true },
    // 播放
    ShortcutDef { id: "player.pause", scope: "player", scope_label: "播放", label: "播放 / 暂停", default_combo: "space", editable: true },
    ShortcutDef { id: "player.pause_alt", scope: "player", scope_label: "播放", label: "播放 / 暂停 (备选)", default_combo: "k", editable: true },
    ShortcutDef { id: "player.seek_back", scope: "player", scope_label: "播放", label: "快退 10 秒", default_combo: "left", editable: true },
    ShortcutDef { id: "player.seek_fwd", scope: "player", scope_label: "播放", label: "快进 10 秒", default_combo: "right", editable: true },
    ShortcutDef { id: "player.seek_back_long", scope: "player", scope_label: "播放", label: "快退 60 秒", default_combo: "shift+left", editable: true },
    ShortcutDef { id: "player.seek_fwd_long", scope: "player", scope_label: "播放", label: "快进 60 秒", default_combo: "shift+right", editable: true },
    ShortcutDef { id: "player.vol_up", scope: "player", scope_label: "播放", label: "音量 +5%", default_combo: "up", editable: true },
    ShortcutDef { id: "player.vol_down", scope: "player", scope_label: "播放", label: "音量 -5%", default_combo: "down", editable: true },
    ShortcutDef { id: "player.mute", scope: "player", scope_label: "播放", label: "静音切换", default_combo: "m", editable: true },
    ShortcutDef { id: "player.fullscreen", scope: "player", scope_label: "播放", label: "全屏切换", default_combo: "f", editable: true },
    ShortcutDef { id: "player.prev_ep", scope: "player", scope_label: "播放", label: "上一集", default_combo: "p", editable: true },
    ShortcutDef { id: "player.next_ep", scope: "player", scope_label: "播放", label: "下一集", default_combo: "n", editable: true },
    ShortcutDef { id: "player.skip_segment", scope: "player", scope_label: "播放", label: "跳过片头 / 片尾", default_combo: "enter", editable: true },
    ShortcutDef { id: "player.speed_down", scope: "player", scope_label: "播放", label: "倍速 -0.25x", default_combo: "[", editable: true },
    ShortcutDef { id: "player.speed_up", scope: "player", scope_label: "播放", label: "倍速 +0.25x", default_combo: "]", editable: true },
    ShortcutDef { id: "player.speed_reset", scope: "player", scope_label: "播放", label: "倍速归 1.0x", default_combo: "backspace", editable: true },
    ShortcutDef { id: "player.screenshot", scope: "player", scope_label: "播放", label: "画面截图", default_combo: "s", editable: true },
    ShortcutDef { id: "player.copy_time", scope: "player", scope_label: "播放", label: "复制当前时间", default_combo: "ctrl+shift+c", editable: true },
    ShortcutDef { id: "player.danmaku", scope: "player", scope_label: "播放", label: "弹幕开 / 关", default_combo: "d", editable: true },
    // 播放面板
    ShortcutDef { id: "panel.episodes", scope: "player", scope_label: "面板", label: "选集面板", default_combo: "e", editable: true },
    ShortcutDef { id: "panel.audio", scope: "player", scope_label: "面板", label: "音轨面板", default_combo: "a", editable: true },
    ShortcutDef { id: "panel.sub", scope: "player", scope_label: "面板", label: "字幕面板", default_combo: "c", editable: true },
    ShortcutDef { id: "panel.danmaku", scope: "player", scope_label: "面板", label: "弹幕面板", default_combo: "shift+d", editable: true },
    ShortcutDef { id: "panel.quality", scope: "player", scope_label: "面板", label: "画质与补帧面板", default_combo: "u", editable: true },
    ShortcutDef { id: "panel.lines", scope: "player", scope_label: "面板", label: "线路测速面板", default_combo: "l", editable: true },
    ShortcutDef { id: "panel.versions", scope: "player", scope_label: "面板", label: "版本切换面板", default_combo: "v", editable: true },
    ShortcutDef { id: "panel.speed", scope: "player", scope_label: "面板", label: "倍速调节", default_combo: "r", editable: true },
    ShortcutDef { id: "panel.more", scope: "player", scope_label: "面板", label: "更多(片头片尾/信息)", default_combo: "o", editable: true },
    // 固定鼠标手势(不可改键)
    ShortcutDef { id: "mouse.hold_right", scope: "mouse", scope_label: "手势", label: "临时 2.0x 倍速快进(松手还原)", default_combo: "mouse:长按右键", editable: false },
    ShortcutDef { id: "mouse.dblclick", scope: "mouse", scope_label: "手势", label: "全屏切换", default_combo: "mouse:双击画面", editable: false },
    ShortcutDef { id: "mouse.wheel", scope: "mouse", scope_label: "手势", label: "调节音量 ±5%", default_combo: "mouse:滚轮", editable: false },
    ShortcutDef { id: "mouse.middle", scope: "mouse", scope_label: "手势", label: "静音切换", default_combo: "mouse:中键", editable: false },
];

#[derive(Clone, Debug, Default)]
pub struct ShortcutRegistry {
    overrides: HashMap<String, String>,
}

#[derive(Clone, Debug)]
pub struct ShortcutRowDto {
    pub id: String,
    pub scope: String,
    pub label: String,
    pub combo: String,
    pub editable: bool,
    pub conflict: bool,
    pub conflict_with: String,
}

impl ShortcutRegistry {
    pub fn load_overrides(&mut self, map: &Map<String, Value>) {
        self.overrides.clear();
        for (k, v) in map {
            if let Some(s) = v.as_str() {
                let norm = normalize_combo(s);
                if !norm.is_empty() && !norm.starts_with("mouse:") {
                    self.overrides.insert(k.clone(), norm);
                }
            }
        }
    }

    pub fn to_json_map(&self) -> Map<String, Value> {
        let mut m = Map::new();
        for (k, v) in &self.overrides {
            m.insert(k.clone(), Value::String(v.clone()));
        }
        m
    }

    pub fn effective_combo(&self, def: &ShortcutDef) -> String {
        if !def.editable {
            return def.default_combo.to_string();
        }
        self.overrides
            .get(def.id)
            .cloned()
            .unwrap_or_else(|| def.default_combo.to_string())
    }

    pub fn set_binding(&mut self, id: &str, raw_combo: &str) -> Result<Option<String>, String> {
        let Some(def) = SHORTCUT_DEFS.iter().find(|d| d.id == id) else {
            return Err("未知快捷键命令".into());
        };
        if !def.editable {
            return Err("鼠标手势不可修改".into());
        }
        let combo = normalize_combo(raw_combo);
        if combo.is_empty() || combo.starts_with("mouse:") {
            return Err("请输入有效的按键组合，例如 ctrl+k 或 f5".into());
        }
        let conflict = self.find_conflict(def.scope, id, &combo);
        if combo == def.default_combo {
            self.overrides.remove(id);
        } else {
            self.overrides.insert(id.to_string(), combo);
        }
        Ok(conflict)
    }

    pub fn reset_all(&mut self) {
        self.overrides.clear();
    }

    pub fn find_conflict(&self, scope: &str, skip_id: &str, combo: &str) -> Option<String> {
        for d in SHORTCUT_DEFS {
            if d.scope != scope || d.id == skip_id || !d.editable {
                continue;
            }
            if self.effective_combo(d) == combo {
                return Some(d.label.to_string());
            }
        }
        None
    }

    pub fn resolve_command(&self, scope: &str, combo: &str) -> Option<&'static str> {
        let norm = normalize_combo(combo);
        if norm.is_empty() {
            return None;
        }
        for d in SHORTCUT_DEFS {
            if d.scope == scope && d.editable && self.effective_combo(d) == norm {
                return Some(d.id);
            }
        }
        // Shift+? 与 ? 在不同键盘/输入习惯下等价匹配
        let alt_norm = match norm.as_str() {
            "shift+?" => Some("?"),
            "?" => Some("shift+?"),
            _ => None,
        };
        if let Some(alt) = alt_norm {
            for d in SHORTCUT_DEFS {
                if d.scope == scope && d.editable && self.effective_combo(d) == alt {
                    return Some(d.id);
                }
            }
        }
        None
    }

    pub fn rows(&self) -> Vec<ShortcutRowDto> {
        SHORTCUT_DEFS
            .iter()
            .map(|d| {
                let combo = self.effective_combo(d);
                let conflict_with = if d.editable {
                    self.find_conflict(d.scope, d.id, &combo).unwrap_or_default()
                } else {
                    String::new()
                };
                ShortcutRowDto {
                    id: d.id.to_string(),
                    scope: d.scope_label.to_string(),
                    label: d.label.to_string(),
                    combo,
                    editable: d.editable,
                    conflict: !conflict_with.is_empty(),
                    conflict_with,
                }
            })
            .collect()
    }
}

pub fn normalize_combo(raw: &str) -> String {
    let mut ctrl = false;
    let mut alt = false;
    let mut shift = false;
    let mut meta = false;
    let mut key = String::new();
    for part in raw.trim().split('+') {
        let p = part.trim().to_ascii_lowercase();
        if p.is_empty() {
            continue;
        }
        match p.as_str() {
            "ctrl" | "control" => ctrl = true,
            "alt" => alt = true,
            "shift" => shift = true,
            "meta" | "win" | "super" => meta = true,
            " " => key = "space".into(),
            "arrowleft" => key = "left".into(),
            "arrowright" => key = "right".into(),
            "arrowup" => key = "up".into(),
            "arrowdown" => key = "down".into(),
            other => key = other.to_string(),
        }
    }
    if key.is_empty() {
        return String::new();
    }
    let mut parts = Vec::new();
    if ctrl {
        parts.push("ctrl");
    }
    if alt {
        parts.push("alt");
    }
    if shift {
        parts.push("shift");
    }
    if meta {
        parts.push("meta");
    }
    parts.push(key.as_str());
    parts.join("+")
}

/// 把 Slint KeyEvent（text + modifiers）转换为规范 combo（如 "ctrl+k" / "f5" / "shift+left" / "space"）。
/// 兼容 Windows winit 的 Ctrl 控制字符（\x01..\x1A）、Slint 特殊功能键码位以及中文输入法全角标点。
pub fn combo_from_slint_key(
    text: &str,
    ctrl: bool,
    alt: bool,
    shift: bool,
    meta: bool,
) -> Option<String> {
    use slint::platform::Key;
    let ch = text.chars().next()?;

    // 忽略纯修饰键自身触发
    if ch == char::from(Key::Shift)
        || ch == char::from(Key::Control)
        || ch == char::from(Key::Alt)
        || ch == char::from(Key::Meta)
        || ch == char::from(Key::ShiftR)
        || ch == char::from(Key::ControlR)
        || ch == char::from(Key::AltGr)
        || ch == char::from(Key::CapsLock)
    {
        return None;
    }

    let key: String = if ch == char::from(Key::Space) || ch == ' ' || ch == '\u{3000}' {
        "space".into()
    } else if ch == char::from(Key::LeftArrow) {
        "left".into()
    } else if ch == char::from(Key::RightArrow) {
        "right".into()
    } else if ch == char::from(Key::UpArrow) {
        "up".into()
    } else if ch == char::from(Key::DownArrow) {
        "down".into()
    } else if ch == char::from(Key::Backspace) {
        "backspace".into()
    } else if ch == char::from(Key::Escape) {
        "escape".into()
    } else if ch == char::from(Key::Tab) {
        "tab".into()
    } else if ch == char::from(Key::Return) || ch == '\r' || ch == '\n' {
        "enter".into()
    } else if ch == char::from(Key::Delete) {
        "delete".into()
    } else if ch == char::from(Key::Home) {
        "home".into()
    } else if ch == char::from(Key::End) {
        "end".into()
    } else if ch == char::from(Key::PageUp) {
        "pageup".into()
    } else if ch == char::from(Key::PageDown) {
        "pagedown".into()
    } else if ch == char::from(Key::Insert) {
        "insert".into()
    } else if ch == char::from(Key::F1) {
        "f1".into()
    } else if ch == char::from(Key::F2) {
        "f2".into()
    } else if ch == char::from(Key::F3) {
        "f3".into()
    } else if ch == char::from(Key::F4) {
        "f4".into()
    } else if ch == char::from(Key::F5) {
        "f5".into()
    } else if ch == char::from(Key::F6) {
        "f6".into()
    } else if ch == char::from(Key::F7) {
        "f7".into()
    } else if ch == char::from(Key::F8) {
        "f8".into()
    } else if ch == char::from(Key::F9) {
        "f9".into()
    } else if ch == char::from(Key::F10) {
        "f10".into()
    } else if ch == char::from(Key::F11) {
        "f11".into()
    } else if ch == char::from(Key::F12) {
        "f12".into()
    } else if ctrl && (ch as u32) >= 1 && (ch as u32) <= 26 {
        // Windows winit 按下 Ctrl+A..Z 时可能送来 ASCII 控制码 0x01..0x1A
        let letter = ((ch as u8) - 1 + b'a') as char;
        letter.to_string()
    } else {
        // 兼容中文输入法全角标点
        match ch {
            '；' => ";".into(),
            '？' => "?".into(),
            '【' => "[".into(),
            '】' => "]".into(),
            '，' => ",".into(),
            '。' => ".".into(),
            c if !c.is_control() => c.to_ascii_lowercase().to_string(),
            _ => return None,
        }
    };

    let mut parts = Vec::new();
    if ctrl {
        parts.push("ctrl");
    }
    if alt {
        parts.push("alt");
    }
    if shift {
        parts.push("shift");
    }
    if meta {
        parts.push("meta");
    }
    parts.push(key.as_str());
    Some(parts.join("+"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_orders_modifiers() {
        assert_eq!(normalize_combo("Shift+Ctrl+C"), "ctrl+shift+c");
        assert_eq!(normalize_combo("ALT+ArrowLeft"), "alt+left");
    }

    #[test]
    fn detects_same_scope_conflict() {
        let mut reg = ShortcutRegistry::default();
        let conflict = reg.set_binding("global.refresh", "ctrl+k").unwrap();
        assert_eq!(conflict.as_deref(), Some("快捷搜索浮层"));
        let row = reg.rows().into_iter().find(|r| r.id == "global.refresh").unwrap();
        assert!(row.conflict);
        assert_eq!(reg.resolve_command("global", "Ctrl+K"), Some("global.search"));
    }

    #[test]
    fn slint_keys_and_windows_ctrl_bytes_convert() {
        use slint::platform::Key;
        assert_eq!(
            combo_from_slint_key("\u{000b}", true, false, false, false).as_deref(),
            Some("ctrl+k")
        );
        assert_eq!(
            combo_from_slint_key("\u{0003}", true, false, true, false).as_deref(),
            Some("ctrl+shift+c")
        );
        let f5 = char::from(Key::F5).to_string();
        assert_eq!(
            combo_from_slint_key(&f5, false, false, false, false).as_deref(),
            Some("f5")
        );
        let left = char::from(Key::LeftArrow).to_string();
        assert_eq!(
            combo_from_slint_key(&left, false, true, false, false).as_deref(),
            Some("alt+left")
        );
        assert_eq!(
            combo_from_slint_key("；", false, false, false, false).as_deref(),
            Some(";")
        );
        assert_eq!(
            combo_from_slint_key("?", false, false, true, false).as_deref(),
            Some("shift+?")
        );
        let reg = ShortcutRegistry::default();
        assert_eq!(reg.resolve_command("global", "?"), Some("global.help"));
        assert_eq!(reg.resolve_command("global", "shift+?"), Some("global.help"));
    }
}
