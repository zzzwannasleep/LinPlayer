use super::Hit;
use regex::Regex;
use std::{collections::HashSet, sync::LazyLock};
macro_rules! re {
    ($name:ident,$pat:literal) => {
        static $name: LazyLock<Regex> = LazyLock::new(|| Regex::new($pat).unwrap());
    };
}
re!(
    SEASON,
    r"(?i)(?:^|[^a-z])s(?:eason)?[ ._-]*(\d{1,2})(?:[^0-9]|$)|第\s*([零一二三四五六七八九十两\d]+)\s*[季期]|(?:^|[^a-z])([iv]{2,4})(?:[^a-z]|$)|(Ⅱ|Ⅲ|Ⅳ)"
);
re!(
    EXPLICIT,
    r"(?i)(?:s\d{1,2}[ ._-]*|^|[^a-z])e(?:p(?:isode)?)?[ ._-]*(\d{1,3})(?:v\d+)?(?:[^0-9]|$)|第\s*(\d{1,3})\s*[集话話]|(?:^|[^0-9])\d{1,2}x(\d{1,3})(?:[^0-9]|$)"
);
re!(PAIR, r"(?i)(?:^|[ ._\[-])(\d{1,2})x\d{1,3}(?:[^0-9]|$)");
re!(BRACKET, r"(?i)[\[【](\d{1,3})(?:v\d+)?(?:[\]】( ]|$)");
re!(
    LOOSE,
    r"(?i)(?:^|[ _\-.]|成品)(\d{1,3})(?:v\d+)?(?:$|[ _\-.()\[])"
);
re!(
    EXTRA,
    r"(?i)(?:^|[^a-z])(?:nc[ ._-]*(?:op|ed|ver)|oad|ova|sp|pv|cm|op|ed)(?:$|[^a-z])|特典|映像特典"
);
re!(GROUP, r"^\s*(?:\[[^\]]+\]\s*)+");
re!(
    EP_MARK,
    r"(?i)(?:\[\d{1,3}(?:v\d+)?\]|[ ._-]+s\d{1,2}e\d+|[ ._-]+(?:ep)?\d{2,3}(?:v\d+)?[ ._(-])"
);
re!(
    SIMPLIFIED,
    r"(?i)简|簡|[._\[\- ](?:jpsc|sc|chs|zh[-_.]?(?:cn|hans))(?:[^a-z]|$)"
);
re!(
    TRAD,
    r"(?i)繁|[._\[\- ](?:jptc|tc|cht|zh[-_.]?(?:tw|hant))(?:[^a-z]|$)"
);
fn number(s: &str) -> Option<u32> {
    match s.to_lowercase().as_str() {
        "零" => Some(0),
        "一" => Some(1),
        "二" | "两" | "ii" | "Ⅱ" => Some(2),
        "三" | "iii" | "Ⅲ" => Some(3),
        "四" | "iv" | "Ⅳ" => Some(4),
        "五" => Some(5),
        "六" => Some(6),
        "七" => Some(7),
        "八" => Some(8),
        "九" => Some(9),
        "十" => Some(10),
        _ => s.parse().ok(),
    }
}
fn first(re: &Regex, n: &str) -> Option<u32> {
    re.captures(n)?
        .iter()
        .skip(1)
        .flatten()
        .find_map(|m| number(m.as_str()))
}
fn episode(name: &str, titles: Option<&str>) -> Option<u32> {
    first(&EXPLICIT, name)
        .or_else(|| first(&BRACKET, name))
        .or_else(|| {
            let titles = titles?;
            // Skip the longest matching numeric title before interpreting bare numbers as episodes.
            let clean = GROUP.replace(name, "");
            let start = titles
                .split('|')
                .map(str::trim)
                .filter(|t| t.bytes().any(|c| c.is_ascii_digit()))
                .filter_map(|t| {
                    let (prefix, rest) = clean.split_at_checked(t.len())?;
                    (prefix.eq_ignore_ascii_case(t) && !rest.starts_with(char::is_alphanumeric))
                        .then_some(t.len())
                })
                .max()
                .unwrap_or(0);
            first(&LOOSE, &clean[start..])
        })
}
fn key(s: &str) -> String {
    s.to_lowercase()
        .chars()
        .filter(|c| c.is_alphanumeric())
        .collect()
}
pub fn file_title(file: &str) -> String {
    let base = file.rsplit(['\\', '/']).next().unwrap_or("");
    let clean = GROUP.replace(base, "");
    let Some(marker) = EP_MARK.find(&clean) else {
        return String::new();
    };
    let name = clean[..marker.start()]
        .split(['~', '～', '(', '['])
        .next()
        .unwrap_or("")
        .trim()
        .replace(['.', '_'], " ");
    if name.len() > 150 || name.contains(['?', '|', ':', '&', '=']) {
        String::new()
    } else {
        name.trim().to_owned()
    }
}

impl Hit {
    pub fn label(&self) -> String {
        let raw = self.lang.to_lowercase();
        let a = if raw.is_empty() || raw == "其他" {
            self.name.to_lowercase()
        } else {
            format!(" {raw} ")
        };
        let mut parts = Vec::new();
        if SIMPLIFIED.is_match(&a) {
            parts.push("简中")
        }
        if TRAD.is_match(&a) {
            parts.push("繁中")
        }
        if raw == "zh" {
            parts.push("中文")
        }
        if JA.is_match(&a) {
            parts.push("日语")
        }
        if EN.is_match(&a) {
            parts.push("英语")
        }
        if KO.is_match(&a) {
            parts.push("韩语")
        }
        if parts.is_empty() {
            if raw.is_empty() {
                "未标注".into()
            } else {
                raw
            }
        } else {
            parts.join("+")
        }
    }
}

// Order matches the filter buttons on the Windows subtitle panel.
pub(super) fn language_filters(label: &str) -> [bool; 8] {
    let bilingual = label.contains('+');
    [
        true,
        label.contains("简中"),
        label.contains("繁中"),
        bilingual,
        label == "日语",
        label == "英语",
        label == "韩语",
        !bilingual && !matches!(label, "简中" | "繁中" | "日语" | "英语" | "韩语"),
    ]
}
re!(
    JA,
    r"(?i)日语|日文|日語|中日|(?:^|[^a-z])(?:ja|jp|jpn|japanese|jpsc|jptc)(?:$|[^a-z])"
);
re!(
    EN,
    r"(?i)英语|英文|英語|中英|(?:^|[^a-z])(?:en|eng|english)(?:$|[^a-z])"
);
re!(
    KO,
    r"(?i)韩语|韩文|(?:^|[^a-z])(?:ko|kor|korean)(?:$|[^a-z])"
);

re!(
    PREVIEW,
    r"(?i)(?:^|[^a-z])(?:pv|teaser|trailer|preview)(?:[ ._-]*\d+)?(?:$|[^a-z])|预告片?|預告片?|予告編"
);
re!(
    TV_NUMBER,
    r"(?i)(?:\s+-\s+|\[|【)\d{2,3}(?:v\d+)?(?:$|[\]】 ._(])|(?:^|[ ._-])s(?:eason)?[ ._-]*\d{1,2}(?:$|[ ._-])|第[零一二三四五六七八九十两\d]+季"
);
re!(FILM, r"剧场版|劇場版|(?i:\bthe movie\b)");
re!(
    RELEASE,
    r"(?i)[ ._\-\[(]+(?:(?:19|20)\d{2}|(?:720|1080|1440|2160)p|4k|web[ ._-]?(?:dl|rip)|blu[ ._-]?ray|bdrip|remux|x26[45]|hevc)(?:$|[^a-z0-9])"
);

// Strip release tags locally; never send paths, URL parameters or a full release name.
pub fn movie_file_title(file: &str) -> String {
    if file.contains(['?', '|', '=', '#']) || file.contains("://") {
        return String::new();
    }
    let base = file.rsplit(['/', '\\']).next().unwrap_or("");
    let stem = base
        .rsplit_once('.')
        .filter(|(_, ext)| {
            matches!(
                ext.to_ascii_lowercase().as_str(),
                "mkv" | "mp4" | "avi" | "strm" | "m4v" | "mov" | "ts" | "m2ts" | "webm"
            )
        })
        .map_or(base, |(s, _)| s);
    let clean = GROUP.replace(stem, "");
    let end = RELEASE.find(&clean).map_or(clean.len(), |m| m.start());
    if end == clean.len() && clean == base {
        return String::new();
    }
    let title = clean[..end]
        .split('[')
        .next()
        .unwrap_or("")
        .trim()
        .replace(['.', '_'], " ");
    if title.len() > 150 || title.contains([':', '&']) || key(&title).chars().count() < 2 {
        return String::new();
    }
    title.split_whitespace().collect::<Vec<_>>().join(" ")
}

pub fn filter_kind(hits: &mut Vec<Hit>, movie: bool, episode: bool, title: &str) {
    let preview = PREVIEW.is_match(title);
    let film = FILM.is_match(title);
    let numbered = TV_NUMBER.is_match(title) || EXPLICIT.is_match(title);
    hits.retain(|h| {
        if h.web().is_some() {
            return true;
        }
        if !preview && PREVIEW.is_match(&h.name) {
            return false;
        }
        if movie {
            // Don't parse a trailing number or Roman numeral in a movie title as an episode.
            numbered || !(EXPLICIT.is_match(&h.name) || TV_NUMBER.is_match(&h.name))
        } else {
            !episode || film || !FILM.is_match(&h.name)
        }
    });
}

// Prefer a matching runtime. Keep unknown lengths ahead of clearly truncated copies.
pub fn prefer_complete(hits: &mut Vec<Hit>, seconds: f32) {
    let target = (seconds * 1000.) as u64;
    // Last cue times can precede the credits. Only discard gross mismatches on long videos.
    if target >= 600_000 {
        hits.retain(|h| h.millis == 0 || h.millis.abs_diff(target) <= target / 100 * 35);
    }
    hits.sort_by_key(|h| {
        let diff = h.millis.abs_diff(target);
        if target == 0 {
            (0, u64::MAX - h.millis)
        } else if h.millis == 0 {
            (1, u64::from(!h.lang.contains('&')))
        } else if diff <= target / 20 {
            (0, diff)
        } else {
            (2, diff)
        }
    });
    let mut seen = HashSet::new();
    hits.retain(|h| seen.insert((h.name.to_lowercase(), h.label())));
}
pub fn same(name: &str, file: &str) -> bool {
    let stem = file.rsplit_once('.').map_or(file, |p| p.0);
    !stem.is_empty()
        && name
            .to_lowercase()
            .starts_with(&format!("{}.", stem.to_lowercase()))
}
pub fn filter(hits: &mut Vec<Hit>, season: u32, ep: u32, titles: &str, file: &str) {
    let mut keys = Vec::new();
    for t in titles.split('|') {
        let short = t.split(['~', '～', '：', ':', '(']).next().unwrap_or("");
        let k = key(short);
        if k.chars().count() >= 2 {
            keys.push(k);
        }
    }
    let mut seen = HashSet::new();
    let mut ranked = vec![];
    for h in hits.drain(..) {
        let n = h.name.as_str();
        let exact = same(n, file);
        let listed_season = first(&SEASON, n).or_else(|| first(&PAIR, n));
        let listed_ep = episode(n, Some(titles));
        if listed_season.is_some_and(|s| s != season) || listed_ep.is_some_and(|e| e != ep) {
            continue;
        }
        if !exact && EXTRA.is_match(n) {
            continue;
        }
        let norm = key(n);
        let named = keys.iter().any(|k| norm.contains(k));
        if !exact && !named && !keys.is_empty() {
            continue;
        }
        if !seen.insert((norm, h.label())) {
            continue;
        }
        let tier = if exact {
            0
        } else if listed_ep == Some(ep) && listed_season == Some(season) {
            1
        } else if listed_ep == Some(ep) && season == 1 {
            2
        } else {
            3
        };
        let lang = match h.label().as_str() {
            x if x.contains("简中") => 0,
            x if x.contains("繁中") => 1,
            _ => 2,
        };
        ranked.push(((tier == 3, !exact, lang, tier), h));
    }
    ranked.sort_by_key(|r| r.0);
    let known = ranked.iter().any(|r| !r.0.0);
    for (rank, mut h) in ranked {
        if rank.0 && known {
            continue;
        }
        if rank.0 {
            h.name = format!("季集待核对 · {}", h.name)
        }
        hits.push(h);
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    fn check(s: u32, names: &[&str]) -> Vec<String> {
        let mut hits: Vec<_> = names
            .iter()
            .map(|n| Hit {
                name: n.to_string(),
                url: String::new(),
                ext: "ass".into(),
                ..Default::default()
            })
            .collect();
        filter(
            &mut hits,
            s,
            2,
            "示例剧集|Example Series",
            "[Group] Example Series [02].strm",
        );
        hits.into_iter().map(|h| h.name).collect()
    }
    fn rows(names: &[&str]) -> Vec<Hit> {
        names
            .iter()
            .map(|n| Hit {
                name: (*n).into(),
                ..Default::default()
            })
            .collect()
    }

    #[test]
    fn movie_name_and_release_tags() {
        assert_eq!(
            movie_file_title(r"C:\Video\[Group] Example.Movie.42.2025.1080p.BluRay.mkv"),
            "Example Movie 42"
        );
        assert_eq!(movie_file_title("Example 42.strm"), "Example 42");
        assert_eq!(
            movie_file_title("[Group] Example (2025) [HEVC].mp4"),
            "Example"
        );
        assert_eq!(
            movie_file_title("https://example.org/private.mp4?key=xyz"),
            ""
        );
        assert_eq!(movie_file_title("opaque-id"), "");
    }

    #[test]
    fn movie_excludes_previews_and_tv_but_keeps_sequels() {
        let mut hits = rows(&[
            "Example S01E02",
            "Example - 02 [WEB]",
            "Example 第三季",
            "Example 第5集",
            "Example [03].ass",
            "Example 本PV.srt",
            "Example Trailer 2",
            "Example 预告片",
            "Example 42.srt",
            "Example II.ass",
            "Example 剧场版",
        ]);
        filter_kind(&mut hits, true, false, "Example 42");
        assert_eq!(
            hits.iter().map(|h| h.name.as_str()).collect::<Vec<_>>(),
            ["Example 42.srt", "Example II.ass", "Example 剧场版"]
        );
        filter_kind(&mut hits, false, true, "Example");
        assert_eq!(hits.len(), 2);
    }

    #[test]
    fn reject_unrelated_lengths_only_with_reliable_runtime() {
        let mut hits: Vec<_> = [52_000, 1_421_000, 0, 3_100_000, 5_000_000]
            .into_iter()
            .map(|millis| Hit {
                name: format!("{millis}.ass"),
                millis,
                ..Default::default()
            })
            .collect();
        for seconds in [0., 120.] {
            let mut unknown = hits.clone();
            prefer_complete(&mut unknown, seconds);
            assert_eq!(unknown.len(), 5);
        }
        prefer_complete(&mut hits, 3138.);
        assert_eq!(
            hits.iter().map(|h| h.millis).collect::<Vec<_>>(),
            [3_100_000, 0]
        );
    }

    #[test]
    fn strict() {
        let bad = [
            "示例剧集 S02E02",
            "示例剧集 S01E07",
            "示例剧集S2 EP09",
            "示例剧集 第二季 02",
            "Example Series II 02",
            "Example Series - 11v2",
            "Example Series [02(NC Ver.)]",
            "示例剧集成品01.ass",
            "Example Series 2x02",
            "unrelated 02",
            "示例剧集 第12话",
        ];
        assert!(check(1, &bad).is_empty());
        assert_eq!(
            check(2, &["示例剧集 S02E02", "示例剧集 S01E02", "示例剧集 02"]),
            ["示例剧集 S02E02"]
        );
    }
    #[test]
    fn numeric_titles_are_not_episode_numbers() {
        let titles = "示例|86";
        let mut hits = rows(&["86 - 02.ass", "[Group] 86 03.ass", "86 S02E02.ass"]);
        filter(&mut hits, 1, 2, titles, "86 - 02.mkv");
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].name, "86 - 02.ass");
        assert_eq!(hits[0].heading("示例 S01E02", titles), "第 02 集  示例");
        filter(&mut hits, 1, 86, titles, "86 - 02.mkv");
        assert!(hits.is_empty());
        assert_eq!(episode("[Group] 86 03.ass", Some(titles)), Some(3));
        assert_eq!(episode("86 [02].ass", Some(titles)), Some(2));
        assert_eq!(episode("86 S01E04.ass", Some(titles)), Some(4));
        assert_eq!(episode("86.ass", Some(titles)), None);
    }

    #[test]
    fn rank() {
        let r = check(
            1,
            &[
                "示例剧集 第2集",
                "示例剧集 S01E02",
                "[Group] Example Series [02].JPSC.ass",
                "Example Series [02v2]",
                "示例剧集 1080p",
            ],
        );
        assert_eq!(r.len(), 4);
        assert!(r[0].ends_with(".JPSC.ass"));
        assert_eq!(
            file_title("[Group] Example Series ~Example~ [02][HEVC].strm"),
            "Example Series"
        );
    }
}

#[test]
fn runtime_and_filters() {
    let mut hits = vec![467000, 0, 1421000, 2200000]
        .into_iter()
        .map(|millis| Hit {
            name: "Example.ass".into(),
            millis,
            lang: "简体&日语".into(),
            ..Default::default()
        })
        .collect();
    prefer_complete(&mut hits, 1422.);
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].millis, 1421000);
    let (_, filters) = hits[0].summary("", false);
    assert_eq!(
        filters,
        [true, true, false, true, false, false, false, false]
    );
    for (lang, index) in [("ja", 4), ("en", 5), ("ko", 6), ("其他", 7)] {
        let hit = Hit {
            lang: lang.into(),
            ..Default::default()
        };
        let (_, flags) = hit.summary("", false);
        assert!(flags[0] && flags[index]);
        assert_eq!(flags.iter().filter(|&&b| b).count(), 2);
    }
}

impl Hit {
    pub fn heading(&self, query: &str, titles: &str) -> String {
        let (title, _, _) = super::providers::parse(query);
        if self.web().is_some() {
            return format!("网页搜索 · {title}");
        }
        if self.name.starts_with("季集待核对") {
            return format!("待核对 · {title}");
        }
        let season = first(&SEASON, &self.name).or_else(|| first(&PAIR, &self.name));
        let episode = episode(&self.name, (title != query).then_some(titles));
        match (season, episode) {
            (Some(s), Some(e)) => format!("S{s:02}E{e:02}  {title}"),
            (None, Some(e)) => format!("第 {e:02} 集  {title}"),
            (Some(s), None) => format!("第 {s:02} 季  {title}"),
            _ => title.to_owned(),
        }
    }
}
#[test]
fn result_summary() {
    let hit = Hit {
        name: "[Team] Example.S02E04.en.srt".into(),
        ext: "srt".into(),
        millis: 1422000,
        ..Default::default()
    };
    assert_eq!(
        hit.heading("示例剧集 S01E02", "示例剧集"),
        "S02E04  示例剧集"
    );
    assert_eq!(hit.summary("", false).0, "英语 · SRT · 23:42");
    let unknown = Hit { millis: 0, ..hit };
    assert_eq!(unknown.summary("", true).0, "英语 · SRT · 时长未知");
    assert_eq!(unknown.summary("", false).0, "英语 · SRT");
}

#[test]
fn same_name_distinct_languages() {
    let mut hits: Vec<_> = ["日语", "英语", "日语"]
        .into_iter()
        .map(|l| Hit {
            name: "Example S01E02.srt".into(),
            lang: l.into(),
            ..Default::default()
        })
        .collect();
    prefer_complete(&mut hits, 1200.);
    filter(&mut hits, 1, 2, "Example", "");
    assert_eq!(hits.len(), 2);
}
