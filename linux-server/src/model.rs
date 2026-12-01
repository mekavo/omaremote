#[derive(Debug, Clone)]
pub struct HostInfo {
    pub name: String,
    pub version: &'static str,
    pub platform: &'static str,
    pub session: &'static str,
    pub capture: &'static str,
    pub registration: &'static str,
}

impl HostInfo {
    pub fn local() -> Self {
        Self {
            name: hostname(),
            version: env!("CARGO_PKG_VERSION"),
            platform: "linux",
            session: "hyprland",
            capture: "grim-jpeg-stream",
            registration: "linux-account-pam",
        }
    }
}

fn hostname() -> String {
    std::env::var("HOSTNAME").unwrap_or_else(|_| "omaremote-host".to_string())
}
