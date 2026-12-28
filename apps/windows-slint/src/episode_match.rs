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
    r"(?i)(?:^|[^a-z])s(?:eason)?[ ._-]*(\d{1,2})(?:[^0-9]|$)|第\s*([零一二三四五六七八九十两\d]+)\s*[季期]"
);
re!(
    ROMAN_SEASON,
    r"(?i)(?:^|[^a-z])([iv]{2,4})(?:[^a-z]|$)|(Ⅱ|Ⅲ|Ⅳ)"
);
re!(
    EXPLICIT,
    r"(?i)(?:s\d{1,2}[ ._-]*|^|[^a-z])e(?:p(?:isode)?)?[ ._-]*(\d{1,4})(?:v\d+)?(?:[^0-9]|$)|第\s*(\d{1,4})\s*[集话話]|(?:^|[^0-9])\d{1,2}x(\d{1,4})(?:[^0-9]|$)"
);
re!(PAIR, r"(?i)(?:^|[ ._\[-])(\d{1,2})x\d{1,4}(?:[^0-9]|$)");
re!(BRACKET, r"(?i)[\[【](\d{1,4})(?:v\d+)?(?:[\]】( ]|$)");
re!(
    LOOSE,
    r"(?i)(?:^|[ _\-.]|成品)(\d{1,4})(?:v\d+)?(?:$|[ _\-.()\[])"
);
re!(
    EXTRA,
    r"(?i)(?:^|[^a-z])(?:nc[ ._-]*(?:op|ed|ver)|oad|ova|sp|pv|cm|op|ed)(?:$|[^a-z])|特典|映像特典"
);
re!(GROUP, r"^\s*(?:\[[^\]]+\]\s*)+");
re!(
    EP_MARK,
    r"(?i)(?:\[\d{1,4}(?:v\d+)?\]|[ ._-]+s\d{1,2}e\d+|[ ._-]+(?:ep)?\d{2,4}(?:v\d+)?[ ._(-])"
);
re!(
    SIMPLIFIED,
    r"(?i)简|簡|[._\[\- &](?:jpsc|sc|chs|zh[-_.]?(?:cn|sg|hans))(?:[^a-z]|$)"
);
re!(
    TRAD,
    r"(?i)繁|[._\[\- &](?:jptc|tc|cht|zh[-_.]?(?:tw|hk|mo|hant))(?:[^a-z]|$)"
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

// Match complete title words across release-name separators. Keep the original
// suffix so the season and episode patterns still see their delimiters.
fn after_title<'a>(name: &'a str, titles: &str) -> &'a str {
    fn skip_group(s: &str) -> &str {
        GROUP.find(s).map_or(s, |m| &s[m.end()..])
    }
    let clean = skip_group(name);
    let separator = [' ', '.', '_', '-', ':', '：'];
    titles
        .split('|')
        .filter_map(|title| {
            let mut rest = clean;
            for word in skip_group(title).split(separator).filter(|s| !s.is_empty()) {
                let (prefix, tail) = rest
                    .trim_start_matches(separator)
                    .split_at_checked(word.len())?;
                if !prefix.eq_ignore_ascii_case(word) || tail.starts_with(char::is_alphanumeric) {
                    return None;
                }
                rest = tail;
            }
            (rest.len() < clean.len()).then_some(rest)
        })
        .min_by_key(|rest| rest.len())
        .unwrap_or(name)
}

fn season_episode(name: &str, titles: &str, loose: bool) -> (Option<u32>, Option<u32>) {
    let suffix = after_title(name, titles);
    let season = first(&SEASON, name)
        .or_else(|| first(&PAIR, name))
        .or_else(|| first(&ROMAN_SEASON, suffix));
    let episode = first(&EXPLICIT, name).or_else(|| {
        // Prefer [02] over years or common resolutions, keeping a lone four-digit episode.
        let bracket = BRACKET
            .captures_iter(name)
            .filter_map(|c| number(&c[1]))
            .min_by_key(|n| {
                (1900..=2099).contains(n) || matches!(n, 480 | 720 | 1080 | 1440 | 2160)
            });
        if !loose || matches!(bracket, Some(n) if !(1900..=2099).contains(&n)) {
            return bracket;
        }
        // A release year can precede the actual episode (Show.2024.1000).
        let Some(m) = LOOSE.captures(suffix).and_then(|c| c.get(1)) else {
            return bracket;
        };
        let n = number(m.as_str())?;
        if (1900..=2099).contains(&n) {
            first(&LOOSE, &suffix[m.end()..]).or(Some(n))
        } else {
            Some(n)
        }
    });
    (season, episode)
}

fn key(s: &str) -> String {
    s.to_lowercase()
        .chars()
        .filter(|c| c.is_alphanumeric())
        .collect()
}
// A single trailing number can be part of the title. Accept an explicit
// marker or a separate two-digit episode after a numeric title.
pub fn local_query(stem: &str) -> String {
    static MARKER: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"(?i)[ ._\-\[]+(?:s(\d{1,2})[ ._-]*e|(\d{1,2})x|ep?[ ._-]*|第)(\d{1,4})(?:v\d+)?(?:$|[ ._\-\]()集话話])").unwrap()
    });
    static NUMBERED: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(concat!(
            r"(?i)^((?:.+[ ._])?[0-9]{1,3})[ ._-]+([0-9]{2})(?:v[0-9]+)?",
            r"(?:$|[ ._-]+(?:720p|1080p|2160p|web|bluray|bdrip)(?:$|[ ._-]))"
        ))
        .unwrap()
    });
    let clean = GROUP.replace(stem, "");
    let Some(c) = MARKER.captures(&clean) else {
        if let Some(c) = NUMBERED.captures(&clean) {
            let title = c[1].replace(['.', '_'], " ");
            return format!("{} S01E{}", title.trim(), &c[2]);
        }
        if let Some((title, ep)) = clean.rsplit_once(' ')
            && ep.len() == 2
            && ep.starts_with('0')
            && ep.as_bytes()[1].is_ascii_digit()
            && !title.trim_end_matches([' ', '-']).is_empty()
        {
            return format!("{} S01E{ep}", title.trim_end_matches([' ', '-']));
        }
        return stem.to_owned();
    };
    let title = clean[..c.get(0).unwrap().start()].replace(['.', '_'], " ");
    let title = title.trim();
    let season = c
        .get(1)
        .or_else(|| c.get(2))
        .and_then(|m| number(m.as_str()))
        .unwrap_or(1);
    let Some(ep) = number(&c[3]).filter(|_| !title.is_empty()) else {
        return stem.to_owned();
    };
    format!("{title} S{season:02}E{ep:02}")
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
        let chinese = a.contains("中英")
            || a.contains("中日")
            || raw
                .split('&')
                .any(|code| matches!(code.trim(), "zh" | "中文" | "chinese"));
        if parts.is_empty() && chinese {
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
    r"(?i)(?:\s+-\s+|\[|【)(\d{2,4})(?:v\d+)?(?:$|[\]】 ._(])|(?:^|[ ._-])s(?:eason)?[ ._-]*\d{1,2}(?:$|[ ._-])|第[零一二三四五六七八九十两\d]+季"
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

pub fn filter_kind(hits: &mut Vec<Hit>, movie: bool, episode: bool, title: &str, titles: &str) {
    let film = FILM.is_match(title);
    hits.retain(|h| {
        if h.web().is_some() {
            return true;
        }
        // A localized title can have an alias such as "Trailer Park Boys".
        let suffix = after_title(&h.name, titles);
        if PREVIEW.is_match(suffix) {
            return false;
        }
        if movie {
            // "Episode 1" may be part of a movie title. Still reject TV tags after it.
            !EXPLICIT.is_match(suffix)
                && !TV_NUMBER.captures_iter(suffix).any(|c| {
                    // A bracketed release year is common in movie filenames.
                    !matches!(c.get(1).and_then(|m| number(m.as_str())), Some(1900..=2099))
                })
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

// Subtitle Cat rows are release pages, not individual subtitle files. Keep
// unnumbered pages and the web fallback; do not merge language downloads.
pub fn filter_cat(hits: &mut Vec<Hit>, season: u32, ep: u32, titles: &str) {
    hits.retain(|hit| {
        if hit.web().is_some() {
            return true;
        }
        let (s, e) = season_episode(&hit.name, titles, true);
        !s.is_some_and(|s| s != season)
            && !e.is_some_and(|e| {
                e != ep && (!(1900..=2099).contains(&e) || EXPLICIT.is_match(&hit.name))
            })
    });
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
        let (listed_season, listed_ep) = season_episode(n, titles, true);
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
    fn bilingual_language_codes_keep_chinese() {
        for (lang, expected) in [
            ("中英双语", "中文+英语"),
            ("中日双语", "中文+日语"),
            ("简中英双语", "简中+英语"),
            ("zh&en", "中文+英语"),
            ("en&zh", "中文+英语"),
            ("en&zh-CN", "简中+英语"),
            ("ja&zh-HK", "繁中+日语"),
            ("zh-HK&ja", "繁中+日语"),
            ("zh-SG&en", "简中+英语"),
            ("zh&zh-CN&en", "简中+英语"),
        ] {
            let hit = Hit {
                lang: lang.into(),
                ..Default::default()
            };
            assert_eq!(hit.label(), expected);
            assert!(hit.summary("", false).1[3]);
        }
        for name in ["Show.中英双语.srt", "Show.中日双语.ass"] {
            let hit = Hit {
                name: name.into(),
                ..Default::default()
            };
            assert!(hit.summary("", false).1[3], "{name}");
        }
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
        filter_kind(&mut hits, true, false, "Example 42", "Example 42");
        assert_eq!(
            hits.iter().map(|h| h.name.as_str()).collect::<Vec<_>>(),
            ["Example 42.srt", "Example II.ass", "Example 剧场版"]
        );
        filter_kind(&mut hits, false, true, "Example", "Example");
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
        assert_eq!(season_episode("[Group] 86 03.ass", titles, true).1, Some(3));
        assert_eq!(season_episode("86 [02].ass", titles, true).1, Some(2));
        assert_eq!(season_episode("86 S01E04.ass", titles, true).1, Some(4));
        assert_eq!(season_episode("86.ass", titles, true).1, None);
    }

    #[test]
    fn title_separators_do_not_turn_numbers_into_episodes() {
        for name in [
            "Station.19.02.ass",
            "Station_19_02.ass",
            "[Group] Station - 19 - 02.ass",
        ] {
            let mut hits = rows(&[name, "Station.19.03.ass"]);
            filter(&mut hits, 1, 2, "Station|Station 19", "Station.19.02.mkv");
            assert_eq!(hits.len(), 1);
            assert_eq!(hits[0].name, name);
            assert_eq!(
                hits[0].heading("Station 19 S01E02", "Station 19"),
                "第 02 集  Station 19"
            );
            filter(&mut hits, 1, 19, "Station 19", "Station.19.02.mkv");
            assert!(hits.is_empty());
        }
    }

    #[test]
    fn explicit_season_wins_over_roman_title() {
        let mut hits = rows(&[
            "Lupin III S01E02.ass",
            "Lupin III S03E02.ass",
            "Lupin III S01E03.ass",
        ]);
        filter(&mut hits, 1, 2, "Lupin III", "Lupin III S01E02.mkv");
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].name, "Lupin III S01E02.ass");
        assert_eq!(
            hits[0].heading("Lupin III S01E02", "Lupin III"),
            "S01E02  Lupin III"
        );
        assert_eq!(
            season_episode("Lupin III 1x02.ass", "Lupin", true),
            (Some(1), Some(2))
        );
        assert_eq!(
            season_episode("Lupin III 02.ass", "Lupin III", true),
            (None, Some(2))
        );
        assert_eq!(
            season_episode("Show II 02.ass", "Show", true),
            (Some(2), Some(2))
        );
    }

    #[test]
    fn bracketed_year_does_not_hide_the_episode() {
        assert_eq!(
            season_episode("Show [1080][02].ass", "Show", true).1,
            Some(2)
        );
        assert_eq!(
            season_episode("Show [1080].ass", "Show", true).1,
            Some(1080)
        );
        let mut hits = rows(&["Show [2024] [02].ass", "Show [2024] [03].ass"]);
        filter(&mut hits, 1, 2, "Show", "Show [2024] [02].mkv");
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].name, "Show [2024] [02].ass");
        assert_eq!(hits[0].heading("Show S01E02", "Show"), "第 02 集  Show");
        assert_eq!(
            season_episode("Show [2024][1000].srt", "Show", false).1,
            Some(1000)
        );
        assert_eq!(
            season_episode("Show [2024].srt", "Show", true).1,
            Some(2024)
        );
        assert_eq!(
            season_episode("Show [2024] [02] S01E03.ass", "Show", true).1,
            Some(3)
        );
    }

    #[test]
    fn preview_words_in_title_aliases_are_not_trailer_tags() {
        let title = "示例电影";
        let aliases = "示例电影|Trailer Park Boys: The Movie";
        let full = "Trailer.Park.Boys.The.Movie.2006.ass";
        let mut hits = rows(&[
            full,
            "Trailer.Park.Boys.The.Movie.2006.Trailer.ass",
            "Trailer Park Boys The Movie Teaser 2.srt",
            "Other.Trailer.ass",
            "示例电影 预告片.srt",
        ]);
        filter_kind(&mut hits, true, false, title, aliases);
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].name, full);
    }

    #[test]
    fn four_digit_episode_filenames() {
        for name in [
            "One Piece 1000.ass",
            "One Piece [1000].ass",
            "One Piece 第1000集.srt",
            "One Piece 1x1000.ass",
            "One Piece S01E1000.ass",
            "One.Piece.2024.1000.ass",
        ] {
            let mut hits = rows(&[name, "One Piece 1001.ass", "One Piece S02E1000.srt"]);
            filter(&mut hits, 1, 1000, "One Piece", "");
            assert_eq!(hits.len(), 1, "{name}");
            assert_eq!(hits[0].name, name);
            assert!(
                hits[0]
                    .heading("One Piece S01E1000", "One Piece")
                    .contains("1000")
            );
        }
        assert_eq!(file_title("One.Piece.[1000].mkv"), "One Piece");
        assert_eq!(season_episode("Show.1080p.ass", "Show", true).1, None);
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
        let (season, episode) = season_episode(&self.name, titles, title != query);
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
