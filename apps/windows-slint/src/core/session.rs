use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Session {
    pub server: String,
    #[serde(default)]
    pub account_server: String,
    pub token: String,
    pub user_id: String,
    pub device_id: String,
    pub server_name: String,
    #[serde(default = "default_source_kind")]
    pub source_kind: String,
}

fn default_source_kind() -> String {
    "emby".to_string()
}

impl Session {
    pub fn is_uhd(&self) -> bool {
        self.source_kind == "uhd"
    }

    pub fn is_local(&self) -> bool {
        self.source_kind == "local"
    }

    pub fn is_cloud_kind(kind: &str) -> bool {
        matches!(
            kind,
            "openlist"
                | "115"
                | "quark"
                | "uc"
                | "aliyun"
                | "baidu"
                | "123pan"
                | "cloud189"
                | "cloud139"
                | "thunder"
                | "pikpak"
                | "onedrive"
                | "gdrive"
        )
    }

    pub fn is_cloud_drive(&self) -> bool {
        Self::is_cloud_kind(&self.source_kind)
    }

    pub fn is_scrapable(&self) -> bool {
        self.is_local() || self.is_cloud_drive()
    }

    /// 返回稳定的账号主地址（切换线路时不变），用于跨线路复用封面与元数据缓存。
    pub fn canonical_server(&self) -> &str {
        if !self.account_server.is_empty() {
            self.account_server.as_str()
        } else {
            self.server.as_str()
        }
    }

    /// 返回元数据缓存的账号命名空间（切线不变、切服/切号严格隔离）。
    pub fn cache_scope(&self) -> String {
        format!(
            "{}|{}|{}",
            self.source_kind,
            self.canonical_server().trim_end_matches('/'),
            self.user_id
        )
    }

    pub fn from_account_json(v: &Value) -> Option<Self> {
        let server = v.get("server").and_then(Value::as_str)?.trim().to_string();
        if server.is_empty() {
            return None;
        }
        let account_server = v
            .get("account_server")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&server)
            .to_string();
        let token = v
            .get("token")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let user_id = v
            .get("user_id")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let server_name = v
            .get("name")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .unwrap_or(&server)
            .to_string();
        let source_kind = v
            .get("source_kind")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .unwrap_or("emby")
            .to_string();
        Some(Self {
            server,
            account_server,
            token,
            user_id,
            device_id: "linplayer-desktop".to_string(),
            server_name,
            source_kind,
        })
    }

    pub fn to_args(&self) -> Value {
        serde_json::json!({
            "server": self.server,
            "token": self.token,
            "user_id": self.user_id,
            "device_id": self.device_id,
            "source_kind": self.source_kind,
        })
    }

    pub fn to_args_with(&self, extra: Value) -> Value {
        let mut base = self.to_args();
        if let (Some(dst), Some(src)) = (base.as_object_mut(), extra.as_object()) {
            for (k, v) in src {
                dst.insert(k.clone(), v.clone());
            }
        }
        base
    }
}
