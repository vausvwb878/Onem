use anyhow::{anyhow, Context, Result};
use russh::client::{self, Config, Handle};
use russh::{ChannelStream, Preferred};
use std::borrow::Cow;
use std::sync::Arc;
use std::time::Duration;

use crate::config::TunnelConfig;
use crate::jni_bridge::JniBridge;
use crate::transport::TunnelStream;

pub struct SshClientHandler {
    bridge: JniBridge,
}

#[russh::async_trait::async_trait]
impl client::Handler for SshClientHandler {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        _server_public_key: &russh_keys::key::PublicKey,
    ) -> std::result::Result<bool, Self::Error> {
        Ok(true)
    }

    async fn disconnected(
        &mut self,
        reason: client::DisconnectReason<Self::Error>,
    ) -> std::result::Result<(), Self::Error> {
        self.bridge.log(2, "SSH", &format!("Sesi SSH terputus: {reason:?}"));
        Ok(())
    }
}

pub struct SshTunnelSession {
    handle: Arc<Handle<SshClientHandler>>,
}

impl SshTunnelSession {
    pub async fn connect(
        cfg: &TunnelConfig,
        stream: TunnelStream,
        bridge: &JniBridge,
    ) -> Result<Self> {
        let mut preferred = Preferred::default();
        if cfg.compression_enabled {
            preferred.compression = Cow::Borrowed(&[
                russh::compression::ZLIB_LEGACY,
                russh::compression::ZLIB,
                russh::compression::NONE,
            ]);
        }

        let ssh_cfg = Arc::new(Config {
            keepalive_interval: if cfg.keepalive_interval_sec > 0 {
                Some(Duration::from_secs(cfg.keepalive_interval_sec))
            } else {
                None
            },
            keepalive_max: 3,
            inactivity_timeout: Some(Duration::from_secs(120)),
            preferred,
            ..Default::default()
        });

        let handler = SshClientHandler {
            bridge: bridge.clone(),
        };

        let mut handle = client::connect_stream(ssh_cfg, stream, handler)
            .await
            .context("SSH handshake gagal")?;

        bridge.log(1, "SSH", &format!("Autentikasi user '{}' ({})", cfg.username, cfg.auth_type));

        let authenticated = if cfg.auth_type == "private_key" {
            let passphrase = if cfg.key_passphrase.is_empty() {
                None
            } else {
                Some(cfg.key_passphrase.as_str())
            };
            let key_pair = russh_keys::decode_secret_key(&cfg.private_key, passphrase)
                .context("Gagal membaca Private Key SSH")?;
            handle
                .authenticate_publickey(&cfg.username, Arc::new(key_pair))
                .await
                .context("Autentikasi public key gagal")?
        } else {
            handle
                .authenticate_password(&cfg.username, &cfg.password)
                .await
                .context("Autentikasi password gagal")?
        };

        if !authenticated {
            return Err(anyhow!("Autentikasi SSH ditolak oleh server"));
        }

        bridge.log(1, "SSH", "Autentikasi SSH berhasil — tunnel siap");
        Ok(Self {
            handle: Arc::new(handle),
        })
    }

    pub async fn open_direct_tcpip(
        &self,
        dest_host: &str,
        dest_port: u16,
    ) -> Result<ChannelStream<russh::client::Msg>> {
        let channel = self
            .handle
            .channel_open_direct_tcpip(dest_host, dest_port as u32, "127.0.0.1", 0)
            .await
            .with_context(|| format!("Gagal membuka SSH direct-tcpip ke {dest_host}:{dest_port}"))?;
        Ok(channel.into_stream())
    }

    pub async fn disconnect(&self) {
        let _ = self
            .handle
            .disconnect(russh::Disconnect::ByApplication, "", "id")
            .await;
    }
}
