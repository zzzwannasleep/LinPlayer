use std::cell::RefCell;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::time::Duration;

use image::GenericImageView;
use slint::{Rgba8Pixel, SharedPixelBuffer};

use super::{DecodedImage, MAX_HTTP_BODY_BYTES, MAX_HTTP_HEADERS};

pub(super) enum FetchOutcome {
    Ok {
        img: DecodedImage,
        cache_hit: bool,
        is_raw: bool,
    },
    CacheMiss,
    NotFound,
    RateLimited(Duration),
    Failed,
}

pub(super) fn fetch_with_retry(base: &str, token: &str, upstream_url: &str, rung: u32) -> FetchOutcome {
    if base.is_empty() || token.is_empty() {
        return FetchOutcome::Failed;
    }
    for attempt in 0..2 {
        match fetch_once(base, token, upstream_url, rung, false) {
            FetchOutcome::Ok { img, cache_hit, is_raw } => {
                return FetchOutcome::Ok { img, cache_hit, is_raw };
            }
            FetchOutcome::CacheMiss => return FetchOutcome::CacheMiss,
            FetchOutcome::NotFound => return FetchOutcome::NotFound,
            FetchOutcome::RateLimited(wait) => return FetchOutcome::RateLimited(wait),
            FetchOutcome::Failed if attempt == 0 => {
                std::thread::sleep(Duration::from_millis(400));
            }
            FetchOutcome::Failed => return FetchOutcome::Failed,
        }
    }
    FetchOutcome::Failed
}

thread_local! {
    /// 每个图片工作线程复用一条到本地 localserve 的 HTTP/1.1 Keep-Alive 长连接，
    /// 消除 Windows 上高频短连接 TCP 握手与 TIME_WAIT 堆积。
    static LOCAL_HTTP_CONN: RefCell<Option<(String, BufReader<TcpStream>)>> = const { RefCell::new(None) };
}

pub(super) fn read_http_response_keepalive(
    reader: &mut BufReader<TcpStream>,
) -> Option<(u16, bool, bool, bool, Option<u64>, Vec<u8>)> {
    let mut status_line = String::new();
    let n = reader.read_line(&mut status_line).ok()?;
    if n == 0 {
        return None;
    }
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    if status == 0 {
        return None;
    }

    let mut is_chunked = false;
    let mut cache_hit = false;
    let mut is_raw = false;
    let mut keep_alive = true;
    let mut content_length: Option<usize> = None;
    let mut retry_after_secs: Option<u64> = None;

    let mut line = String::new();
    let mut header_count = 0usize;
    loop {
        line.clear();
        let read = reader.read_line(&mut line).ok()?;
        if read == 0 {
            return None;
        }
        let trimmed = line.trim_end_matches(&['\r', '\n'][..]);
        if trimmed.is_empty() {
            break;
        }
        header_count += 1;
        if header_count > MAX_HTTP_HEADERS {
            return None;
        }
        let lower = trimmed.to_ascii_lowercase();
        if lower.starts_with("transfer-encoding:") && lower.contains("chunked") {
            is_chunked = true;
        } else if lower.starts_with("content-length:") {
            if let Some((_, val)) = trimmed.split_once(':') {
                if let Ok(len) = val.trim().parse::<usize>() {
                    content_length = Some(len);
                }
            }
        } else if lower.starts_with("connection:") && lower.contains("close") {
            keep_alive = false;
        } else if lower.starts_with("x-lp-cache:") && lower.contains("hit") {
            cache_hit = true;
        } else if lower.starts_with("x-lp-raw:") && lower.contains('1') {
            is_raw = true;
        } else if lower.starts_with("retry-after:") {
            if let Some((_, val)) = trimmed.split_once(':') {
                if let Ok(secs) = val.trim().parse::<u64>() {
                    retry_after_secs = Some(secs);
                }
            }
        }
    }

    let body = if status == 204 || status == 304 {
        Vec::new()
    } else if is_chunked {
        let mut out = Vec::new();
        let mut size_line = String::new();
        loop {
            size_line.clear();
            if reader.read_line(&mut size_line).ok()? == 0 {
                return None;
            }
            let size_str = size_line.trim().split(';').next()?.trim();
            let size = usize::from_str_radix(size_str, 16).ok()?;
            if size == 0 {
                // 读取尾部 CRLF（以及可能存在的 trailer 行）
                let mut trailers = 0usize;
                loop {
                    size_line.clear();
                    if reader.read_line(&mut size_line).ok()? == 0 {
                        break;
                    }
                    if size_line == "\r\n" || size_line == "\n" {
                        break;
                    }
                    trailers += 1;
                    if trailers > MAX_HTTP_HEADERS {
                        return None;
                    }
                }
                break;
            }
            let new_len = out.len().checked_add(size)?;
            if new_len > MAX_HTTP_BODY_BYTES {
                return None;
            }
            let start = out.len();
            out.resize(new_len, 0);
            reader.read_exact(&mut out[start..]).ok()?;
            let mut crlf = [0u8; 2];
            reader.read_exact(&mut crlf).ok()?;
        }
        out
    } else if let Some(len) = content_length {
        if len > MAX_HTTP_BODY_BYTES {
            return None;
        }
        let mut out = vec![0u8; len];
        if len > 0 {
            reader.read_exact(&mut out).ok()?;
        }
        out
    } else {
        keep_alive = false;
        let mut out = Vec::new();
        reader
            .take((MAX_HTTP_BODY_BYTES + 1) as u64)
            .read_to_end(&mut out)
            .ok()?;
        if out.len() > MAX_HTTP_BODY_BYTES {
            return None;
        }
        out
    };

    Some((status, cache_hit, is_raw, keep_alive, retry_after_secs, body))
}

pub(super) fn fetch_once(
    base_url: &str,
    token: &str,
    upstream_url: &str,
    rung: u32,
    cache_only: bool,
) -> FetchOutcome {
    let host_port = base_url
        .strip_prefix("http://")
        .unwrap_or(base_url)
        .split('/')
        .next()
        .unwrap_or("");
    if host_port.is_empty() {
        return FetchOutcome::Failed;
    }

    let path = if cache_only {
        format!("/img?src={}&h={rung}&cache_only=1", pct_encode(upstream_url))
    } else {
        format!("/img?src={}&h={rung}", pct_encode(upstream_url))
    };
    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: {host_port}\r\nX-LP-Token: {token}\r\nConnection: keep-alive\r\n\r\n"
    );
    let read_timeout = if cache_only {
        Duration::from_secs(3)
    } else {
        Duration::from_secs(20)
    };

    // 最多尝试 2 次：第 1 次尝试复用 Keep-Alive 长连接，若服务端已关闭则立即新建连接重试一次。
    let mut parsed = None;
    for attempt in 0..2 {
        let mut pooled = if attempt == 0 {
            LOCAL_HTTP_CONN.with(|cell| {
                let mut g = cell.borrow_mut();
                match g.take() {
                    Some((hp, reader)) if hp == host_port => Some(reader),
                    _ => None,
                }
            })
        } else {
            None
        };

        let reused = pooled.is_some();
        let mut reader = match pooled.take() {
            Some(r) => r,
            None => {
                let Ok(stream) = TcpStream::connect(host_port) else {
                    return FetchOutcome::Failed;
                };
                let _ = stream.set_nodelay(true);
                BufReader::with_capacity(32 * 1024, stream)
            }
        };

        let _ = reader.get_ref().set_read_timeout(Some(read_timeout));
        let _ = reader.get_ref().set_write_timeout(Some(Duration::from_secs(5)));

        if reader.get_mut().write_all(req.as_bytes()).is_err() {
            if reused {
                continue;
            }
            return FetchOutcome::Failed;
        }

        match read_http_response_keepalive(&mut reader) {
            Some((status, cache_hit, is_raw, keep_alive, retry_after_secs, body)) => {
                if keep_alive {
                    LOCAL_HTTP_CONN.with(|cell| {
                        *cell.borrow_mut() = Some((host_port.to_string(), reader));
                    });
                }
                parsed = Some((status, cache_hit, is_raw, retry_after_secs, body));
                break;
            }
            None => {
                if reused {
                    continue;
                }
                return FetchOutcome::Failed;
            }
        }
    }

    let Some((status, cache_hit, is_raw, retry_after_secs, bytes)) = parsed else {
        return FetchOutcome::Failed;
    };

    if status == 204 {
        return FetchOutcome::CacheMiss;
    }
    if status == 404 || status == 400 || status == 410 {
        return FetchOutcome::NotFound;
    }
    if status == 429 {
        let secs = retry_after_secs.unwrap_or(10).clamp(5, 60);
        return FetchOutcome::RateLimited(Duration::from_secs(secs));
    }
    if status != 200 {
        return FetchOutcome::Failed;
    }

    let Ok(dyn_img) = image::load_from_memory(&bytes) else {
        return FetchOutcome::Failed;
    };
    // 防止不支持 maxHeight 参数的上游/CDN 返回 4K 超大图撑爆卡片 GPU 纹理显存
    let max_h = if rung <= 800 {
        (rung * 3 / 2).max(rung)
    } else {
        rung.max(1440)
    };
    let (w0, h0) = dyn_img.dimensions();
    let resized = if h0 > max_h && w0 > 0 && h0 > 0 {
        let nw = (((w0 as u64) * (max_h as u64)) / (h0 as u64)).max(1) as u32;
        dyn_img.resize_exact(nw, max_h, image::imageops::FilterType::Triangle)
    } else {
        dyn_img
    };
    let (w, h) = resized.dimensions();
    let rgba = resized.to_rgba8();
    let buf = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(rgba.as_raw(), w, h);
    FetchOutcome::Ok {
        img: DecodedImage { buf },
        cache_hit,
        is_raw,
    }
}

fn pct_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 2);
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}
