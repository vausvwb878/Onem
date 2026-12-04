use anyhow::Result;
use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::{mpsc, watch, Mutex};

use crate::jni_bridge::JniBridge;
use crate::ssh_client::SshTunnelSession;

#[derive(Debug, Clone)]
pub struct UdpOutboundPacket {
    pub src: SocketAddr,
    pub dst: SocketAddr,
    pub payload: Vec<u8>,
}

#[derive(Debug, Clone)]
pub struct UdpInboundPacket {
    pub src: SocketAddr, // remote server addr
    pub dst: SocketAddr, // local client addr
    pub payload: Vec<u8>,
}

pub async fn run_udpgw_relay(
    udpgw_port: u16,
    ssh: Arc<SshTunnelSession>,
    bridge: JniBridge,
    mut outbound_rx: mpsc::Receiver<UdpOutboundPacket>,
    inbound_tx: mpsc::Sender<UdpInboundPacket>,
    mut shutdown: watch::Receiver<bool>,
) {
    let sessions: Arc<Mutex<HashMap<(SocketAddr, SocketAddr), u16>>> =
        Arc::new(Mutex::new(HashMap::new()));
    let reverse_map: Arc<Mutex<HashMap<u16, SocketAddr>>> =
        Arc::new(Mutex::new(HashMap::new()));
    let mut next_conn_id: u16 = 1;

    loop {
        if *shutdown.borrow() {
            break;
        }

        let stream = match ssh.open_direct_tcpip("127.0.0.1", udpgw_port).await {
            Ok(s) => {
                bridge.log(1, "UDPGW", &format!("Channel UDPGW terhubung (127.0.0.1:{udpgw_port})"));
                s
            }
            Err(e) => {
                bridge.log(2, "UDPGW", &format!("UDPGW tidak tersedia di server ({e}), menunggu…"));
                tokio::select! {
                    _ = shutdown.changed() => break,
                    _ = tokio::time::sleep(std::time::Duration::from_secs(5)) => continue,
                }
            }
        };

        let (mut reader, mut writer) = tokio::io::split(stream);
        let reverse_clone = reverse_map.clone();
        let inbound_clone = inbound_tx.clone();
        let mut shutdown_reader = shutdown.clone();

        let read_task = tokio::spawn(async move {
            loop {
                let mut len_buf = [0u8; 2];
                tokio::select! {
                    _ = shutdown_reader.changed() => break,
                    r = reader.read_exact(&mut len_buf) => {
                        if r.is_err() { break; }
                    }
                }
                let frame_len = u16::from_le_bytes(len_buf) as usize;
                if frame_len < 3 || frame_len > 65535 {
                    break;
                }
                let mut frame = vec![0u8; frame_len];
                if reader.read_exact(&mut frame).await.is_err() {
                    break;
                }
                let flags = frame[0];
                let conn_id = u16::from_le_bytes([frame[1], frame[2]]);
                let is_ipv6 = (flags & 0x02) != 0;
                let addr_len = if is_ipv6 { 16 } else { 4 };
                if frame.len() < 3 + addr_len + 2 {
                    continue;
                }

                let remote_ip: IpAddr = if is_ipv6 {
                    let mut b = [0u8; 16];
                    b.copy_from_slice(&frame[3..19]);
                    IpAddr::V6(b.into())
                } else {
                    let mut b = [0u8; 4];
                    b.copy_from_slice(&frame[3..7]);
                    IpAddr::V4(b.into())
                };
                let port_off = 3 + addr_len;
                let remote_port = u16::from_be_bytes([frame[port_off], frame[port_off + 1]]);
                let payload = frame[port_off + 2..].to_vec();

                if let Some(client_addr) = reverse_clone.lock().await.get(&conn_id).copied() {
                    let _ = inbound_clone
                        .send(UdpInboundPacket {
                            src: SocketAddr::new(remote_ip, remote_port),
                            dst: client_addr,
                            payload,
                        })
                        .await;
                }
            }
        });

        let mut writer_alive = true;
        while writer_alive {
            tokio::select! {
                _ = shutdown.changed() => {
                    writer_alive = false;
                }
                pkt = outbound_rx.recv() => {
                    let Some(pkt) = pkt else {
                        writer_alive = false;
                        break;
                    };
                    let conn_id = {
                        let mut map = sessions.lock().await;
                        if let Some(id) = map.get(&(pkt.src, pkt.dst)) {
                            *id
                        } else {
                            let id = next_conn_id;
                            next_conn_id = next_conn_id.wrapping_add(1).max(1);
                            map.insert((pkt.src, pkt.dst), id);
                            reverse_map.lock().await.insert(id, pkt.src);
                            id
                        }
                    };
                    if let Ok(encoded) = encode_udpgw_frame(conn_id, pkt.dst, &pkt.payload) {
                        if writer.write_all(&encoded).await.is_err() {
                            break;
                        }
                    }
                }
            }
        }

        read_task.abort();
        if *shutdown.borrow() {
            break;
        }
    }
}

fn encode_udpgw_frame(conn_id: u16, dst: SocketAddr, payload: &[u8]) -> Result<Vec<u8>> {
    let mut body = Vec::with_capacity(3 + 18 + payload.len());
    let flags: u8 = match dst.ip() {
        IpAddr::V4(_) => 0x00,
        IpAddr::V6(_) => 0x02,
    };
    body.push(flags);
    body.extend_from_slice(&conn_id.to_le_bytes());
    match dst.ip() {
        IpAddr::V4(v4) => body.extend_from_slice(&v4.octets()),
        IpAddr::V6(v6) => body.extend_from_slice(&v6.octets()),
    }
    body.extend_from_slice(&dst.port().to_be_bytes());
    body.extend_from_slice(payload);

    let len = body.len() as u16;
    let mut out = Vec::with_capacity(2 + body.len());
    out.extend_from_slice(&len.to_le_bytes());
    out.extend_from_slice(&body);
    Ok(out)
}
