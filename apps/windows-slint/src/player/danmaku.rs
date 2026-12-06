use serde_json::Value;

/// 排版后的单条弹幕(字段映射核心层 `player.danmakuLayout`)。
#[derive(Debug, Clone)]
pub struct DanmakuItem {
    pub time: f64,
    pub mode: i32,
    pub lane: i32,
    pub width: f64,
    pub color: u32,
    pub text: String,
}

#[derive(Debug, Clone)]
#[allow(dead_code)]
pub struct DanmakuLayout {
    pub res_x: f64,
    pub res_y: f64,
    pub lane_height: f64,
    pub roll_seconds: f64,
    pub fix_seconds: f64,
    pub font_size: f64,
    pub opacity: f64,
    pub bold: bool,
    pub items: Vec<DanmakuItem>,
}

impl Default for DanmakuLayout {
    fn default() -> Self {
        Self {
            res_x: 1920.0,
            res_y: 1080.0,
            lane_height: 54.0,
            roll_seconds: 8.0,
            fix_seconds: 5.0,
            font_size: 40.0,
            opacity: 1.0,
            bold: false,
            items: Vec::new(),
        }
    }
}

impl DanmakuLayout {
    pub fn from_json(v: &Value) -> Option<Self> {
        let obj = v.as_object()?;
        let num = |k1: &str, k2: &str, def: f64| {
            obj.get(k1)
                .or_else(|| obj.get(k2))
                .and_then(Value::as_f64)
                .unwrap_or(def)
        };

        let mut layout = Self {
            res_x: num("res_x", "resX", 1920.0),
            res_y: num("res_y", "resY", 1080.0),
            lane_height: num("lane_height", "laneHeight", 54.0),
            roll_seconds: num("roll_seconds", "rollSeconds", 8.0),
            fix_seconds: num("fix_seconds", "fixSeconds", 5.0),
            font_size: num("font_size", "fontSize", 40.0),
            opacity: num("opacity", "opacity", 1.0),
            bold: obj.get("bold").and_then(Value::as_bool).unwrap_or(false),
            items: Vec::new(),
        };

        if let Some(arr) = obj.get("items").and_then(Value::as_array) {
            layout.items.reserve(arr.len());
            for item in arr {
                let Some(it) = item.as_object() else {
                    continue;
                };
                // Go core danmakuLayoutReply uses key "u" for text; accept "x" as legacy fallback.
                let text = it
                    .get("u")
                    .or_else(|| it.get("x"))
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                if text.is_empty() {
                    continue;
                }
                layout.items.push(DanmakuItem {
                    time: it.get("t").and_then(Value::as_f64).unwrap_or(0.0),
                    mode: it.get("m").and_then(Value::as_i64).unwrap_or(1) as i32,
                    lane: it.get("l").and_then(Value::as_i64).unwrap_or(0) as i32,
                    width: it.get("w").and_then(Value::as_f64).unwrap_or(120.0),
                    color: it.get("c").and_then(Value::as_u64).unwrap_or(0xFFFFFF) as u32,
                    text,
                });
            }
        }
        Some(layout)
    }

    /// 取出当前时刻 `now` 可见的弹幕及归一化位置(x_px, y_px, item)。
    pub fn active_at(&self, now: f64, viewport_w: f64, viewport_h: f64) -> Vec<(f64, f64, &DanmakuItem)> {
        if self.items.is_empty() || viewport_w <= 0.0 || viewport_h <= 0.0 {
            return Vec::new();
        }
        let max_dur = self.roll_seconds.max(self.fix_seconds);
        let start_t = now - max_dur;
        let idx = self.items.partition_point(|d| d.time < start_t);

        let sx = viewport_w / self.res_x.max(1.0);
        let sy = viewport_h / self.res_y.max(1.0);
        let mut out = Vec::new();
        for item in &self.items[idx..] {
            if item.time > now {
                break;
            }
            let age = now - item.time;
            let lane_px = self.lane_height * sy;
            match item.mode {
                1 => {
                    if age <= self.roll_seconds {
                        let progress = age / self.roll_seconds.max(0.1);
                        let w_px = item.width * sx;
                        let x = viewport_w - progress * (viewport_w + w_px);
                        let y = (item.lane as f64) * lane_px;
                        out.push((x, y, item));
                    }
                }
                5 => {
                    if age <= self.fix_seconds {
                        let w_px = item.width * sx;
                        let x = (viewport_w - w_px) * 0.5;
                        let y = (item.lane as f64) * lane_px;
                        out.push((x, y, item));
                    }
                }
                4 => {
                    if age <= self.fix_seconds {
                        let w_px = item.width * sx;
                        let x = (viewport_w - w_px) * 0.5;
                        let y = (viewport_h - ((item.lane + 1) as f64) * lane_px).max(0.0);
                        out.push((x, y, item));
                    }
                }
                _ => {}
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn parses_go_core_snake_case_danmaku_layout() {
        let payload = json!({
            "res_x": 1920.0,
            "res_y": 1080.0,
            "lane_height": 54.0,
            "roll_seconds": 8.0,
            "fix_seconds": 5.0,
            "font_size": 40.0,
            "opacity": 0.85,
            "bold": true,
            "items": [
                { "t": 10.0, "m": 1, "l": 0, "w": 200.0, "c": 16777215, "u": "前方高能" },
                { "t": 10.5, "m": 4, "l": 0, "w": 180.0, "c": 16711680, "u": "底部字幕" }
            ]
        });
        let layout = DanmakuLayout::from_json(&payload).expect("valid layout");
        assert_eq!(layout.items.len(), 2);
        assert_eq!(layout.items[0].text, "前方高能");
        let active = layout.active_at(11.0, 1920.0, 1080.0);
        assert_eq!(active.len(), 2);
        assert!(active[1].1 > 900.0, "bottom danmaku should render near bottom");
    }
}
