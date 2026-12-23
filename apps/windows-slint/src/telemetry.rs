use sentry::protocol::Event;

const SECRET_KEYS: &[&str] = &[
    "api_key",
    "apikey",
    "x-emby-token",
    "token",
    "access_token",
    "pw",
    "password",
    "sign",
    "authorization",
];

/// Initialize Sentry crash reporting for the Windows desktop client.
///
/// The DSN is intentionally never hardcoded in source control:
/// - Release builds receive it via the compile-time `SENTRY_DSN` env var.
/// - Local dev / verification can also pass `SENTRY_DSN` at runtime.
/// - When unset or empty, Sentry stays completely disabled.
pub fn init(version: &str) -> Option<sentry::ClientInitGuard> {
    let dsn = std::env::var("SENTRY_DSN")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| {
            option_env!("SENTRY_DSN")
                .map(str::to_owned)
                .filter(|s| !s.trim().is_empty())
        })?;

    let env_name = if cfg!(debug_assertions) {
        "development"
    } else {
        "production"
    };

    let options = sentry::ClientOptions::new()
        .dsn(dsn.as_str())
        .release(format!("linplayer-windows@{version}"))
        .environment(env_name)
        .send_default_pii(false)
        // Match repo privacy policy in production; allow full tracing during debug verification.
        .traces_sample_rate(if cfg!(debug_assertions) { 1.0 } else { 0.0 })
        .before_send(|mut event: Event<'static>| {
            scrub_event(&mut event);
            Some(event)
        });

    Some(sentry::init(options))
}

fn scrub_event(event: &mut Event<'static>) {
    if let Some(msg) = event.message.take() {
        event.message = Some(scrub_text(&msg));
    }
    for exc in &mut event.exception.values {
        if let Some(val) = exc.value.take() {
            exc.value = Some(scrub_text(&val));
        }
    }
}

pub fn scrub_text(input: &str) -> String {
    let mut out = input.to_string();

    // Replace local user home directory with `~`
    for var in ["USERPROFILE", "HOME"] {
        if let Ok(dir) = std::env::var(var) {
            let trimmed = dir.trim_end_matches(['\\', '/']);
            if !trimmed.is_empty() {
                out = out.replace(trimmed, "~");
                let slash_variant = trimmed.replace('\\', "/");
                if slash_variant != trimmed {
                    out = out.replace(&slash_variant, "~");
                }
            }
        }
    }

    // Redact sensitive query parameters such as api_key=... or token=...
    for key in SECRET_KEYS {
        out = redact_param(&out, key);
    }

    out
}

fn redact_param(input: &str, key: &str) -> String {
    let lower = input.to_ascii_lowercase();
    let needle = format!("{key}=");
    let mut result = String::with_capacity(input.len());
    let mut cursor = 0;

    while let Some(rel_idx) = lower[cursor..].find(&needle) {
        let abs_idx = cursor + rel_idx;
        let boundary_ok = abs_idx == 0
            || !input.as_bytes()[abs_idx - 1].is_ascii_alphanumeric()
                && input.as_bytes()[abs_idx - 1] != b'_';
        if !boundary_ok {
            let next = abs_idx + needle.len();
            result.push_str(&input[cursor..next]);
            cursor = next;
            continue;
        }

        let val_start = abs_idx + needle.len();
        let val_end = input[val_start..]
            .find(|c: char| matches!(c, '&' | ' ' | '\t' | '\r' | '\n' | '"' | '\'' | '<' | '>'))
            .map(|i| val_start + i)
            .unwrap_or(input.len());

        result.push_str(&input[cursor..val_start]);
        result.push_str("<redacted>");
        cursor = val_end;
    }

    result.push_str(&input[cursor..]);
    result
}

#[cfg(test)]
mod tests {
    use super::scrub_text;

    #[test]
    fn redacts_secret_query_params() {
        let raw = "GET /emby/Items?api_key=SECRET123&token=ABC&page=1 failed";
        assert_eq!(
            scrub_text(raw),
            "GET /emby/Items?api_key=<redacted>&token=<redacted>&page=1 failed"
        );
    }
}
