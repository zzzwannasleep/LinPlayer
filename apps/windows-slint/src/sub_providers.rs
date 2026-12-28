use super::{Hit, client, read};
use anyhow::{Result, ensure};
use reqwest::Url;
use scraper::{Html, Selector};
use serde_json::Value;
use std::collections::HashSet;

const CAT: &str = "https://www.subtitlecat.com/";
const AJ: &str = "https://subtitles.ajatt.top/";
const VAULT: &str = "https://api.subvault.tv/";

fn path(base: &str, q: &str) -> Result<String> {
    let mut url = Url::parse(base)?;
    url.path_segments_mut().unwrap().pop_if_empty().push(q);
    Ok(url.into())
}
fn link(base: &str, raw: &str, prefix: &str) -> Option<String> {
    let domain = Url::parse(base).ok()?;
    let u = domain.join(raw).ok()?;
    (u.origin() == domain.origin()
        && u.username().is_empty()
        && u.password().is_none()
        && u.path().starts_with(prefix))
    .then(|| u.into())
}
fn get(url: &str, limit: u64) -> Result<Vec<u8>> {
    let r = client()?.get(url).send()?;
    if r.status().as_u16() == 404 && url.starts_with(VAULT) {
        return Ok(b"{}".to_vec());
    }
    read(r, limit)
}
fn page(url: &str) -> Result<Html> {
    Ok(Html::parse_document(&String::from_utf8_lossy(&get(
        url,
        8 << 20,
    )?)))
}
fn api(url: &str) -> Result<Value> {
    Ok(serde_json::from_slice(&get(url, 4 << 20)?)?)
}
pub fn parse(q: &str) -> (&str, u32, u32) {
    static RE: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r"(?i)^(.+?)\s+(?:S(\d{1,2})E|EP?)?(\d{1,4})$").unwrap()
    });
    if let Some(c) = RE.captures(q) {
        (
            c.get(1).unwrap().as_str(),
            c.get(2).and_then(|x| x.as_str().parse().ok()).unwrap_or(1),
            c[3].parse().unwrap_or(1),
        )
    } else {
        (q, 1, 1)
    }
}
fn priority(hits: &mut [Hit], ep: u32) {
    // Match episode markers, not a release revision such as 11v2 or a checksum.
    let pattern =
        format!(r"(?i)(?:^|[ ._\[-]|S[0-9]+E|EP?|第)0*{ep}(?:v[0-9]+)?(?:$|[ ._\]-]|集|話)");
    let episode = regex::Regex::new(&pattern).unwrap();
    hits.sort_by_key(|h| !episode.is_match(&h.name));
}
fn row(name: &str, url: String, ext: &str) -> Hit {
    Hit {
        name: name.into(),
        url,
        ext: ext.into(),
        ..Default::default()
    }
}
fn matches_title(name: &str, query: &str) -> bool {
    let norm = |s: &str| {
        s.to_lowercase()
            .chars()
            .filter(|c| c.is_alphanumeric())
            .collect::<String>()
    };
    let n = norm(name);
    let q = norm(query);
    !q.is_empty() && n.contains(&q)
}
pub fn parse_query(q: &str, movie: bool) -> (&str, u32, u32) {
    if movie { (q, 1, 1) } else { parse(q) }
}
fn search_query(source: i32, q: &str, movie: bool) -> Result<Vec<Hit>> {
    let q = q.trim();
    ensure!(
        !q.is_empty()
            && q.len() < 512
            && !q.contains("://")
            && !q.contains('\\')
            && !q.contains('?'),
        "请填写片名"
    );
    let (title, s, e) = parse_query(q, movie);
    let mut out = vec![];
    let mut seen = HashSet::new();
    match source {
        0 => return super::search(q),
        2 => {
            let mut url = Url::parse("https://www.subtitlecat.com/index.php")?;
            url.query_pairs_mut().append_pair("search", title);
            for a in page(url.as_str())?.select(&Selector::parse("a[href*='subs/']").unwrap()) {
                let Some(u) = link(CAT, a.attr("href").unwrap(), "/subs/") else {
                    continue;
                };
                let name = a.text().collect::<String>();
                if matches_title(&name, title) && seen.insert(u.clone()) {
                    out.push(row(name.trim(), u, "cat"))
                }
            }
            if !movie {
                priority(&mut out, e);
            }
            if out.is_empty() {
                out.push(row("站点未返回匹配项，打开网页搜索", url.into(), "web"))
            }
        }
        3 => {
            let shows = api(&path("https://api.subvault.tv/shows/search/", title)?)?;
            for show in shows["shows"].as_array().into_iter().flatten() {
                let (Some(id), Some(name)) = (show["id"].as_str(), show["name"].as_str()) else {
                    continue;
                };
                if id.chars().all(|c| c.is_ascii_alphanumeric()) {
                    out.push(row(
                        &format!("{name} S{s:02}E{e:02} · English"),
                        format!("{VAULT}subtitles/get/{id}/{s}/{e}/English"),
                        "vault",
                    ))
                }
            }
        }
        4 => {
            for a in page(AJ)?.select(&Selector::parse("a[href$='.html']").unwrap()) {
                let name = a.text().collect::<String>();
                if !title.split('|').any(|alias| matches_title(&name, alias)) {
                    continue;
                }
                let Some(u) = link(AJ, a.attr("href").unwrap(), "/") else {
                    continue;
                };
                if seen.insert(u.clone()) {
                    out.push(row(
                        name.trim(),
                        u,
                        &format!("aj:{}", if movie { 0 } else { e }),
                    ))
                }
            }
            out.sort_by_key(|h| h.name.len());
        }
        _ => anyhow::bail!("未知字幕源"),
    }
    Ok(out)
}
fn cat_downloads(hit: &Hit, html: &Html) -> Vec<Hit> {
    let mut out = Vec::new();
    for a in html.select(&Selector::parse("a[id^='download_'][href]").unwrap()) {
        let Some(u) = link(CAT, a.attr("href").unwrap(), "/subs/") else {
            continue;
        };
        if !u.to_lowercase().ends_with(".srt") {
            continue;
        }
        let lang = a.attr("id").unwrap().trim_start_matches("download_");
        // Keep the release title intact for matching. The panel displays lang separately.
        let mut sub = row(&hit.name, u, "srt");
        sub.lang = lang.to_owned();
        out.push(sub);
    }
    out.sort_by_key(|h| {
        if h.lang.starts_with("zh") {
            0
        } else if h.lang.starts_with("en") {
            1
        } else if h.lang.starts_with("ja") {
            2
        } else {
            3
        }
    });
    out.push(row("打开原站查看其他语言", hit.url.clone(), "web"));
    out
}

pub fn expand(hit: &Hit) -> Result<Vec<Hit>> {
    let mut out = vec![];
    if hit.ext == "vault" {
        let r = api(&hit.url)?;
        for item in r["matchingSubtitles"].as_array().into_iter().flatten() {
            if item["completed"] != true {
                continue;
            }
            let Some(u) = item["downloadUri"]
                .as_str()
                .and_then(|x| link(VAULT, x, "/subtitles/download/"))
            else {
                continue;
            };
            out.push(row(
                &format!(
                    "{} · {}",
                    hit.name,
                    item["version"].as_str().unwrap_or("SRT")
                ),
                u,
                "srt",
            ))
        }
    } else if hit.ext == "cat" {
        return Ok(cat_downloads(hit, &page(&hit.url)?));
    } else if let Some(ep) = hit.ext.strip_prefix("aj:") {
        for a in page(&hit.url)?.select(&Selector::parse("a[download][href]").unwrap()) {
            let name = a.attr("download").unwrap();
            let ext = name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
            if !matches!(ext.as_str(), "srt" | "ass" | "ssa" | "vtt") {
                continue;
            }
            let Some(u) = link(
                "https://raw.githubusercontent.com/",
                a.attr("href").unwrap(),
                "/Ajatt-Tools/kitsunekko-mirror/",
            ) else {
                continue;
            };
            out.push(row(name, u, &ext));
        }
        if ep != "0" {
            priority(&mut out, ep.parse()?);
        }
    }
    Ok(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn episode() {
        let mut rows = [
            row("Show - 11v2 [ABC]", String::new(), "srt"),
            row("Show - 02v2 [ABC]", String::new(), "srt"),
        ];
        priority(&mut rows, 2);
        assert!(rows[0].name.contains("02v2"));
        assert_eq!(parse("Show S02E12"), ("Show", 2, 12));
        assert_eq!(parse("Show 02"), ("Show", 1, 2));
        assert!(!matches_title("other", "Show"));
        assert!(link(CAT, "//example.org/subs/f", "/subs/").is_none());
    }
}

pub fn aliases(original: &str, file: &str) -> String {
    let mut out = Vec::new();
    if !original.is_empty() && !original.contains(['/', '\\', '?', '|']) && original.len() < 200 {
        out.push(original.to_owned())
    }
    let stem = file.rsplit(['/', '\\']).next().unwrap_or("");
    static MARKER: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r"(?i)[ ._-]+(?:s\d{1,2}e\d+|\d{4}[._ ]|ep\d{1,4})").unwrap()
    });
    if let Some(m) = MARKER.find(stem) {
        let name = stem[..m.start()].replace(['.', '_'], " ");
        if name.len() < 160
            && name
                .chars()
                .all(|x| x.is_alphanumeric() || " -:(),'".contains(x))
        {
            out.push(name);
        }
    }
    let anime = super::episode_match::file_title(file);
    if !anime.is_empty() && !out.contains(&anime) {
        out.push(anime)
    }
    out.join("|")
}
pub fn movie_aliases(original: &str, file: &str) -> String {
    let title = super::episode_match::movie_file_title(file);
    let mut names = Vec::new();
    let original = original.trim();
    if original.len() < 200
        && !original.contains(['/', '\\', '?', '|', '=', '#'])
        && !original.is_empty()
    {
        names.push(original);
    }
    if !title.is_empty() && !title.eq_ignore_ascii_case(original) {
        names.push(&title);
    }
    names.join("|")
}

fn queries(source: i32, q: &str, extra: &str, movie: bool) -> Result<Vec<String>> {
    let mut parts = q.split('|').map(str::trim).filter(|s| !s.is_empty());
    let first = parts.next().ok_or(anyhow::anyhow!("请填写片名"))?;
    let (title, season, ep) = parse_query(first, movie);
    let tail = &first[title.len()..];
    let mut queries = vec![first.to_owned()];
    for alt in parts
        .chain(extra.split('|'))
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if !queries
            .iter()
            .any(|x| parse_query(x, movie).0.eq_ignore_ascii_case(alt))
            && queries.len() < 3
        {
            queries.push(format!("{alt}{tail}"));
        }
    }
    if source == 0 && season == 1 && !tail.is_empty() {
        let alt = format!("{title} {ep:02}");
        if queries.len() < 3 && !queries.contains(&alt) {
            queries.push(alt)
        }
    }
    if source == 4 {
        // AJATT is a static index: match every movie alias against a single download.
        if movie {
            return Ok(vec![queries.join("|")]);
        }
        queries.sort_by_key(|q| !q.is_ascii());
        queries.truncate(1);
    }
    Ok(queries)
}

pub fn multi(source: i32, q: &str, extra: &str, movie: bool) -> Result<Vec<Hit>> {
    ensure!(!(movie && source == 3), "Subvault 仅支持剧集");
    let queries = queries(source, q, extra, movie)?;
    let first = queries[0].as_str();
    let (title, season, ep) = parse_query(first, movie);
    let mut out = vec![];
    let mut seen = HashSet::new();
    let mut ok = false;
    let mut failure = None;
    std::thread::scope(|s| {
        let tasks: Vec<_> = queries
            .iter()
            .map(|x| s.spawn(move || search_query(source, x, movie)))
            .collect();
        for task in tasks {
            let group = match task.join() {
                Ok(Ok(rows)) => rows,
                Ok(Err(err)) => {
                    failure = Some(err);
                    continue;
                }
                Err(_) => continue,
            };
            {
                ok = true;
                for h in group {
                    if seen.insert(h.url.clone()) {
                        out.push(h)
                    }
                }
            }
        }
    });
    if out.is_empty()
        && let Some(err) = failure
    {
        return Err(err);
    }
    ensure!(ok, "搜索失败，请稍后重试");
    if out
        .iter()
        .any(|h| h.ext != "web" && !h.url.contains("/search/"))
    {
        out.retain(|h| h.ext != "web" && !h.url.contains("/search/"));
    } else {
        out.truncate(1)
    }
    if first != title {
        let marker = format!("s{season:02}e{ep:02}");
        priority(&mut out, ep);
        out.sort_by_key(|h| !h.name.to_lowercase().contains(&marker));
    }
    Ok(out)
}
#[cfg(test)]
mod provider_tests {
    use super::*;
    #[test]
    fn localized_movie_keeps_numbers_and_limits_requests() {
        let extra = movie_aliases("Original 42", "[Team] Film.Title.42.2026.1080p.strm");
        assert_eq!(
            queries(0, "示例 42", &extra, true).unwrap(),
            ["示例 42", "Original 42", "Film Title 42"]
        );
        assert_eq!(
            queries(0, "示例 42", "示例 42|Film|film", true).unwrap(),
            ["示例 42", "Film"]
        );
        assert_eq!(queries(0, "示例 42", "", true).unwrap(), ["示例 42"]);
        assert_eq!(
            queries(4, "示例 42", &extra, true).unwrap(),
            ["示例 42|Original 42|Film Title 42"]
        );
        assert!(multi(3, "示例 42", "", true).is_err());
    }

    #[test]
    fn cat_downloads_keep_movie_aliases_and_language_order() {
        let html = Html::parse_document(
            r#"
            <a id="download_fr" href="/subs/fr.srt"></a>
            <a id="download_ja" href="/subs/ja.srt"></a>
            <a id="download_en" href="/subs/en.srt"></a>
            <a id="download_zh-CN" href="/subs/zh.srt"></a>
        "#,
        );
        for (name, alias) in [
            (
                "Trailer.Park.Boys.The.Movie.2006",
                "Trailer Park Boys: The Movie",
            ),
            (
                "Star.Wars.Episode.1.The.Phantom.Menace",
                "Star Wars Episode 1 The Phantom Menace",
            ),
        ] {
            let mut hits = cat_downloads(&row(name, CAT.into(), "cat"), &html);
            super::super::episode_match::filter_kind(&mut hits, true, false, "示例", alias);
            assert_eq!(
                hits.iter().map(|h| h.lang.as_str()).collect::<Vec<_>>(),
                ["zh-CN", "en", "ja", "fr", ""]
            );
            assert!(
                hits[..4]
                    .iter()
                    .all(|h| h.name == name && h.action() == "加载")
            );
            assert_eq!(hits[4].action(), "网页");
        }
    }

    #[test]
    fn four_digit_episode_queries_keep_the_series_and_season() {
        assert_eq!(parse("One Piece 1000"), ("One Piece", 1, 1000));
        assert_eq!(parse("One Piece EP1000"), ("One Piece", 1, 1000));
        assert_eq!(parse("One Piece S02E1000"), ("One Piece", 2, 1000));
        assert_eq!(
            queries(3, "海贼王 1000", "One Piece", false).unwrap(),
            ["海贼王 1000", "One Piece 1000"]
        );
        assert_eq!(parse_query("Movie 2024", true), ("Movie 2024", 1, 1));
    }

    #[test]
    fn multilingual() {
        assert_eq!(
            aliases("예시드라마", "Example.Series.S01E02.Episode.2.strm"),
            "예시드라마|Example Series"
        );
    }
}

#[test]
fn numeric_movie_title() {
    assert_eq!(parse_query("Example 42", true).0, "Example 42");
    assert_eq!(parse_query("Example 42", false), ("Example", 1, 42));
}
