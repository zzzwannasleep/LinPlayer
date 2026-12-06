use std::path::{Path, PathBuf};
use std::process::Command;

fn main() {
    let version_path = Path::new("../../VERSION");
    println!("cargo:rerun-if-changed={}", version_path.display());
    println!("cargo:rerun-if-env-changed=LP_VERSION");

    // 版本号唯一权威是仓库根的 VERSION,不写死字面量(见 docs/VERSIONING.md)。
    let ver = std::env::var("LP_VERSION").unwrap_or_else(|_| {
        let base = std::fs::read_to_string(version_path)
            .unwrap_or_else(|_| "0.0.0".to_string())
            .trim()
            .to_string();
        format!("{base}-dev")
    });
    println!("cargo:rustc-env=LP_VERSION={ver}");

    println!("cargo:rerun-if-changed=ui");
    println!("cargo:rerun-if-changed=assets/icon.ico");
    println!("cargo:rerun-if-changed=assets/logo.png");

    #[cfg(target_os = "windows")]
    embed_windows_resources(&ver);

    slint_build::compile("ui/app.slint").expect("Slint UI 编译失败");
}

#[cfg(target_os = "windows")]
fn embed_windows_resources(ver: &str) {
    let manifest_dir = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
    let icon_path = manifest_dir.join("assets").join("icon.ico");
    if !icon_path.exists() {
        panic!("缺少应用图标: {}", icon_path.display());
    }

    let out_dir = PathBuf::from(std::env::var("OUT_DIR").unwrap());
    let rc_path = out_dir.join("linplayer.rc");
    let res_path = out_dir.join("linplayer.res");

    let (maj, min, pat) = parse_semver_triplet(ver);
    let icon_escaped = icon_path.to_string_lossy().replace('\\', "\\\\");
    let rc_content = format!(
        r#"1 ICON "{icon_escaped}"

1 VERSIONINFO
FILEVERSION {maj},{min},{pat},0
PRODUCTVERSION {maj},{min},{pat},0
FILEFLAGSMASK 0x3fL
FILEFLAGS 0x0L
FILEOS 0x40004L
FILETYPE 0x1L
FILESUBTYPE 0x0L
BEGIN
    BLOCK "StringFileInfo"
    BEGIN
        BLOCK "080404b0"
        BEGIN
            VALUE "CompanyName", "LinPlayer"
            VALUE "FileDescription", "LinPlayer"
            VALUE "FileVersion", "{ver}"
            VALUE "InternalName", "LinPlayer"
            VALUE "OriginalFilename", "LinPlayer.exe"
            VALUE "ProductName", "LinPlayer"
            VALUE "ProductVersion", "{ver}"
        END
    END
    BLOCK "VarFileInfo"
    BEGIN
        VALUE "Translation", 0x0804, 1200
    END
END
"#
    );
    std::fs::write(&rc_path, rc_content).expect("写入 linplayer.rc 失败");

    let rc_exe = find_rc_exe().expect("未找到 Windows SDK rc.exe,无法为 exe 嵌入应用图标");
    let status = Command::new(&rc_exe)
        .arg("/nologo")
        .arg("/fo")
        .arg(&res_path)
        .arg(&rc_path)
        .status()
        .unwrap_or_else(|e| panic!("执行 {} 失败: {e}", rc_exe.display()));
    assert!(status.success(), "rc.exe 编译应用图标资源失败: {status}");

    // 仅链接到二进制产物(不影响单元测编译),MSVC link.exe 原生接受 .res 输入。
    println!("cargo:rustc-link-arg-bins={}", res_path.display());
}

#[cfg(target_os = "windows")]
fn parse_semver_triplet(ver: &str) -> (u16, u16, u16) {
    let core = ver.split('-').next().unwrap_or("0.0.0");
    let mut parts = core.split('.').map(|s| s.parse::<u16>().unwrap_or(0));
    (
        parts.next().unwrap_or(0),
        parts.next().unwrap_or(0),
        parts.next().unwrap_or(0),
    )
}

#[cfg(target_os = "windows")]
fn find_rc_exe() -> Option<PathBuf> {
    if Command::new("rc.exe").arg("/?").output().is_ok() {
        return Some(PathBuf::from("rc.exe"));
    }
    let arch = match std::env::var("CARGO_CFG_TARGET_ARCH")
        .unwrap_or_else(|_| "x86_64".into())
        .as_str()
    {
        "aarch64" => "arm64",
        "x86" => "x86",
        _ => "x64",
    };
    let roots = [
        PathBuf::from(r"C:\Program Files (x86)\Windows Kits\10\bin"),
        PathBuf::from(r"C:\Program Files\Windows Kits\10\bin"),
    ];
    let mut candidates: Vec<PathBuf> = Vec::new();
    for root in roots {
        if let Ok(entries) = std::fs::read_dir(&root) {
            for ent in entries.flatten() {
                let p = ent.path().join(arch).join("rc.exe");
                if p.is_file() {
                    candidates.push(p);
                }
            }
        }
        let direct = root.join(arch).join("rc.exe");
        if direct.is_file() {
            candidates.push(direct);
        }
    }
    candidates.sort();
    candidates.pop()
}
