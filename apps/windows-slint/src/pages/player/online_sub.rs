use std::collections::{HashMap, HashSet};
use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::Duration;

use linplayer_core::LinPlayerCommands;
use serde_json::{Value, json};
use slint::{Image, ModelRc, Rgba8Pixel, SharedPixelBuffer, SharedString, VecModel};

use crate::pages::{AppCtx, str_field};
use crate::{OnlineSubHitData, PlayerOverlayWindow, win_chrome};

use super::PlayerController;
use super::state::TrackRecord;

// ── 8 档语种筛选索引（与 core/subtitles/match.go 对齐）────────────────────────
// 0=全部 1=双语 2=简中 3=繁中 4=英语 5=日语 6=韩语 7=其他

#[derive(Clone, Debug)]
pub(crate) struct CachedSubHit {
    pub(crate) id: String,
    pub(crate) source: String,
    pub(crate) title: String,
    pub(crate) heading: String,
    pub(crate) summary: String,
    pub(crate) lang_label: String,
    pub(crate) lang_filters: [bool; 8],
    pub(crate) lang_tags: Vec<String>,
    pub(crate) ext: String,
    pub(crate) action: String,
    pub(crate) web_url: String,
    pub(crate) exact_match: bool,
    pub(crate) duration_unknown: bool,
}

#[derive(Clone, Debug)]
pub(crate) struct OwnedOnlineTrack {
    pub(crate) local_path: String,
    pub(crate) title: String,
    pub(crate) sha256: String,
}

#[derive(Clone, Debug)]
pub(crate) enum PendingChallengeAction {
    Search { source: String, query: String },
    Expand { source: String, hit_id: String },
    Download { as_secondary: bool },
}

#[derive(Clone, Debug)]
pub(crate) struct SuggestedSubHit {
    pub(crate) source: String,
    pub(crate) hit_id: String,
}

pub(crate) struct OnlineSubState {
    pub(crate) playback_gen: u64,
    pub(crate) session_id: String,
    pub(crate) active_source: String,
    pub(crate) lang_filter: usize,
    pub(crate) raw_hits: Vec<CachedSubHit>,
    pub(crate) hit_stack: Vec<(String, Vec<CachedSubHit>)>,
    pub(crate) owned_tracks: HashMap<String, OwnedOnlineTrack>,
    pub(crate) pending_challenge: Option<PendingChallengeAction>,
    pub(crate) suggested_hit: Option<SuggestedSubHit>,
    pub(crate) suggest_dispatched_gen: u64,
}

impl Default for OnlineSubState {
    fn default() -> Self {
        Self {
            playback_gen: 0,
            session_id: String::new(),
            active_source: "all".to_string(),
            lang_filter: 0,
            raw_hits: Vec::new(),
            hit_stack: Vec::new(),
            owned_tracks: HashMap::new(),
            pending_challenge: None,
            suggested_hit: None,
            suggest_dispatched_gen: 0,
        }
    }
}

// ── Base64 Data URI -> Slint Image（零新增 crate 依赖）────────────────────────

pub(crate) fn decode_base64_bytes(input: &str) -> Option<Vec<u8>> {
    let cleaned = if let Some(idx) = input.find(";base64,") {
        &input[idx + ";base64,".len()..]
    } else {
        input
    };
    let mut out = Vec::with_capacity(cleaned.len() * 3 / 4);
    let mut buf: u32 = 0;
    let mut bits: u8 = 0;
    for b in cleaned.bytes() {
        let val = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            b'=' | b'\r' | b'\n' | b' ' | b'\t' => continue,
            _ => return None,
        };
        buf = (buf << 6) | (val as u32);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xFF) as u8);
        }
    }
    if out.is_empty() { None } else { Some(out) }
}

pub(crate) fn decode_data_uri_to_rgba(uri: &str) -> Option<(u32, u32, Vec<u8>)> {
    let bytes = decode_base64_bytes(uri)?;
    let img = image::load_from_memory(&bytes).ok()?.to_rgba8();
    let (w, h) = img.dimensions();
    Some((w, h, img.into_raw()))
}

pub(crate) fn rgba_to_slint_image(w: u32, h: u32, rgba: Vec<u8>) -> Image {
    let buf = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(&rgba, w, h);
    Image::from_rgba8(buf)
}

// ── 纯逻辑辅助函数（便于单元测试覆盖）──────────────────────────────────────────

pub(crate) fn source_display_label(source: &str) -> &'static str {
    match source {
        "all" => "聚合",
        "xunlei" => "迅雷",
        "assrt" => "伪射手",
        "opensubtitles" => "OpenSub",
        "subhd" => "SubHD",
        "zimuku" => "字幕库",
        "shooter" => "射手哈希",
        _ => "在线",
    }
}

pub(crate) fn verify_state_label(state: &str, requires_verify: bool) -> &'static str {
    if !requires_verify {
        return "免验证";
    }
    match state {
        "verified" => "已验证",
        "expired" => "已过期",
        "unverified" => "未验证",
        _ => "未验证",
    }
}

pub(crate) fn parse_query_and_aliases(raw: &str) -> (String, Vec<String>) {
    let mut seen = HashSet::new();
    let mut parts = Vec::new();
    for seg in raw.split('|') {
        let trimmed = seg.trim();
        if trimmed.is_empty() {
            continue;
        }
        let key = trimmed.to_lowercase();
        if seen.insert(key) {
            parts.push(trimmed.to_string());
        }
    }
    if parts.is_empty() {
        return (String::new(), Vec::new());
    }
    let query = parts.remove(0);
    (query, parts)
}

pub(crate) fn build_default_search_query(title: &str, aliases: &[String]) -> String {
    let mut seen = HashSet::new();
    let mut parts = Vec::new();
    let push_if = |s: &str, seen: &mut HashSet<String>, parts: &mut Vec<String>| {
        let t = s.trim();
        if t.is_empty() || parts.len() >= 3 {
            return;
        }
        if seen.insert(t.to_lowercase()) {
            parts.push(t.to_string());
        }
    };
    push_if(title, &mut seen, &mut parts);
    for a in aliases {
        push_if(a, &mut seen, &mut parts);
    }
    parts.join(" | ")
}

pub(crate) fn hit_matches_lang_filter(hit: &CachedSubHit, lang_idx: usize) -> bool {
    if lang_idx == 0 || lang_idx >= 8 {
        return true;
    }
    // 优先按语义 lang_tags 匹配（UI 8 档顺序：全部/双语/简中/繁中/英语/日语/韩语/其他）
    let wanted = match lang_idx {
        1 => "bilingual",
        2 => "zh-hans",
        3 => "zh-hant",
        4 => "en",
        5 => "ja",
        6 => "ko",
        7 => "other",
        _ => return true,
    };
    if hit
        .lang_tags
        .iter()
        .any(|t| t.eq_ignore_ascii_case(wanted))
    {
        return true;
    }
    // 兼容仅填充 lang_filters（下标：[0]=全部,[1]=简中,[2]=繁中,[3]=双语,[4]=日语,[5]=英语,[6]=韩语,[7]=其他）
    let go_idx = match lang_idx {
        1 => 3,
        2 => 1,
        3 => 2,
        4 => 5,
        5 => 4,
        6 => 6,
        7 => 7,
        _ => 0,
    };
    hit.lang_filters[go_idx]
}

pub(crate) fn filter_cached_hits(hits: &[CachedSubHit], lang_idx: usize) -> Vec<OnlineSubHitData> {
    hits.iter()
        .filter(|h| hit_matches_lang_filter(h, lang_idx))
        .map(|h| OnlineSubHitData {
            id: SharedString::from(h.id.as_str()),
            source: SharedString::from(h.source.as_str()),
            source_label: SharedString::from(source_display_label(&h.source)),
            title: SharedString::from(h.title.as_str()),
            heading: SharedString::from(h.heading.as_str()),
            summary: SharedString::from(h.summary.as_str()),
            lang_label: SharedString::from(h.lang_label.as_str()),
            action: SharedString::from(h.action.as_str()),
            web_url: SharedString::from(h.web_url.as_str()),
            exact_match: h.exact_match,
            duration_unknown: h.duration_unknown,
            ext: SharedString::from(h.ext.as_str()),
        })
        .collect()
}

pub(crate) fn parse_hits_from_value(arr: Option<&Vec<Value>>) -> Vec<CachedSubHit> {
    let Some(list) = arr else {
        return Vec::new();
    };
    list.iter()
        .map(|v| {
            let mut lang_filters = [false; 8];
            if let Some(lf) = v.get("lang_filters").and_then(Value::as_array) {
                for (i, b) in lf.iter().take(8).enumerate() {
                    lang_filters[i] = b.as_bool().unwrap_or(false);
                }
            }
            let lang_tags = v
                .get("lang_tags")
                .and_then(Value::as_array)
                .map(|a| {
                    a.iter()
                        .filter_map(Value::as_str)
                        .map(String::from)
                        .collect()
                })
                .unwrap_or_default();
            let title = str_field(v, "title");
            let heading = {
                let h = str_field(v, "heading");
                if h.is_empty() { title.clone() } else { h }
            };
            let action = {
                let a = str_field(v, "action");
                if a.is_empty() { "download".to_string() } else { a }
            };
            CachedSubHit {
                id: str_field(v, "id"),
                source: str_field(v, "source"),
                title,
                heading,
                summary: str_field(v, "summary"),
                lang_label: str_field(v, "lang_label"),
                lang_filters,
                lang_tags,
                ext: str_field(v, "ext"),
                action,
                web_url: str_field(v, "web_url"),
                exact_match: v.get("exact_match").and_then(Value::as_bool).unwrap_or(false),
                duration_unknown: v
                    .get("duration_unknown")
                    .and_then(Value::as_bool)
                    .unwrap_or(false),
            }
        })
        .collect()
}

pub(super) fn has_chinese_sub_track(tracks: &[TrackRecord]) -> bool {
    tracks.iter().any(|t| {
        if t.kind != "sub" {
            return false;
        }
        let lang = t.lang.to_lowercase();
        let title = t.title.to_lowercase();
        let hay = format!("{lang} {title}");
        [
            "zh", "chi", "chs", "cht", "zho", "cmn", "sc", "tc", "简", "繁", "中", "双语",
            "chinese", "mandarin",
        ]
        .iter()
        .any(|kw| hay.contains(kw))
    })
}

pub(crate) fn normalize_win_path(p: &str) -> String {
    let trimmed = p.trim();
    let stripped = trimmed
        .strip_prefix(r"\\?\")
        .or_else(|| trimmed.strip_prefix("//?/"))
        .unwrap_or(trimmed);
    stripped.replace('\\', "/").to_lowercase()
}

/// 在 mpv `track-list` JSON 中按 `external-filename` 精确匹配字幕轨 ID（防切换主字幕误登记其他轨）。
pub(crate) fn find_sub_track_id_in_track_list(
    track_list_json: &str,
    target_path: &str,
) -> Option<String> {
    let target_norm = normalize_win_path(target_path);
    if target_norm.is_empty() {
        return None;
    }
    let val: Value = serde_json::from_str(track_list_json).ok()?;
    let arr = val.as_array()?;
    let mut matched_id: Option<String> = None;
    for t in arr {
        if t.get("type").and_then(Value::as_str) != Some("sub") {
            continue;
        }
        let ext_file = t
            .get("external-filename")
            .and_then(Value::as_str)
            .unwrap_or("");
        if ext_file.is_empty() {
            continue;
        }
        if normalize_win_path(ext_file) == target_norm {
            if let Some(id) = t.get("id").and_then(Value::as_i64) {
                matched_id = Some(id.to_string());
            } else if let Some(id_s) = t.get("id").and_then(Value::as_str) {
                matched_id = Some(id_s.to_string());
            }
        }
    }
    matched_id
}

fn find_mpv_sub_track_id_by_path(ctx: &AppCtx, local_path: &str) -> Option<String> {
    for attempt in 0..6 {
        if let Ok(v) = ctx.core.player_mpv_get(json!({ "name": "track-list" })) {
            if let Some(raw) = v.get("value").and_then(Value::as_str) {
                if let Some(id) = find_sub_track_id_in_track_list(raw, local_path) {
                    return Some(id);
                }
            }
        }
        if attempt < 5 {
            std::thread::sleep(Duration::from_millis(50));
        }
    }
    None
}

// ── PlayerController 在线字幕集成实现 ──────────────────────────────────────────

impl PlayerController {
    pub(super) fn wire_online_sub_callbacks(
        self: &Arc<Self>,
        ctx: &AppCtx,
        overlay: &PlayerOverlayWindow,
    ) {
        let ctrl = self;

        // 移除已挂载的在线字幕
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_remove_online_sub(move |tid| {
                let track_id = tid.to_string();
                let c = ctx.clone();
                let ctrl_bg = Arc::clone(&ctrl_c);
                std::thread::spawn(move || {
                    ctrl_bg.remove_online_subtitle(&c, &track_id);
                });
            });
        }

        // 切换搜索来源
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_online_sub_select_source(move |src| {
                let source = src.to_string();
                let is_local = ctrl_c
                    .active_item
                    .read()
                    .map(|a| a.is_local_file)
                    .unwrap_or(false);
                if source == "shooter" && !is_local {
                    ctx.toast("射手哈希仅在播放本地视频文件时可用", true);
                    return;
                }
                {
                    let mut st = ctrl_c.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                    st.active_source = source.clone();
                }
                let query = if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_online_sub_source(source.clone().into());
                    ov.get_online_sub_query().to_string()
                } else {
                    String::new()
                };
                if !query.trim().is_empty() || source == "shooter" {
                    ctrl_c.run_online_sub_search(&ctx, source, query);
                }
            });
        }

        // 触发在线字幕搜索
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_online_sub_search(move |src, q| {
                let source = src.to_string();
                let query = q.to_string();
                ctrl_c.run_online_sub_search(&ctx, source, query);
            });
        }

        // 本地语种筛选（不重新联网）
        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_online_sub_select_lang(move |idx| {
                let lang_idx = (idx.clamp(0, 7)) as usize;
                let filtered = {
                    let mut st = ctrl_c.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                    st.lang_filter = lang_idx;
                    filter_cached_hits(&st.raw_hits, lang_idx)
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_online_sub_lang_filter(idx.clamp(0, 7));
                    ov.set_online_sub_hits(ModelRc::from(Rc::new(VecModel::from(filtered))));
                }
            });
        }

        // 下载并挂载为主字幕 / 副字幕
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_online_sub_load(move |src, hid, as_secondary| {
                ctrl_c.run_online_sub_download(&ctx, src.to_string(), hid.to_string(), as_secondary);
            });
        }

        // 展开子列表（影片页 / Assrt filelist / 多文件压缩包）
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_online_sub_expand(move |src, hid| {
                ctrl_c.run_online_sub_expand(&ctx, src.to_string(), hid.to_string());
            });
        }

        // 返回上一级结果列表
        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_online_sub_go_back(move || {
                let (filtered, can_back, back_label) = {
                    let mut st = ctrl_c.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                    if let Some((_, prev_hits)) = st.hit_stack.pop() {
                        st.raw_hits = prev_hits;
                    }
                    let filtered = filter_cached_hits(&st.raw_hits, st.lang_filter);
                    let can_back = !st.hit_stack.is_empty();
                    let back_label = st
                        .hit_stack
                        .last()
                        .map(|(lbl, _)| lbl.clone())
                        .unwrap_or_else(|| "返回上级".to_string());
                    (filtered, can_back, back_label)
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_online_sub_hits(ModelRc::from(Rc::new(VecModel::from(filtered))));
                    ov.set_online_sub_can_go_back(can_back);
                    ov.set_online_sub_back_label(back_label.into());
                }
            });
        }

        // 网页兜底打开
        {
            overlay.on_online_sub_open_web(move |url| {
                let u = url.trim().to_string();
                if !u.is_empty() {
                    win_chrome::open_external(&u);
                }
            });
        }

        // 统一验证弹窗：提交验证码
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_sub_challenge_submit(move |cid, code| {
                ctrl_c.submit_player_challenge(&ctx, cid.to_string(), code.to_string());
            });
        }

        // 统一验证弹窗：换一张验证码
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_sub_challenge_refresh(move |src| {
                ctrl_c.refresh_player_challenge(&ctx, src.to_string());
            });
        }

        // 统一验证弹窗：浏览器打开兜底
        {
            overlay.on_sub_challenge_open_fallback(move |url| {
                let u = url.trim().to_string();
                if !u.is_empty() {
                    win_chrome::open_external(&u);
                }
            });
        }

        // 统一验证弹窗：关闭
        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_sub_challenge_close(move || {
                ctrl_c.close_player_challenge_dialog();
            });
        }

        // 无中文字幕自动提示浮条：点击加载 / 忽略
        {
            let ctx = ctx.clone();
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_accept_sub_suggest(move || {
                let hit = {
                    let mut st = ctrl_c.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                    st.suggested_hit.take()
                };
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_sub_suggest_text("".into());
                }
                if let Some(h) = hit {
                    ctrl_c.run_online_sub_download(&ctx, h.source, h.hit_id, false);
                }
            });
        }
        {
            let ctrl_c = Arc::clone(&ctrl);
            overlay.on_dismiss_sub_suggest(move || {
                {
                    let mut st = ctrl_c.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                    st.suggested_hit = None;
                }
                if let Some(ov) = ctrl_c.overlay.upgrade() {
                    ov.set_sub_suggest_text("".into());
                }
            });
        }
    }

    /// 每次新起播或停播时递增 `playback_gen`、清理旧会话临时字幕目录并复位 UI 状态。
    pub(super) fn reset_online_sub_session(&self, ctx: &AppCtx, is_local_file: bool) -> u64 {
        let next_gen = self.playback_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let next_session = format!("win_{}_{}", std::process::id(), next_gen);
        let old_session = {
            let mut st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            let prev = std::mem::replace(&mut st.session_id, next_session);
            st.playback_gen = next_gen;
            st.lang_filter = 0;
            st.raw_hits.clear();
            st.hit_stack.clear();
            st.owned_tracks.clear();
            st.pending_challenge = None;
            st.suggested_hit = None;
            if !is_local_file && st.active_source == "shooter" {
                st.active_source = "all".to_string();
            }
            prev
        };
        if !old_session.is_empty() {
            let c = ctx.clone();
            std::thread::spawn(move || {
                let _ = c.core.subtitles_cleanup(json!({ "session_id": old_session }));
            });
        }
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_online_sub_is_local(is_local_file);
                if !is_local_file && ov.get_online_sub_source() == "shooter" {
                    ov.set_online_sub_source("all".into());
                }
                ov.set_online_sub_lang_filter(0);
                ov.set_online_sub_searching(false);
                ov.set_online_sub_busy_dl(false);
                ov.set_online_sub_status("".into());
                ov.set_online_sub_can_go_back(false);
                ov.set_online_sub_hits(ModelRc::from(Rc::new(VecModel::<OnlineSubHitData>::default())));
                ov.set_sub_suggest_text("".into());
                ov.set_sub_challenge_open(false);
                ov.set_sub_challenge_busy(false);
                ov.set_sub_challenge_error("".into());
                ov.set_sub_challenge_code("".into());
                ov.set_active_secondary_sub("no".into());
            }
        });
        next_gen
    }

    pub(super) fn prefill_online_sub_query(&self, query: String, is_local_file: bool) {
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_online_sub_is_local(is_local_file);
                if !query.is_empty() {
                    ov.set_online_sub_query(query.into());
                }
            }
        });
    }

    pub(super) fn is_online_owned_track(&self, track_id: &str) -> bool {
        self.online_sub
            .lock()
            .map(|st| st.owned_tracks.contains_key(track_id))
            .unwrap_or(false)
    }

    fn build_search_context_payload(&self, source: &str, raw_query: &str, session_id: &str) -> Value {
        let (query, mut aliases) = parse_query_and_aliases(raw_query);
        let act = self
            .active_item
            .read()
            .map(|a| a.clone())
            .unwrap_or_default();
        let duration_ms = {
            let ck = self.clock.lock().unwrap_or_else(|e| e.into_inner());
            (ck.duration.max(0.0) * 1000.0).round() as i64
        };
        if aliases.is_empty() {
            aliases = act.aliases.clone();
        }
        let eff_query = if query.is_empty() {
            act.title.clone()
        } else {
            query
        };
        let mut payload = json!({
            "source": source,
            "query": eff_query,
            "aliases": aliases,
            "file_name": act.file_name,
            "is_movie": act.is_movie,
            "season": act.season,
            "episode": act.episode,
            "duration_ms": duration_ms,
            "session_id": session_id,
        });
        if act.is_local_file && !act.local_path.is_empty() {
            payload["local_path"] = json!(act.local_path);
        }
        if !act.tmdb_id.is_empty() {
            payload["tmdb_id"] = json!(act.tmdb_id);
        }
        if !act.imdb_id.is_empty() {
            payload["imdb_id"] = json!(act.imdb_id);
        }
        payload
    }

    fn run_online_sub_search(self: &Arc<Self>, ctx: &AppCtx, source: String, raw_query: String) {
        let (expected_gen, session_id) = {
            let mut st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            st.active_source = source.clone();
            st.hit_stack.clear();
            (self.playback_gen.load(Ordering::Acquire), st.session_id.clone())
        };
        let ov_weak = self.overlay.clone();
        let src_ui = source.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_online_sub_source(src_ui.into());
                ov.set_online_sub_searching(true);
                ov.set_online_sub_can_go_back(false);
                ov.set_online_sub_status("正在搜索在线字幕...".into());
            }
        });

        let payload = self.build_search_context_payload(&source, &raw_query, &session_id);
        let c = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        std::thread::spawn(move || {
            let res = c.core.subtitles_search(payload);
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                return;
            }
            match res {
                Ok(v) => {
                    if let Some(ch) = v.get("challenge").filter(|x| !x.is_null()) {
                        ctrl_bg.present_challenge_to_overlay(
                            ch,
                            PendingChallengeAction::Search {
                                source: source.clone(),
                                query: raw_query.clone(),
                            },
                        );
                    }
                    let hits = parse_hits_from_value(v.get("hits").and_then(Value::as_array));
                    let msg = str_field(&v, "message");
                    let filtered = {
                        let mut st = ctrl_bg.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                        st.raw_hits = hits;
                        filter_cached_hits(&st.raw_hits, st.lang_filter)
                    };
                    let status = if !msg.is_empty() {
                        msg
                    } else if filtered.is_empty() {
                        "未找到匹配的在线字幕，可尝试精简或用 | 添加英文/原名别名".to_string()
                    } else {
                        String::new()
                    };
                    let ov_w = ctrl_bg.overlay.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ov) = ov_w.upgrade() {
                            ov.set_online_sub_searching(false);
                            ov.set_online_sub_status(status.into());
                            ov.set_online_sub_hits(ModelRc::from(Rc::new(VecModel::from(filtered))));
                        }
                    });
                }
                Err(e) => {
                    let advice = e.advice();
                    let ov_w = ctrl_bg.overlay.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ov) = ov_w.upgrade() {
                            ov.set_online_sub_searching(false);
                            ov.set_online_sub_status(advice.into());
                        }
                    });
                }
            }
        });
    }

    fn run_online_sub_expand(self: &Arc<Self>, ctx: &AppCtx, source: String, hit_id: String) {
        let (expected_gen, session_id) = {
            let st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            (self.playback_gen.load(Ordering::Acquire), st.session_id.clone())
        };
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_online_sub_searching(true);
                ov.set_online_sub_status("正在展开字幕列表...".into());
            }
        });
        let c = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        std::thread::spawn(move || {
            let res = c.core.subtitles_expand(json!({
                "source": source,
                "hit_id": hit_id,
                "session_id": session_id,
            }));
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                return;
            }
            match res {
                Ok(v) => {
                    if let Some(ch) = v.get("challenge").filter(|x| !x.is_null()) {
                        ctrl_bg.present_challenge_to_overlay(
                            ch,
                            PendingChallengeAction::Expand {
                                source: source.clone(),
                                hit_id: hit_id.clone(),
                            },
                        );
                    }
                    let hits = parse_hits_from_value(v.get("hits").and_then(Value::as_array));
                    let msg = str_field(&v, "message");
                    let (filtered, can_back) = {
                        let mut st = ctrl_bg.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                        if !hits.is_empty() {
                            let prev = std::mem::take(&mut st.raw_hits);
                            st.hit_stack.push(("返回上级".to_string(), prev));
                            st.raw_hits = hits;
                        }
                        let f = filter_cached_hits(&st.raw_hits, st.lang_filter);
                        (f, !st.hit_stack.is_empty())
                    };
                    let ov_w = ctrl_bg.overlay.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ov) = ov_w.upgrade() {
                            ov.set_online_sub_searching(false);
                            ov.set_online_sub_status(msg.into());
                            ov.set_online_sub_can_go_back(can_back);
                            ov.set_online_sub_back_label("返回上级".into());
                            ov.set_online_sub_hits(ModelRc::from(Rc::new(VecModel::from(filtered))));
                        }
                    });
                }
                Err(e) => {
                    let advice = e.advice();
                    let ov_w = ctrl_bg.overlay.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ov) = ov_w.upgrade() {
                            ov.set_online_sub_searching(false);
                            ov.set_online_sub_status(advice.into());
                        }
                    });
                }
            }
        });
    }

    fn run_online_sub_download(
        self: &Arc<Self>,
        ctx: &AppCtx,
        source: String,
        hit_id: String,
        as_secondary: bool,
    ) {
        let (expected_gen, session_id) = {
            let st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            (self.playback_gen.load(Ordering::Acquire), st.session_id.clone())
        };
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_online_sub_busy_dl(true);
                ov.set_online_sub_status("正在下载并校验字幕...".into());
            }
        });

        let c = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        // 注意：下载阶段绝对不持 mpv_sub_lock，避免网络 RTT 阻塞轨道切换或换集。
        std::thread::spawn(move || {
            let res = c.core.subtitles_download(json!({
                "source": source,
                "hit_id": hit_id,
                "session_id": session_id,
            }));
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                return;
            }
            let set_idle = |ov_w: &slint::Weak<PlayerOverlayWindow>, status: String| {
                let w = ov_w.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(ov) = w.upgrade() {
                        ov.set_online_sub_busy_dl(false);
                        ov.set_online_sub_status(status.into());
                    }
                });
            };
            match res {
                Ok(v) => {
                    let status = str_field(&v, "status");
                    let msg = str_field(&v, "message");
                    if status == "challenge" {
                        if let Some(ch) = v.get("challenge").filter(|x| !x.is_null()) {
                            ctrl_bg.present_challenge_to_overlay(
                                ch,
                                PendingChallengeAction::Download { as_secondary },
                            );
                        }
                        set_idle(&ctrl_bg.overlay, msg);
                        return;
                    }
                    // 若压缩包内含多条字幕可供选择且未直接落盘
                    let archive_files =
                        parse_hits_from_value(v.get("archive_files").and_then(Value::as_array));
                    let local_path = str_field(&v, "local_path");
                    if local_path.is_empty() && !archive_files.is_empty() {
                        let (filtered, can_back) = {
                            let mut st = ctrl_bg.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                            let prev = std::mem::take(&mut st.raw_hits);
                            st.hit_stack.push(("返回搜索结果".to_string(), prev));
                            st.raw_hits = archive_files;
                            let f = filter_cached_hits(&st.raw_hits, st.lang_filter);
                            (f, true)
                        };
                        let ov_w = ctrl_bg.overlay.clone();
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ov) = ov_w.upgrade() {
                                ov.set_online_sub_busy_dl(false);
                                ov.set_online_sub_can_go_back(can_back);
                                ov.set_online_sub_back_label("返回搜索结果".into());
                                ov.set_online_sub_status("压缩包内含多条字幕，请选择要加载的条目".into());
                                ov.set_online_sub_hits(ModelRc::from(Rc::new(VecModel::from(filtered))));
                            }
                        });
                        return;
                    }
                    if local_path.is_empty() {
                        set_idle(
                            &ctrl_bg.overlay,
                            if msg.is_empty() {
                                "下载失败，未获取到有效字幕文件".to_string()
                            } else {
                                msg
                            },
                        );
                        return;
                    }
                    let title = {
                        let t = str_field(&v, "title");
                        if t.is_empty() { "在线字幕".to_string() } else { t }
                    };
                    let sha256 = str_field(&v, "sha256");
                    ctrl_bg.mount_online_subtitle_file(
                        &c,
                        expected_gen,
                        &local_path,
                        &title,
                        &sha256,
                        as_secondary,
                    );
                    set_idle(&ctrl_bg.overlay, String::new());
                }
                Err(e) => {
                    let advice = e.advice();
                    c.toast(&advice, true);
                    set_idle(&ctrl_bg.overlay, advice);
                }
            }
        });
    }

    /// 持 `mpv_sub_lock` 串行挂载在线字幕，二次校验 `playback_gen`，并按 `external-filename` 精确绑定 `track_id`。
    pub(super) fn mount_online_subtitle_file(
        &self,
        ctx: &AppCtx,
        expected_gen: u64,
        local_path: &str,
        title: &str,
        sha256: &str,
        as_secondary: bool,
    ) {
        let _guard = self.mpv_sub_lock.lock().unwrap_or_else(|e| e.into_inner());
        if self.playback_gen.load(Ordering::Acquire) != expected_gen {
            return;
        }
        // 检查当前会话是否已挂载相同文件或相同 SHA256，避免重复挂轨
        let existing_track_id = {
            let st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            let target_norm = normalize_win_path(local_path);
            st.owned_tracks
                .iter()
                .find(|(_, info)| {
                    normalize_win_path(&info.local_path) == target_norm
                        || (!sha256.is_empty() && info.sha256 == sha256)
                })
                .map(|(tid, _)| tid.clone())
        };

        let track_id = if let Some(tid) = existing_track_id {
            if as_secondary {
                let _ = ctx.core.player_set_secondary_sub(json!({ "id": tid }));
            } else {
                let _ = ctx
                    .core
                    .player_set_track(json!({ "kind": "sub", "id": tid }));
            }
            tid
        } else {
            let add_res = ctx.core.player_add_subtitle(json!({
                "url": local_path,
                "title": title,
                "select": !as_secondary,
            }));
            if let Err(e) = add_res {
                ctx.toast(format!("挂载在线字幕失败：{}", e.advice()), true);
                return;
            }
            if self.playback_gen.load(Ordering::Acquire) != expected_gen {
                return;
            }
            // 优先通过 track-list 的 external-filename 精确匹配 track_id
            let exact_id = find_mpv_sub_track_id_by_path(ctx, local_path).or_else(|| {
                add_res
                    .ok()
                    .and_then(|v| v.get("id").and_then(Value::as_i64).map(|n| n.to_string()))
                    .filter(|s| !s.is_empty() && s != "0")
            });
            let Some(tid) = exact_id else {
                self.refresh_tracks(ctx);
                ctx.toast(format!("已挂载字幕：{title}"), false);
                return;
            };
            if as_secondary {
                let _ = ctx.core.player_set_secondary_sub(json!({ "id": tid }));
            }
            {
                let mut st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                if st.playback_gen == expected_gen {
                    st.owned_tracks.insert(
                        tid.clone(),
                        OwnedOnlineTrack {
                            local_path: local_path.to_string(),
                            title: title.to_string(),
                            sha256: sha256.to_string(),
                        },
                    );
                }
            }
            tid
        };

        if as_secondary {
            let ov_weak = self.overlay.clone();
            let tid_ui = track_id.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_active_secondary_sub(tid_ui.into());
                }
            });
            ctx.toast(format!("已挂载副字幕：{title}"), false);
        } else {
            ctx.toast(format!("已挂载主字幕：{title}"), false);
        }
        self.refresh_tracks(ctx);
    }

    /// 持 `mpv_sub_lock` 移除本次在线加载的字幕轨并清理临时文件。
    pub(super) fn remove_online_subtitle(&self, ctx: &AppCtx, track_id: &str) {
        let expected_gen = self.playback_gen.load(Ordering::Acquire);
        let _guard = self.mpv_sub_lock.lock().unwrap_or_else(|e| e.into_inner());
        if self.playback_gen.load(Ordering::Acquire) != expected_gen {
            return;
        }
        let (removed, session_empty, session_id) = {
            let mut st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            let rec = st.owned_tracks.remove(track_id);
            (rec, st.owned_tracks.is_empty(), st.session_id.clone())
        };
        let Some(info) = removed else {
            return;
        };

        // 若该轨道正作为副字幕，先关闭副字幕
        let ov_weak = self.overlay.clone();
        let tid_check = track_id.to_string();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                if ov.get_active_secondary_sub().as_str() == tid_check {
                    ov.set_active_secondary_sub("no".into());
                }
            }
        });
        let _ = ctx
            .core
            .player_mpv_command(json!({ "args": ["sub-remove", track_id] }));
        if !info.local_path.is_empty() {
            let _ = std::fs::remove_file(&info.local_path);
        }
        if session_empty && !session_id.is_empty() {
            let _ = ctx
                .core
                .subtitles_cleanup(json!({ "session_id": session_id }));
        }
        self.refresh_tracks(ctx);
        ctx.toast(format!("已移除在线字幕：{}", info.title), false);
    }

    fn present_challenge_to_overlay(&self, challenge: &Value, pending: PendingChallengeAction) {
        {
            let mut st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            st.pending_challenge = Some(pending);
        }
        let cid = str_field(challenge, "challenge_id");
        let source = str_field(challenge, "source");
        let kind = str_field(challenge, "kind");
        let title = str_field(challenge, "title");
        let hint = str_field(challenge, "hint");
        let placeholder = str_field(challenge, "input_placeholder");
        let fallback_url = str_field(challenge, "fallback_url");
        let can_refresh = challenge
            .get("can_refresh")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let img_uri = str_field(challenge, "image_data_uri");
        let rgba = if img_uri.is_empty() {
            None
        } else {
            decode_data_uri_to_rgba(&img_uri)
        };
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_sub_challenge_id(cid.into());
                ov.set_sub_challenge_source(source.into());
                ov.set_sub_challenge_kind(kind.into());
                ov.set_sub_challenge_title(title.into());
                ov.set_sub_challenge_hint(hint.into());
                ov.set_sub_challenge_placeholder(placeholder.into());
                ov.set_sub_challenge_fallback_url(fallback_url.into());
                ov.set_sub_challenge_can_refresh(can_refresh);
                ov.set_sub_challenge_busy(false);
                ov.set_sub_challenge_error("".into());
                ov.set_sub_challenge_code("".into());
                if let Some((w, h, px)) = rgba {
                    ov.set_sub_challenge_image(rgba_to_slint_image(w, h, px));
                    ov.set_sub_challenge_has_image(true);
                } else {
                    ov.set_sub_challenge_has_image(false);
                }
                ov.set_sub_challenge_open(true);
            }
        });
    }

    fn close_player_challenge_dialog(&self) {
        {
            let mut st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            st.pending_challenge = None;
        }
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_sub_challenge_open(false);
                ov.set_sub_challenge_busy(false);
                ov.set_sub_challenge_error("".into());
                ov.set_sub_challenge_code("".into());
            }
        });
    }

    fn refresh_player_challenge(self: &Arc<Self>, ctx: &AppCtx, source: String) {
        let expected_gen = self.playback_gen.load(Ordering::Acquire);
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_sub_challenge_busy(true);
                ov.set_sub_challenge_error("".into());
            }
        });
        let c = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        std::thread::spawn(move || {
            let res = c.core.subtitles_begin_verify(json!({
                "source": source,
                "refresh": true,
            }));
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                return;
            }
            match res {
                Ok(v) => {
                    if let Some(ch) = v.get("challenge").filter(|x| !x.is_null()) {
                        let pending = ctrl_bg
                            .online_sub
                            .lock()
                            .ok()
                            .and_then(|st| st.pending_challenge.clone())
                            .unwrap_or(PendingChallengeAction::Download { as_secondary: false });
                        ctrl_bg.present_challenge_to_overlay(ch, pending);
                    } else {
                        let msg = str_field(&v, "message");
                        let ov_w = ctrl_bg.overlay.clone();
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ov) = ov_w.upgrade() {
                                ov.set_sub_challenge_busy(false);
                                ov.set_sub_challenge_error(msg.into());
                            }
                        });
                    }
                }
                Err(e) => {
                    let advice = e.advice();
                    let ov_w = ctrl_bg.overlay.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ov) = ov_w.upgrade() {
                            ov.set_sub_challenge_busy(false);
                            ov.set_sub_challenge_error(advice.into());
                        }
                    });
                }
            }
        });
    }

    fn submit_player_challenge(
        self: &Arc<Self>,
        ctx: &AppCtx,
        challenge_id: String,
        code: String,
    ) {
        let expected_gen = self.playback_gen.load(Ordering::Acquire);
        let ov_weak = self.overlay.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ov) = ov_weak.upgrade() {
                ov.set_sub_challenge_busy(true);
                ov.set_sub_challenge_error("".into());
            }
        });

        let c = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        std::thread::spawn(move || {
            let res = c.core.subtitles_verify_challenge(json!({
                "challenge_id": challenge_id,
                "code": code.trim(),
            }));
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                return;
            }
            match res {
                Ok(v) => {
                    let ok = v.get("ok").and_then(Value::as_bool).unwrap_or(false);
                    let retry_ready = v
                        .get("retry_ready")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let msg = str_field(&v, "message");
                    if !ok {
                        if let Some(ch) = v.get("challenge").filter(|x| !x.is_null()) {
                            let pending = ctrl_bg
                                .online_sub
                                .lock()
                                .ok()
                                .and_then(|st| st.pending_challenge.clone())
                                .unwrap_or(PendingChallengeAction::Download { as_secondary: false });
                            ctrl_bg.present_challenge_to_overlay(ch, pending);
                        }
                        let err_text = if msg.is_empty() {
                            "验证失败，请核对验证码后重试".to_string()
                        } else {
                            msg
                        };
                        let ov_w = ctrl_bg.overlay.clone();
                        let _ = slint::invoke_from_event_loop(move || {
                            if let Some(ov) = ov_w.upgrade() {
                                ov.set_sub_challenge_busy(false);
                                ov.set_sub_challenge_error(err_text.into());
                            }
                        });
                        return;
                    }

                    let pending = ctrl_bg
                        .online_sub
                        .lock()
                        .ok()
                        .and_then(|mut st| st.pending_challenge.take());
                    ctrl_bg.close_player_challenge_dialog();

                    let local_path = str_field(&v, "local_path");
                    if !local_path.is_empty() {
                        let as_secondary = matches!(
                            pending,
                            Some(PendingChallengeAction::Download { as_secondary: true })
                        );
                        let title = {
                            let t = str_field(&v, "title");
                            if t.is_empty() { "在线字幕".to_string() } else { t }
                        };
                        let sha256 = str_field(&v, "sha256");
                        ctrl_bg.mount_online_subtitle_file(
                            &c,
                            expected_gen,
                            &local_path,
                            &title,
                            &sha256,
                            as_secondary,
                        );
                        return;
                    }

                    if retry_ready {
                        match pending {
                            Some(PendingChallengeAction::Search { source, query }) => {
                                ctrl_bg.run_online_sub_search(&c, source, query);
                            }
                            Some(PendingChallengeAction::Expand { source, hit_id }) => {
                                ctrl_bg.run_online_sub_expand(&c, source, hit_id);
                            }
                            _ => c.toast("验证成功，请再次点击下载", false),
                        }
                    } else {
                        c.toast("验证成功", false);
                    }
                }
                Err(e) => {
                    let advice = e.advice();
                    let ov_w = ctrl_bg.overlay.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(ov) = ov_w.upgrade() {
                            ov.set_sub_challenge_busy(false);
                            ov.set_sub_challenge_error(advice.into());
                        }
                    });
                }
            }
        });
    }

    /// 当 `auto_suggest_zh` 开启且起播后 `track-list` 无中文字幕轨时，异步调用 `subtitles.suggestZh` 提示加载。
    pub(super) fn maybe_trigger_auto_suggest_zh(
        self: &Arc<Self>,
        ctx: &AppCtx,
        tracks: &[TrackRecord],
    ) {
        if has_chinese_sub_track(tracks) {
            return;
        }
        let expected_gen = self.playback_gen.load(Ordering::Acquire);
        let session_id = {
            let mut st = self.online_sub.lock().unwrap_or_else(|e| e.into_inner());
            if st.suggest_dispatched_gen == expected_gen || expected_gen == 0 {
                return;
            }
            st.suggest_dispatched_gen = expected_gen;
            st.session_id.clone()
        };

        let c = ctx.clone();
        let ctrl_bg = Arc::clone(self);
        std::thread::spawn(move || {
            let Ok(cfg) = c.core.subtitles_get_config(json!({})) else {
                return;
            };
            let enabled = cfg
                .get("auto_suggest_zh")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            if !enabled || ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                return;
            }
            // 等待 Emby 元数据回填片名（最多 ~600ms）
            for _ in 0..6 {
                let has_title = ctrl_bg
                    .active_item
                    .read()
                    .map(|a| !a.title.is_empty() || !a.file_name.is_empty())
                    .unwrap_or(false);
                if has_title {
                    break;
                }
                std::thread::sleep(Duration::from_millis(100));
                if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                    return;
                }
            }
            let act = ctrl_bg
                .active_item
                .read()
                .map(|a| a.clone())
                .unwrap_or_default();
            if act.title.is_empty() && act.file_name.is_empty() && !act.is_local_file {
                return;
            }
            let duration_ms = {
                let ck = ctrl_bg.clock.lock().unwrap_or_else(|e| e.into_inner());
                (ck.duration.max(0.0) * 1000.0).round() as i64
            };
            let mut req = json!({
                "query": act.title,
                "aliases": act.aliases,
                "file_name": act.file_name,
                "is_movie": act.is_movie,
                "season": act.season,
                "episode": act.episode,
                "duration_ms": duration_ms,
                "session_id": session_id,
            });
            if act.is_local_file && !act.local_path.is_empty() {
                req["local_path"] = json!(act.local_path);
            }
            if !act.tmdb_id.is_empty() {
                req["tmdb_id"] = json!(act.tmdb_id);
            }
            if !act.imdb_id.is_empty() {
                req["imdb_id"] = json!(act.imdb_id);
            }
            let Ok(res) = c.core.subtitles_suggest_zh(req) else {
                return;
            };
            if ctrl_bg.playback_gen.load(Ordering::Acquire) != expected_gen {
                return;
            }
            let found = res.get("found").and_then(Value::as_bool).unwrap_or(false);
            if !found {
                return;
            }
            let Some(hit) = res.get("hit").filter(|x| !x.is_null()) else {
                return;
            };
            let hit_id = str_field(hit, "id");
            let source = str_field(hit, "source");
            let title = {
                let h = str_field(hit, "heading");
                if h.is_empty() { str_field(hit, "title") } else { h }
            };
            if hit_id.is_empty() || source.is_empty() {
                return;
            }
            {
                let mut st = ctrl_bg.online_sub.lock().unwrap_or_else(|e| e.into_inner());
                if st.playback_gen != expected_gen {
                    return;
                }
                st.suggested_hit = Some(SuggestedSubHit { source, hit_id });
            }
            let label = format!("找到匹配中文字幕：{title} · 点击加载");
            let ov_weak = ctrl_bg.overlay.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(ov) = ov_weak.upgrade() {
                    ov.set_sub_suggest_text(label.into());
                }
            });
        });
    }
}
