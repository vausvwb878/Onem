use anyhow::{anyhow, Context, Result};
use bytes::{Buf, BytesMut};
use futures_util::{Sink, Stream};
use http::Request;
use rustls::pki_types::ServerName;
use rustls::{ClientConfig, RootCertStore};
use socket2::{Domain, Protocol, Socket, Type};
use std::io;
use std::net::SocketAddr;
use std::os::unix::io::AsRawFd;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context as TaskContext, Poll};
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncWrite, AsyncWriteExt, BufReader, ReadBuf};
use tokio::net::TcpStream;
use tokio_rustls::TlsConnector;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{client_async, WebSocketStream};

use crate::config::TunnelConfig;
use crate::jni_bridge::JniBridge;

pub trait AsyncStream: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> AsyncStream for T {}
pub type TunnelStream = Box<dyn AsyncStream>;

async fn connect_protected_tcp(host: &str, port: u16, bridge: &JniBridge) -> Result<TcpStream> {
    let addrs: Vec<SocketAddr> = tokio::net::lookup_host((host, port))
        .await
        .with_context(|| format!("DNS lookup gagal untuk {host}:{port}"))?
        .collect();

    if addrs.is_empty() {
        return Err(anyhow!("Tidak ada alamat IP untuk {host}:{port}"));
    }

    let mut last_err: Option<anyhow::Error> = None;
    for addr in addrs {
        let bridge_clone = bridge.clone();
        let attempt = tokio::task::spawn_blocking(move || -> Result<std::net::TcpStream> {
            let domain = Domain::for_address(addr);
            let sock = Socket::new(domain, Type::STREAM, Some(Protocol::TCP))?;
            sock.set_nodelay(true)?;

            let raw_fd = sock.as_raw_fd();
            if !bridge_clone.protect_socket(raw_fd) {
                return Err(anyhow!("VpnService.protect() menolak fd {raw_fd}"));
            }

            sock.connect_timeout(&addr.into(), Duration::from_secs(10))?;
            sock.set_nonblocking(true)?;
            Ok(sock.into())
        })
        .await;

        match attempt {
            Ok(Ok(std_stream)) => {
                return Ok(TcpStream::from_std(std_stream)?);
            }
            Ok(Err(e)) => last_err = Some(e),
            Err(e) => last_err = Some(anyhow!("Join error saat connect: {e}")),
        }
    }

    Err(last_err.unwrap_or_else(|| anyhow!("Gagal terhubung ke {host}:{port}")))
}

fn build_tls_connector() -> TlsConnector {
    let mut root_store = RootCertStore::empty();
    root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let config = ClientConfig::builder()
        .with_root_certificates(root_store)
        .with_no_client_auth();
    TlsConnector::from(Arc::new(config))
}

async fn wrap_tls(stream: TcpStream, sni_name: &str) -> Result<tokio_rustls::client::TlsStream<TcpStream>> {
    let connector = build_tls_connector();
    let server_name = ServerName::try_from(sni_name.to_string())
        .map_err(|_| anyhow!("SNI tidak valid: {sni_name}"))?;
    connector
        .connect(server_name, stream)
        .await
        .with_context(|| format!("TLS handshake gagal (SNI: {sni_name})"))
}

fn format_payload(template: &str, target_host: &str, target_port: u16) -> String {
    if template.trim().is_empty() {
        return format!(
            "CONNECT {target_host}:{target_port} HTTP/1.1\r\nHost: {target_host}:{target_port}\r\nConnection: Keep-Alive\r\n\r\n"
        );
    }
    let replaced = template
        .replace("[host_port]", &format!("{target_host}:{target_port}"))
        .replace("[host]", target_host)
        .replace("[port]", &target_port.to_string())
        .replace("[protocol]", "HTTP/1.1")
        .replace("[crlf]", "\r\n")
        .replace("[lf]", "\n")
        .replace("[cr]", "\r");
    if replaced.ends_with("\r\n\r\n") {
        replaced
    } else {
        format!("{replaced}\r\n\r\n")
    }
}

async fn send_http_payload_and_read_response<S>(stream: S, payload: &str) -> Result<S>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let mut reader = BufReader::new(stream);
    for chunk in payload.split("[split]") {
        reader.get_mut().write_all(chunk.as_bytes()).await?;
        reader.get_mut().flush().await?;
    }

    let mut status_line = String::new();
    reader.read_line(&mut status_line).await?;
    if !status_line.contains("200") && !status_line.contains("101") {
        return Err(anyhow!("Respon proxy/payload ditolak: {}", status_line.trim()));
    }

    loop {
        let mut header_line = String::new();
        let n = reader.read_line(&mut header_line).await?;
        if n == 0 || header_line == "\r\n" || header_line == "\n" {
            break;
        }
    }

    Ok(reader.into_inner())
}

fn build_ws_request(
    scheme: &str,
    host_header: &str,
    path: &str,
    custom_headers: &str,
) -> Result<Request<()>> {
    let clean_path = if path.starts_with('/') {
        path.to_string()
    } else {
        format!("/{path}")
    };
    let uri = format!("{scheme}://{host_header}{clean_path}");
    let mut builder = Request::builder()
        .uri(&uri)
        .header("Host", host_header)
        .header("Upgrade", "websocket")
        .header("Connection", "Upgrade")
        .header("Sec-WebSocket-Version", "13")
        .header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==");

    for line in custom_headers.lines() {
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim();
            let val = v.trim();
            if !key.is_empty() && !val.is_empty() {
                builder = builder.header(key, val);
            }
        }
    }

    Ok(builder.body(())?)
}

pub struct WsByteStream<S> {
    inner: WebSocketStream<S>,
    read_buf: BytesMut,
    eof: bool,
}

impl<S> WsByteStream<S> {
    pub fn new(inner: WebSocketStream<S>) -> Self {
        Self {
            inner,
            read_buf: BytesMut::with_capacity(8192),
            eof: false,
        }
    }
}

impl<S> AsyncRead for WsByteStream<S>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut TaskContext<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if !self.read_buf.is_empty() {
            let to_copy = std::cmp::min(buf.remaining(), self.read_buf.len());
            buf.put_slice(&self.read_buf[..to_copy]);
            self.read_buf.advance(to_copy);
            return Poll::Ready(Ok(()));
        }

        if self.eof {
            return Poll::Ready(Ok(()));
        }

        loop {
            match Pin::new(&mut self.inner).poll_next(cx) {
                Poll::Ready(Some(Ok(msg))) => match msg {
                    Message::Binary(data) => {
                        if data.is_empty() {
                            continue;
                        }
                        let to_copy = std::cmp::min(buf.remaining(), data.len());
                        buf.put_slice(&data[..to_copy]);
                        if to_copy < data.len() {
                            self.read_buf.extend_from_slice(&data[to_copy..]);
                        }
                        return Poll::Ready(Ok(()));
                    }
                    Message::Text(text) => {
                        let data = text.into_bytes();
                        if data.is_empty() {
                            continue;
                        }
                        let to_copy = std::cmp::min(buf.remaining(), data.len());
                        buf.put_slice(&data[..to_copy]);
                        if to_copy < data.len() {
                            self.read_buf.extend_from_slice(&data[to_copy..]);
                        }
                        return Poll::Ready(Ok(()));
                    }
                    Message::Close(_) => {
                        self.eof = true;
                        return Poll::Ready(Ok(()));
                    }
                    Message::Ping(_) | Message::Pong(_) | Message::Frame(_) => continue,
                },
                Poll::Ready(Some(Err(e))) => {
                    return Poll::Ready(Err(io::Error::new(io::ErrorKind::BrokenPipe, e)));
                }
                Poll::Ready(None) => {
                    self.eof = true;
                    return Poll::Ready(Ok(()));
                }
                Poll::Pending => return Poll::Pending,
            }
        }
    }
}

impl<S> AsyncWrite for WsByteStream<S>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut TaskContext<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        match Pin::new(&mut self.inner).poll_ready(cx) {
            Poll::Ready(Ok(())) => {
                if let Err(e) = Pin::new(&mut self.inner).start_send(Message::Binary(buf.to_vec())) {
                    return Poll::Ready(Err(io::Error::new(io::ErrorKind::BrokenPipe, e)));
                }
                Poll::Ready(Ok(buf.len()))
            }
            Poll::Ready(Err(e)) => Poll::Ready(Err(io::Error::new(io::ErrorKind::BrokenPipe, e))),
            Poll::Pending => Poll::Pending,
        }
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner)
            .poll_flush(cx)
            .map_err(|e| io::Error::new(io::ErrorKind::BrokenPipe, e))
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner)
            .poll_close(cx)
            .map_err(|e| io::Error::new(io::ErrorKind::BrokenPipe, e))
    }
}

pub async fn establish_transport(cfg: &TunnelConfig, bridge: &JniBridge) -> Result<TunnelStream> {
    match cfg.mode.as_str() {
        "ssh_tls" => {
            let sni = if cfg.sni.trim().is_empty() {
                cfg.host.trim()
            } else {
                cfg.sni.trim()
            };
            bridge.log(1, "Transport", &format!("Mode SSH TLS → {}:{} (SNI: {})", cfg.host, cfg.port, sni));
            let tcp = connect_protected_tcp(&cfg.host, cfg.port, bridge).await?;
            let tls = wrap_tls(tcp, sni).await?;
            Ok(Box::new(tls))
        }
        "ssh_proxy_sni" => {
            let proxy_host = if cfg.proxy_host.trim().is_empty() {
                cfg.host.trim()
            } else {
                cfg.proxy_host.trim()
            };
            let proxy_port = if cfg.proxy_host.trim().is_empty() {
                cfg.port
            } else {
                cfg.proxy_port
            };
            bridge.log(
                1,
                "Transport",
                &format!("Mode Proxy+SNI → {}:{} → {}:{}", proxy_host, proxy_port, cfg.host, cfg.port),
            );
            let tcp = connect_protected_tcp(proxy_host, proxy_port, bridge).await?;
            let payload = format_payload(&cfg.payload_or_host, &cfg.host, cfg.port);
            let after_proxy = send_http_payload_and_read_response(tcp, &payload).await?;
            if !cfg.sni.trim().is_empty() {
                let tls = wrap_tls(after_proxy, cfg.sni.trim()).await?;
                Ok(Box::new(tls))
            } else {
                Ok(Box::new(after_proxy))
            }
        }
        "ssh_sni_spoof" => {
            let sni = if cfg.sni.trim().is_empty() {
                cfg.host.trim()
            } else {
                cfg.sni.trim()
            };
            bridge.log(
                1,
                "Transport",
                &format!("Mode SNI Spoofing → {}:{} (SNI: {}, Host: {})", cfg.host, cfg.port, sni, cfg.payload_or_host),
            );
            let tcp = connect_protected_tcp(&cfg.host, cfg.port, bridge).await?;
            let tls = wrap_tls(tcp, sni).await?;
            if !cfg.payload_or_host.trim().is_empty() {
                let mut payload = if cfg.payload_or_host.contains('[') || cfg.payload_or_host.contains("HTTP/") {
                    format_payload(&cfg.payload_or_host, &cfg.host, cfg.port)
                } else {
                    format!(
                        "GET / HTTP/1.1\r\nHost: {}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n",
                        cfg.payload_or_host.trim()
                    )
                };
                if !cfg.custom_headers.trim().is_empty() && !payload.ends_with("\r\n\r\n") {
                    for line in cfg.custom_headers.lines() {
                        if !line.trim().is_empty() {
                            payload.push_str(line.trim());
                            payload.push_str("\r\n");
                        }
                    }
                    payload.push_str("\r\n");
                }
                let upgraded = send_http_payload_and_read_response(tls, &payload).await?;
                Ok(Box::new(upgraded))
            } else {
                Ok(Box::new(tls))
            }
        }
        "ssh_ws" => {
            let host_header = if cfg.payload_or_host.trim().is_empty() {
                cfg.host.trim()
            } else {
                cfg.payload_or_host.trim()
            };
            bridge.log(
                1,
                "Transport",
                &format!("Mode SSH WS → {}:{} (Host: {}, Path: {})", cfg.host, cfg.port, host_header, cfg.ws_path),
            );
            let tcp = connect_protected_tcp(&cfg.host, cfg.port, bridge).await?;
            let req = build_ws_request("ws", host_header, &cfg.ws_path, &cfg.custom_headers)?;
            let (ws, _) = client_async(req, tcp).await.context("WebSocket handshake gagal")?;
            Ok(Box::new(WsByteStream::new(ws)))
        }
        "ssh_wss" => {
            let sni = if cfg.sni.trim().is_empty() {
                cfg.host.trim()
            } else {
                cfg.sni.trim()
            };
            let host_header = if cfg.payload_or_host.trim().is_empty() {
                sni
            } else {
                cfg.payload_or_host.trim()
            };
            bridge.log(
                1,
                "Transport",
                &format!("Mode SSH WSS → {}:{} (SNI: {}, Host: {}, Path: {})", cfg.host, cfg.port, sni, host_header, cfg.ws_path),
            );
            let tcp = connect_protected_tcp(&cfg.host, cfg.port, bridge).await?;
            let tls = wrap_tls(tcp, sni).await?;
            let req = build_ws_request("wss", host_header, &cfg.ws_path, &cfg.custom_headers)?;
            let (ws, _) = client_async(req, tls).await.context("WSS handshake gagal")?;
            Ok(Box::new(WsByteStream::new(ws)))
        }
        "ssh_cf_ws" => {
            let sni = if cfg.sni.trim().is_empty() {
                cfg.host.trim()
            } else {
                cfg.sni.trim()
            };
            let cf_host = if cfg.payload_or_host.trim().is_empty() {
                cfg.host.trim()
            } else {
                cfg.payload_or_host.trim()
            };
            bridge.log(
                1,
                "Transport",
                &format!("Mode Cloudflare WS/WSS → {}:{} (SNI: {}, CF Host: {}, Path: {})", cfg.host, cfg.port, sni, cf_host, cfg.ws_path),
            );
            let tcp = connect_protected_tcp(&cfg.host, cfg.port, bridge).await?;
            if cfg.port == 80 || cfg.port == 8080 {
                let req = build_ws_request("ws", cf_host, &cfg.ws_path, &cfg.custom_headers)?;
                let (ws, _) = client_async(req, tcp).await.context("CF WS handshake gagal")?;
                Ok(Box::new(WsByteStream::new(ws)))
            } else {
                let tls = wrap_tls(tcp, sni).await?;
                let req = build_ws_request("wss", cf_host, &cfg.ws_path, &cfg.custom_headers)?;
                let (ws, _) = client_async(req, tls).await.context("CF WSS handshake gagal")?;
                Ok(Box::new(WsByteStream::new(ws)))
            }
        }
        other => Err(anyhow!("Mode koneksi tidak dikenal: {other}")),
    }
}
