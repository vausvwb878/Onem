use serde::Deserialize;

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TunnelConfig {
    pub id: String,
    pub name: String,
    pub mode: String,
    pub host: String,
    pub port: u16,
    pub username: String,
    pub auth_type: String,
    #[serde(default)]
    pub password: String,
    #[serde(default)]
    pub private_key: String,
    #[serde(default)]
    pub key_passphrase: String,
    #[serde(default)]
    pub sni: String,
    #[serde(default)]
    pub payload_or_host: String,
    #[serde(default = "default_ws_path")]
    pub ws_path: String,
    #[serde(default)]
    pub custom_headers: String,
    #[serde(default)]
    pub proxy_host: String,
    #[serde(default = "default_proxy_port")]
    pub proxy_port: u16,
    #[serde(default = "default_udpgw_port")]
    pub udpgw_port: u16,
    #[serde(default = "default_dns")]
    pub dns_server: String,
    #[serde(default = "default_secondary_dns")]
    pub secondary_dns: String,
    #[serde(default = "default_keepalive")]
    pub keepalive_interval_sec: u64,
    #[serde(default)]
    pub compression_enabled: bool,
    #[serde(default = "default_socks_port")]
    pub local_socks_port: u16,
    #[serde(default = "default_mtu")]
    pub mtu: usize,
    #[serde(default = "default_true")]
    pub force_tunnel_dns: bool,
    #[serde(default = "default_true")]
    pub block_ipv6_leak: bool,
}

fn default_ws_path() -> String {
    "/ssh".to_string()
}

fn default_proxy_port() -> u16 {
    8080
}

fn default_udpgw_port() -> u16 {
    7300
}

fn default_dns() -> String {
    "1.1.1.1".to_string()
}

fn default_secondary_dns() -> String {
    "8.8.8.8".to_string()
}

fn default_keepalive() -> u64 {
    25
}

fn default_socks_port() -> u16 {
    10808
}

fn default_mtu() -> usize {
    1500
}

fn default_true() -> bool {
    true
}
