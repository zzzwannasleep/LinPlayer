#[path = "../src/online_sub.rs"]
mod online_sub;
use online_sub::providers::*;
fn main() {
    let query = std::env::args()
        .nth(1)
        .expect("provide a subtitle search query");
    let q = query.as_str();
    for src in [2, 3, 4, 0] {
        let result = (|| -> anyhow::Result<()> {
            let mut hits = multi(src, q, "", false)?;
            println!("{src}: {} results", hits.len());
            if hits.is_empty() {
                return Ok(());
            }
            if src == 4 {
                hits.sort_by_key(|h| h.name.len());
            }
            let h = &hits[0];
            println!("{}: {} {}", src, h.action(), h.name);
            if h.web().is_some() {
                return Ok(());
            }
            if h.action() == "展开" {
                hits = expand(h)?;
            }
            if let Some(h) = hits.first() {
                println!("{}: {} files, {} {}", src, hits.len(), h.action(), h.name);
                if h.action() == "加载" {
                    println!("{}: {} bytes", src, online_sub::fetch(h)?.len())
                }
            }
            Ok(())
        })();
        if let Err(e) = result {
            println!("{src}: {e}");
        }
    }
}
