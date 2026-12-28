#[path = "episode_match.rs"]
pub mod episode_match;
#[path = "sub_providers.rs"]
pub mod providers;
impl Hit {
    pub fn action(&self) -> &'static str {
        match self.ext.as_str() {
            "web" => "网页",
            "cat" | "vault" => "展开",
            x if x.starts_with("aj:") => "展开",
            _ => "加载",
        }
    }
    pub fn summary(&self, file: &str, movie: bool) -> (String, [bool; 8]) {
        let label = self.label();
        let filters = episode_match::language_filters(&label);
        let mut parts = vec![label];
        if self.action() == "加载" {
            parts.push(self.ext.to_ascii_uppercase())
        }
        if episode_match::same(&self.name, file) {
            parts.push("同版".into())
        }
        if self.millis > 0 {
            parts.push(format!(
                "{:02}:{:02}",
                self.millis / 60000,
                self.millis / 1000 % 60
            ))
        } else if movie && self.action() == "加载" {
            parts.push("时长未知".into());
        }
        (parts.join(" · "), filters)
    }
    pub fn web(&self) -> Option<&str> {
        (self.ext == "web").then_some(&self.url)
    }
}
use anyhow::{Result, ensure};
use reqwest::blocking::Client;
use serde_json::Value;
use std::{collections::HashSet, io::Read, time::Duration};

#[derive(Clone, Default)]
pub struct Hit {
    pub name: String,
    pub lang: String,
    pub millis: u64,
    pub(crate) url: String,
    pub(crate) ext: String,
}

fn client() -> Result<&'static Client> {
    // Reuse the TLS/connection pool across search aliases, expansion and downloads.
    static CLIENT: std::sync::OnceLock<Client> = std::sync::OnceLock::new();
    if let Some(client) = CLIENT.get() {
        return Ok(client);
    }
    let client = Client::builder()
        .timeout(Duration::from_secs(12))
        .redirect(reqwest::redirect::Policy::none())
        .build()?;
    Ok(CLIENT.get_or_init(|| client))
}
fn read(r: reqwest::blocking::Response, limit: u64) -> Result<Vec<u8>> {
    ensure!(r.status().as_u16() != 429, "字幕源限流，请稍后重试");
    ensure!(r.status().as_u16() != 403, "字幕源拒绝访问，请切换来源");
    ensure!(r.status().is_success(), "字幕库请求失败");
    let mut data = Vec::new();
    r.take(limit + 1).read_to_end(&mut data)?;
    ensure!(data.len() as u64 <= limit, "文件过大");
    Ok(data)
}
fn allowed(u: &str) -> bool {
    reqwest::Url::parse(u).is_ok_and(|v| {
        v.scheme() == "https"
            && v.host_str() == Some("subtitle.v.geilijiasu.com")
            && v.port().is_none()
            && v.username().is_empty()
            && v.password().is_none()
    })
}
pub fn search(q: &str) -> Result<Vec<Hit>> {
    let q = q.trim();
    ensure!(
        !q.is_empty() && q.len() < 512 && !q.contains("://"),
        "请填写片名"
    );
    let r = client()?
        .get("https://api-shoulei-ssl.xunlei.com/oracle/subtitle")
        .query(&[("name", q)])
        .send()?;
    let v: Value = serde_json::from_slice(&read(r, 1024 * 1024)?)?;
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for item in v["data"].as_array().ok_or(anyhow::anyhow!("无结果"))? {
        let field = |k: &str| item[k].as_str().unwrap_or_default().trim().to_owned();
        let name = field("name");
        let ext = field("ext").to_ascii_lowercase();
        let url = field("url");
        if matches!(ext.as_str(), "srt" | "ass" | "ssa" | "vtt")
            && allowed(&url)
            && !name.is_empty()
            && seen.insert(url.clone())
        {
            let lang = item["languages"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .collect::<Vec<_>>()
                .join("&");
            out.push(Hit {
                name,
                url,
                ext,
                lang,
                millis: item["duration"].as_u64().unwrap_or_default(),
            });
        }
    }
    if let Some(ep) = q
        .split_whitespace()
        .last()
        .filter(|s| s.len() == 2 && s.bytes().all(|c| c.is_ascii_digit()))
    {
        out.sort_by_key(|h| !h.name.split(|c: char| !c.is_ascii_digit()).any(|n| n == ep));
    }
    Ok(out)
}
pub fn message(err: &anyhow::Error) -> &'static str {
    if err
        .downcast_ref::<reqwest::Error>()
        .is_some_and(|e| e.is_timeout())
        || err
            .downcast_ref::<std::io::Error>()
            .is_some_and(|e| e.kind() == std::io::ErrorKind::TimedOut)
    {
        return "请求超时，请稍后重试";
    }
    match err.to_string().as_str() {
        "字幕源限流，请稍后重试" => "字幕源限流，请稍后重试",
        "字幕源拒绝访问，请切换来源" => "字幕源拒绝访问，请切换来源",
        "Subvault 仅支持剧集" => "当前 Subvault 接口仅支持剧集，请切换来源",
        "请指定季集" => "请在剧名后指定季集，例如 S01E02",
        "无结果" => "未找到可用字幕",
        "请填写片名" => "请填写有效片名",
        "文件过大" => "文件过大，已取消下载",
        "无效字幕" => "字幕格式无效，请更换版本",
        _ => "字幕源请求失败，请重试或切换来源",
    }
}
#[cfg(test)]
pub fn download(h: &Hit) -> Result<tempfile::NamedTempFile> {
    save(&fetch(h)?, &h.ext)
}
pub fn fetch(h: &Hit) -> Result<Vec<u8>> {
    let bytes = read(client()?.get(&h.url).send()?, 5 * 1024 * 1024)?;

    ensure!(has_cues(&bytes), "无效字幕");
    Ok(bytes)
}

// Decode only for validation. Playback and duplicate detection use the original bytes.
fn has_cues(bytes: &[u8]) -> bool {
    static CUE: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(concat!(
            r"(?im)^[ \t]*(?:",
            r"(?:[0-9]+:)?[0-5]?[0-9]:[0-5]?[0-9][.,][0-9]{1,3}[ \t]*-->[ \t]*",
            r"(?:[0-9]+:)?[0-5]?[0-9]:[0-5]?[0-9][.,][0-9]{1,3}(?:[ \t\r]|$)",
            r"|Dialogue:[ \t]*[^,\r\n]*,(?:[ \t]*[0-9]+:[0-5]?[0-9]:[0-5]?[0-9]\.[0-9]{1,3}[ \t]*,){2})"
        )).unwrap()
    });
    let contains_cue = |text: &str| CUE.is_match(text.trim_start_matches('\u{feff}'));
    let decode = match bytes {
        [0xff, 0xfe, ..] => u16::from_le_bytes,
        [0xfe, 0xff, ..] => u16::from_be_bytes,
        _ => return contains_cue(&String::from_utf8_lossy(bytes)),
    };
    let units = bytes[2..].chunks_exact(2).map(|b| decode([b[0], b[1]]));
    let text: String = char::decode_utf16(units)
        .map(|c| c.unwrap_or(char::REPLACEMENT_CHARACTER))
        .collect();
    contains_cue(&text)
}
pub fn save(bytes: &[u8], ext: &str) -> Result<tempfile::NamedTempFile> {
    use std::io::Write;
    let mut f = tempfile::Builder::new()
        .prefix("LinPlayer-")
        .suffix(&format!(".{ext}"))
        .tempfile()?;
    f.write_all(bytes)?;
    f.flush()?;
    Ok(f)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn validate_cues_in_utf8_and_utf16_with_bom() {
        for (sample, valid) in [
            ("1\n00:00:00,000 --> 00:00:04,000\n示例\n", true),
            (
                "[Events]\nDialogue: 0,0:00:00.00,0:00:04.00,Default,,0,0,0,,示例",
                true,
            ),
            ("<html>无字幕</html>", false),
            (
                "<html><!-- cached error --><body>Unavailable</body></html>",
                false,
            ),
            ("Dialogue: sign in", false),
            ("00:00:00,000 --> error", false),
            ("\u{feff}00:00:01,000 --> 00:00:03,000\r\nTest", true),
            ("WEBVTT\n\n00:01.000 --> 00:04.000 align:start\nTest", true),
            (
                "Dialogue: Marked=0,0:00:00.00,0:00:04.00,Default,,0,0,0,,Hi",
                true,
            ),
        ] {
            assert_eq!(has_cues(sample.as_bytes()), valid);
            let units = std::iter::once(0xfeff).chain(sample.encode_utf16());
            let le: Vec<_> = units.clone().flat_map(u16::to_le_bytes).collect();
            let be: Vec<_> = units.flat_map(u16::to_be_bytes).collect();
            assert_eq!(has_cues(&le), valid);
            assert_eq!(has_cues(&be), valid);
        }
        assert!(!has_cues(&[0xff, 0xfe, 0x00]));
    }

    #[test]
    fn sources() {
        assert!(!allowed(
            "https://subtitle.v.geilijiasu.com.example.com/file"
        ));
        assert!(!allowed("http://127.0.0.1/"));
    }
    #[test]
    #[ignore]
    fn live() {
        let hits =
            search(&std::env::var("SUBTITLE_TEST_QUERY").expect("provide a subtitle search query"))
                .unwrap();
        let hit = hits.first().unwrap();
        let file = download(hit).unwrap();
        println!(
            "{} / {} bytes",
            hit.name,
            file.as_file().metadata().unwrap().len()
        );
    }
}

#[cfg(test)]
mod status_tests {
    use super::*;
    #[test]
    fn errors_are_safe() {
        assert_eq!(
            message(&anyhow::anyhow!("字幕源限流，请稍后重试")),
            "字幕源限流，请稍后重试"
        );
        assert!(!message(&anyhow::anyhow!("https://example.org/private")).contains("private"));
        assert!(
            message(&std::io::Error::from(std::io::ErrorKind::TimedOut).into()).contains("超时")
        );
    }
}
