use anyhow::{anyhow, Result};
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::watch;

use crate::jni_bridge::JniBridge;
use crate::ssh_client::SshTunnelSession;

pub async fn run_socks5_server(
    port: u16,
    ssh: Arc<SshTunnelSession>,
    bridge: JniBridge,
    mut shutdown: watch::Receiver<bool>,
) -> Result<()> {
    let bind_addr: SocketAddr = format!("127.0.0.1:{port}").parse()?;
    let listener = TcpListener::bind(bind_addr).await?;
    bridge.log(1, "SOCKS5", &format!("SOCKS5 lokal mendengarkan di {bind_addr}"));

    loop {
        tokio::select! {
            _ = shutdown.changed() => {
                if *shutdown.borrow() {
                    break;
                }
            }
            accepted = listener.accept() => {
                match accepted {
                    Ok((stream, _)) => {
                        let ssh_ref = ssh.clone();
                        let bridge_ref = bridge.clone();
                        tokio::spawn(async move {
                            if let Err(e) = handle_socks_client(stream, ssh_ref).await {
                                bridge_ref.log(0, "SOCKS5", &format!("Koneksi klien selesai: {e}"));
                            }
                        });
                    }
                    Err(e) => {
                        bridge.log(2, "SOCKS5", &format!("Accept error: {e}"));
                    }
                }
            }
        }
    }
    Ok(())
}

async fn handle_socks_client(
    mut stream: TcpStream,
    ssh: Arc<SshTunnelSession>,
) -> Result<()> {
    let _ = stream.set_nodelay(true);

    // 1. Greeting: VER, NMETHODS, METHODS...
    let mut header = [0u8; 2];
    stream.read_exact(&mut header).await?;
    if header[0] != 0x05 {
        return Err(anyhow!("Versi SOCKS bukan 5"));
    }
    let nmethods = header[1] as usize;
    let mut methods = vec![0u8; nmethods];
    stream.read_exact(&mut methods).await?;
    // Reply: VER=5, METHOD=0 (No authentication)
    stream.write_all(&[0x05, 0x00]).await?;

    // 2. Request: VER, CMD, RSV, ATYP
    let mut req = [0u8; 4];
    stream.read_exact(&mut req).await?;
    if req[0] != 0x05 || req[1] != 0x01 {
        let _ = stream.write_all(&[0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await;
        return Err(anyhow!("Command SOCKS5 tidak didukung: {}", req[1]));
    }

    let dest_host = match req[3] {
        0x01 => {
            let mut ip = [0u8; 4];
            stream.read_exact(&mut ip).await?;
            Ipv4Addr::from(ip).to_string()
        }
        0x03 => {
            let len = stream.read_u8().await? as usize;
            let mut domain = vec![0u8; len];
            stream.read_exact(&mut domain).await?;
            String::from_utf8_lossy(&domain).to_string()
        }
        0x04 => {
            let mut ip = [0u8; 16];
            stream.read_exact(&mut ip).await?;
            Ipv6Addr::from(ip).to_string()
        }
        other => {
            let _ = stream.write_all(&[0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await;
            return Err(anyhow!("ATYP tidak didukung: {other}"));
        }
    };

    let dest_port = stream.read_u16().await?;

    // 3. Open SSH direct-tcpip channel
    let mut ssh_stream = match ssh.open_direct_tcpip(&dest_host, dest_port).await {
        Ok(s) => s,
        Err(e) => {
            let _ = stream.write_all(&[0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await;
            return Err(e);
        }
    };

    // Reply success
    stream
        .write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
        .await?;

    let _ = tokio::io::copy_bidirectional(&mut stream, &mut ssh_stream).await;
    Ok(())
}
