use anyhow::{anyhow, Result};
use std::net::SocketAddr;
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::mpsc;

use crate::ssh_client::SshTunnelSession;
use crate::udpgw::UdpInboundPacket;

pub async fn forward_dns_query_over_ssh(
    ssh: Arc<SshTunnelSession>,
    upstream_dns: String,
    client_addr: SocketAddr,
    dns_dst: SocketAddr,
    query: Vec<u8>,
    inbound_tx: mpsc::Sender<UdpInboundPacket>,
) {
    let target_ip = if upstream_dns.trim().is_empty() {
        dns_dst.ip().to_string()
    } else {
        upstream_dns
    };

    if let Ok(response) = send_dns_over_tcp(&ssh, &target_ip, 53, &query).await {
        let _ = inbound_tx
            .send(UdpInboundPacket {
                src: dns_dst,
                dst: client_addr,
                payload: response,
            })
            .await;
    }
}

async fn send_dns_over_tcp(
    ssh: &SshTunnelSession,
    dns_host: &str,
    dns_port: u16,
    query: &[u8],
) -> Result<Vec<u8>> {
    if query.len() > u16::MAX as usize {
        return Err(anyhow!("Query DNS terlalu besar"));
    }
    let mut stream = ssh.open_direct_tcpip(dns_host, dns_port).await?;

    let mut req = Vec::with_capacity(2 + query.len());
    req.extend_from_slice(&(query.len() as u16).to_be_bytes());
    req.extend_from_slice(query);
    stream.write_all(&req).await?;
    stream.flush().await?;

    let mut len_buf = [0u8; 2];
    tokio::time::timeout(
        std::time::Duration::from_secs(6),
        stream.read_exact(&mut len_buf),
    )
    .await??;

    let resp_len = u16::from_be_bytes(len_buf) as usize;
    let mut resp = vec![0u8; resp_len];
    tokio::time::timeout(
        std::time::Duration::from_secs(6),
        stream.read_exact(&mut resp),
    )
    .await??;

    Ok(resp)
}
