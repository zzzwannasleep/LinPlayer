use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Session {
    pub server: String,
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

    pub fn from_account_json(v: &Value) -> Option<Self> {
        let server = v.get("server").and_then(Value::as_str)?.trim().to_string();
        if server.is_empty() {
            return None;
        }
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
