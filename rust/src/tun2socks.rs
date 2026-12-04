use anyhow::Result;
use smoltcp::iface::{Config as IfaceConfig, Interface, SocketHandle, SocketSet};
use smoltcp::phy::{ChecksumCapabilities, Device, DeviceCapabilities, Medium, RxToken, TxToken};
use smoltcp::socket::tcp;
use smoltcp::time::Instant;
use smoltcp::wire::{
    HardwareAddress, IpAddress, IpCidr, IpListenEndpoint, IpProtocol, Ipv4Address,
    Ipv4Packet, Ipv4Repr, Ipv6Address, Ipv6Packet, Ipv6Repr, TcpPacket, UdpPacket, UdpRepr,
};
use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, SocketAddr};
use std::os::unix::io::{FromRawFd, RawFd};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, watch};

use crate::config::TunnelConfig;
use crate::dns_proxy::forward_dns_query_over_ssh;
use crate::jni_bridge::JniBridge;
use crate::ssh_client::SshTunnelSession;
use crate::udpgw::{UdpInboundPacket, UdpOutboundPacket};

struct TunRxToken(Vec<u8>);
impl RxToken for TunRxToken {
    fn consume<R, F>(mut self, f: F) -> R
    where
        F: FnOnce(&mut [u8]) -> R,
    {
        f(&mut self.0)
    }
}

struct TunTxToken<'a>(&'a mut VecDeque<Vec<u8>>);
impl<'a> TxToken for TunTxToken<'a> {
    fn consume<R, F>(self, len: usize, f: F) -> R
    where
        F: FnOnce(&mut [u8]) -> R,
    {
        let mut buf = vec![0u8; len];
        let res = f(&mut buf);
        self.0.push_back(buf);
        res
    }
}

struct VirtualTunDevice {
    mtu: usize,
    rx_queue: VecDeque<Vec<u8>>,
    tx_queue: VecDeque<Vec<u8>>,
}

impl VirtualTunDevice {
    fn new(mtu: usize) -> Self {
        Self {
            mtu,
            rx_queue: VecDeque::new(),
            tx_queue: VecDeque::new(),
        }
    }
}

impl Device for VirtualTunDevice {
    type RxToken<'a> = TunRxToken where Self: 'a;
    type TxToken<'a> = TunTxToken<'a> where Self: 'a;

    fn receive(&mut self, _timestamp: Instant) -> Option<(Self::RxToken<'_>, Self::TxToken<'_>)> {
        let pkt = self.rx_queue.pop_front()?;
        Some((TunRxToken(pkt), TunTxToken(&mut self.tx_queue)))
    }

    fn transmit(&mut self, _timestamp: Instant) -> Option<Self::TxToken<'_>> {
        Some(TunTxToken(&mut self.tx_queue))
    }

    fn capabilities(&self) -> DeviceCapabilities {
        let mut caps = DeviceCapabilities::default();
        caps.medium = Medium::Ip;
        caps.max_transmission_unit = self.mtu;
        caps
    }
}

#[derive(Hash, Eq, PartialEq, Clone, Copy)]
struct TcpFlowKey {
    src: SocketAddr,
    dst: SocketAddr,
}

struct TcpBridgeEntry {
    handle: SocketHandle,
    from_socks_rx: mpsc::Receiver<Vec<u8>>,
    to_socks_tx: mpsc::Sender<Vec<u8>>,
    pending_to_tun: Vec<u8>,
}

pub async fn run_tun2socks(
    tun_fd: RawFd,
    cfg: TunnelConfig,
    ssh: Arc<SshTunnelSession>,
    bridge: JniBridge,
    udp_outbound_tx: mpsc::Sender<UdpOutboundPacket>,
    mut udp_inbound_rx: mpsc::Receiver<UdpInboundPacket>,
    udp_inbound_tx_for_dns: mpsc::Sender<UdpInboundPacket>,
    mut shutdown: watch::Receiver<bool>,
) -> Result<()> {
    let dup_fd = unsafe { libc::dup(tun_fd) };
    if dup_fd < 0 {
        return Err(anyhow::anyhow!("Gagal duplikasi TUN fd"));
    }
    unsafe {
        let flags = libc::fcntl(dup_fd, libc::F_GETFL);
        if flags >= 0 {
            libc::fcntl(dup_fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
    }
    let tun_file = unsafe { std::fs::File::from_raw_fd(dup_fd) };
    let mut async_tun = tokio::io::unix::AsyncFd::new(tun_file)?;

    let mut device = VirtualTunDevice::new(cfg.mtu.clamp(1280, 1500));
    let mut iface_cfg = IfaceConfig::new(HardwareAddress::Ip);
    iface_cfg.random_seed = 0x4f6e_6554_756e_6e65;
    let mut iface = Interface::new(iface_cfg, &mut device, Instant::now());
    iface.set_any_ip(true);
    iface.update_ip_addrs(|addrs| {
        let _ = addrs.push(IpCidr::new(IpAddress::v4(10, 0, 0, 2), 0));
        let _ = addrs.push(IpCidr::new(
            IpAddress::Ipv6(Ipv6Address::new(0xfd00, 1, 0, 0, 0, 0, 0, 2)),
            0,
        ));
    });
    let _ = iface
        .routes_mut()
        .add_default_ipv4_route(Ipv4Address::new(10, 0, 0, 1));
    let _ = iface
        .routes_mut()
        .add_default_ipv6_route(Ipv6Address::new(0xfd00, 1, 0, 0, 0, 0, 0, 1));

    let mut sockets = SocketSet::new(vec![]);
    let mut active_tcp: HashMap<TcpFlowKey, TcpBridgeEntry> = HashMap::new();

    let tx_bytes = Arc::new(AtomicU64::new(0));
    let rx_bytes = Arc::new(AtomicU64::new(0));
    let mut last_stats_emit = std::time::Instant::now();
    let mut pkt_buf = vec![0u8; 65535];

    bridge.log(1, "tun2socks", "Engine smoltcp tun2socks aktif");

    loop {
        if *shutdown.borrow() {
            break;
        }

        // 1. Read available IP packets from TUN fd (non-blocking)
        let mut read_any = false;
        while let Ok(n) = async_tun.try_io(tokio::io::Interest::READABLE, |f| {
            use std::io::Read;
            (&*f).read(&mut pkt_buf)
        }) {
            if n == 0 {
                break;
            }
            read_any = true;
            tx_bytes.fetch_add(n as u64, Ordering::Relaxed);
            let raw = pkt_buf[..n].to_vec();
            handle_tun_rx_packet(
                raw,
                &cfg,
                &ssh,
                &mut device,
                &mut sockets,
                &mut active_tcp,
                &udp_outbound_tx,
                &udp_inbound_tx_for_dns,
            );
        }

        // 2. Drain inbound UDP responses (UDPGW + DNS) into TUN tx_queue
        while let Ok(udp_in) = udp_inbound_rx.try_recv() {
            if let Some(ip_bytes) = build_udp_ip_packet(udp_in.src, udp_in.dst, &udp_in.payload) {
                device.tx_queue.push_back(ip_bytes);
            }
        }

        // 3. Poll smoltcp interface & pump TCP streams
        let now = Instant::now();
        iface.poll(now, &mut device, &mut sockets);
        pump_tcp_bridges(&mut sockets, &mut active_tcp);
        iface.poll(now, &mut device, &mut sockets);

        // 4. Write outbound packets from smoltcp/UDP back to TUN fd
        while let Some(out_pkt) = device.tx_queue.pop_front() {
            let len = out_pkt.len() as u64;
            let _ = async_tun.try_io(tokio::io::Interest::WRITABLE, |f| {
                use std::io::Write;
                (&*f).write(&out_pkt)
            });
            rx_bytes.fetch_add(len, Ordering::Relaxed);
        }

        // 5. Emit stats every 1s
        if last_stats_emit.elapsed() >= std::time::Duration::from_secs(1) {
            bridge.update_stats(
                tx_bytes.load(Ordering::Relaxed),
                rx_bytes.load(Ordering::Relaxed),
            );
            last_stats_emit = std::time::Instant::now();
        }

        if !read_any {
            tokio::select! {
                _ = shutdown.changed() => break,
                _ = async_tun.readable() => {}
                Some(udp_in) = udp_inbound_rx.recv() => {
                    if let Some(ip_bytes) = build_udp_ip_packet(udp_in.src, udp_in.dst, &udp_in.payload) {
                        device.tx_queue.push_back(ip_bytes);
                    }
                }
                _ = tokio::time::sleep(std::time::Duration::from_millis(8)) => {}
            }
        }
    }

    bridge.log(1, "tun2socks", "Engine smoltcp tun2socks berhenti");
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn handle_tun_rx_packet(
    raw: Vec<u8>,
    cfg: &TunnelConfig,
    ssh: &Arc<SshTunnelSession>,
    device: &mut VirtualTunDevice,
    sockets: &mut SocketSet<'static>,
    active_tcp: &mut HashMap<TcpFlowKey, TcpBridgeEntry>,
    udp_outbound_tx: &mpsc::Sender<UdpOutboundPacket>,
    udp_inbound_tx_for_dns: &mpsc::Sender<UdpInboundPacket>,
) {
    if raw.is_empty() {
        return;
    }
    let version = raw[0] >> 4;
    match version {
        4 => {
            let Ok(ip) = Ipv4Packet::new_checked(&raw) else { return };
            let src_ip = IpAddr::V4(ip.src_addr().into());
            let dst_ip = IpAddr::V4(ip.dst_addr().into());
            match ip.next_header() {
                IpProtocol::Tcp => {
                    if let Ok(tcp_pkt) = TcpPacket::new_checked(ip.payload()) {
                        let key = TcpFlowKey {
                            src: SocketAddr::new(src_ip, tcp_pkt.src_port()),
                            dst: SocketAddr::new(dst_ip, tcp_pkt.dst_port()),
                        };
                        if tcp_pkt.syn() && !tcp_pkt.ack() && !active_tcp.contains_key(&key) {
                            spawn_tcp_bridge(key, cfg.local_socks_port, sockets, active_tcp);
                        }
                    }
                    device.rx_queue.push_back(raw);
                }
                IpProtocol::Udp => {
                    if let Ok(udp_pkt) = UdpPacket::new_checked(ip.payload()) {
                        let src = SocketAddr::new(src_ip, udp_pkt.src_port());
                        let dst = SocketAddr::new(dst_ip, udp_pkt.dst_port());
                        let payload = udp_pkt.payload().to_vec();
                        dispatch_udp(src, dst, payload, cfg, ssh, udp_outbound_tx, udp_inbound_tx_for_dns);
                    }
                }
                _ => {
                    device.rx_queue.push_back(raw);
                }
            }
        }
        6 => {
            let Ok(ip) = Ipv6Packet::new_checked(&raw) else { return };
            let src_ip = IpAddr::V6(ip.src_addr().into());
            let dst_ip = IpAddr::V6(ip.dst_addr().into());
            match ip.next_header() {
                IpProtocol::Tcp => {
                    if let Ok(tcp_pkt) = TcpPacket::new_checked(ip.payload()) {
                        let key = TcpFlowKey {
                            src: SocketAddr::new(src_ip, tcp_pkt.src_port()),
                            dst: SocketAddr::new(dst_ip, tcp_pkt.dst_port()),
                        };
                        if tcp_pkt.syn() && !tcp_pkt.ack() && !active_tcp.contains_key(&key) {
                            spawn_tcp_bridge(key, cfg.local_socks_port, sockets, active_tcp);
                        }
                    }
                    device.rx_queue.push_back(raw);
                }
                IpProtocol::Udp => {
                    if let Ok(udp_pkt) = UdpPacket::new_checked(ip.payload()) {
                        let src = SocketAddr::new(src_ip, udp_pkt.src_port());
                        let dst = SocketAddr::new(dst_ip, udp_pkt.dst_port());
                        let payload = udp_pkt.payload().to_vec();
                        dispatch_udp(src, dst, payload, cfg, ssh, udp_outbound_tx, udp_inbound_tx_for_dns);
                    }
                }
                _ => {
                    device.rx_queue.push_back(raw);
                }
            }
        }
        _ => {}
    }
}

fn dispatch_udp(
    src: SocketAddr,
    dst: SocketAddr,
    payload: Vec<u8>,
    cfg: &TunnelConfig,
    ssh: &Arc<SshTunnelSession>,
    udp_outbound_tx: &mpsc::Sender<UdpOutboundPacket>,
    udp_inbound_tx_for_dns: &mpsc::Sender<UdpInboundPacket>,
) {
    if dst.port() == 53 && cfg.force_tunnel_dns {
        let ssh_ref = ssh.clone();
        let dns_server = cfg.dns_server.clone();
        let tx = udp_inbound_tx_for_dns.clone();
        tokio::spawn(async move {
            forward_dns_query_over_ssh(ssh_ref, dns_server, src, dst, payload, tx).await;
        });
    } else {
        let _ = udp_outbound_tx.try_send(UdpOutboundPacket { src, dst, payload });
    }
}

fn spawn_tcp_bridge(
    key: TcpFlowKey,
    socks_port: u16,
    sockets: &mut SocketSet<'static>,
    active_tcp: &mut HashMap<TcpFlowKey, TcpBridgeEntry>,
) {
    let rx_buf = tcp::SocketBuffer::new(vec![0u8; 65535]);
    let tx_buf = tcp::SocketBuffer::new(vec![0u8; 65535]);
    let mut sock = tcp::Socket::new(rx_buf, tx_buf);

    let listen_ep = IpListenEndpoint {
        addr: Some(ip_to_smoltcp(key.dst.ip())),
        port: key.dst.port(),
    };
    if sock.listen(listen_ep).is_err() {
        return;
    }

    let handle = sockets.add(sock);
    let (to_socks_tx, mut to_socks_rx) = mpsc::channel::<Vec<u8>>(64);
    let (from_socks_tx, from_socks_rx) = mpsc::channel::<Vec<u8>>(64);

    tokio::spawn(async move {
        let Ok(mut stream) = TcpStream::connect(("127.0.0.1", socks_port)).await else {
            return;
        };
        let _ = stream.set_nodelay(true);
        if socks5_handshake(&mut stream, key.dst).await.is_err() {
            return;
        }
        let (mut rd, mut wr) = stream.into_split();

        let writer_task = tokio::spawn(async move {
            while let Some(chunk) = to_socks_rx.recv().await {
                if wr.write_all(&chunk).await.is_err() {
                    break;
                }
            }
        });

        let mut buf = vec![0u8; 16384];
        loop {
            match rd.read(&mut buf).await {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    if from_socks_tx.send(buf[..n].to_vec()).await.is_err() {
                        break;
                    }
                }
            }
        }
        writer_task.abort();
    });

    active_tcp.insert(
        key,
        TcpBridgeEntry {
            handle,
            from_socks_rx,
            to_socks_tx,
            pending_to_tun: Vec::new(),
        },
    );
}

async fn socks5_handshake(stream: &mut TcpStream, dst: SocketAddr) -> Result<()> {
    stream.write_all(&[0x05, 0x01, 0x00]).await?;
    let mut resp = [0u8; 2];
    stream.read_exact(&mut resp).await?;

    let mut req = vec![0x05, 0x01, 0x00];
    match dst.ip() {
        IpAddr::V4(v4) => {
            req.push(0x01);
            req.extend_from_slice(&v4.octets());
        }
        IpAddr::V6(v6) => {
            req.push(0x04);
            req.extend_from_slice(&v6.octets());
        }
    }
    req.extend_from_slice(&dst.port().to_be_bytes());
    stream.write_all(&req).await?;

    let mut head = [0u8; 4];
    stream.read_exact(&mut head).await?;
    if head[1] != 0x00 {
        return Err(anyhow::anyhow!("SOCKS5 connect gagal: {}", head[1]));
    }
    match head[3] {
        0x01 => {
            let mut skip = [0u8; 6];
            stream.read_exact(&mut skip).await?;
        }
        0x04 => {
            let mut skip = [0u8; 18];
            stream.read_exact(&mut skip).await?;
        }
        0x03 => {
            let l = stream.read_u8().await? as usize;
            let mut skip = vec![0u8; l + 2];
            stream.read_exact(&mut skip).await?;
        }
        _ => {}
    }
    Ok(())
}

fn pump_tcp_bridges(
    sockets: &mut SocketSet<'static>,
    active_tcp: &mut HashMap<TcpFlowKey, TcpBridgeEntry>,
) {
    let mut dead_keys = Vec::new();
    for (key, entry) in active_tcp.iter_mut() {
        let sock = sockets.get_mut::<tcp::Socket>(entry.handle);

        if sock.can_recv() {
            let _ = sock.recv(|data| {
                if !data.is_empty() {
                    let _ = entry.to_socks_tx.try_send(data.to_vec());
                }
                (data.len(), ())
            });
        }

        if entry.pending_to_tun.is_empty() {
            while let Ok(chunk) = entry.from_socks_rx.try_recv() {
                entry.pending_to_tun.extend_from_slice(&chunk);
                if entry.pending_to_tun.len() >= 32768 {
                    break;
                }
            }
        }

        if !entry.pending_to_tun.is_empty() && sock.can_send() {
            if let Ok(sent) = sock.send_slice(&entry.pending_to_tun) {
                entry.pending_to_tun.drain(..sent);
            }
        }

        if !sock.is_open() || sock.state() == tcp::State::Closed {
            dead_keys.push(*key);
        }
    }

    for k in dead_keys {
        if let Some(entry) = active_tcp.remove(&k) {
            sockets.remove(entry.handle);
        }
    }
}

fn ip_to_smoltcp(ip: IpAddr) -> IpAddress {
    match ip {
        IpAddr::V4(v4) => IpAddress::Ipv4(v4.into()),
        IpAddr::V6(v6) => IpAddress::Ipv6(v6.into()),
    }
}

fn build_udp_ip_packet(src: SocketAddr, dst: SocketAddr, payload: &[u8]) -> Option<Vec<u8>> {
    let udp_repr = UdpRepr {
        src_port: src.port(),
        dst_port: dst.port(),
    };
    let udp_len = udp_repr.header_len() + payload.len();
    let caps = ChecksumCapabilities::default();

    match (src.ip(), dst.ip()) {
        (IpAddr::V4(s4), IpAddr::V4(d4)) => {
            let ip_repr = Ipv4Repr {
                src_addr: s4.into(),
                dst_addr: d4.into(),
                next_header: IpProtocol::Udp,
                payload_len: udp_len,
                hop_limit: 64,
            };
            let mut buf = vec![0u8; ip_repr.buffer_len() + udp_len];
            let mut ip_pkt = Ipv4Packet::new_unchecked(&mut buf);
            ip_repr.emit(&mut ip_pkt, &caps);
            let mut udp_pkt = UdpPacket::new_unchecked(ip_pkt.payload_mut());
            udp_repr.emit(
                &mut udp_pkt,
                &IpAddress::Ipv4(s4.into()),
                &IpAddress::Ipv4(d4.into()),
                payload.len(),
                |p| p.copy_from_slice(payload),
                &caps,
            );
            Some(buf)
        }
        (IpAddr::V6(s6), IpAddr::V6(d6)) => {
            let ip_repr = Ipv6Repr {
                src_addr: s6.into(),
                dst_addr: d6.into(),
                next_header: IpProtocol::Udp,
                payload_len: udp_len,
                hop_limit: 64,
            };
            let mut buf = vec![0u8; ip_repr.buffer_len() + udp_len];
            let mut ip_pkt = Ipv6Packet::new_unchecked(&mut buf);
            ip_repr.emit(&mut ip_pkt);
            let mut udp_pkt = UdpPacket::new_unchecked(ip_pkt.payload_mut());
            udp_repr.emit(
                &mut udp_pkt,
                &IpAddress::Ipv6(s6.into()),
                &IpAddress::Ipv6(d6.into()),
                payload.len(),
                |p| p.copy_from_slice(payload),
                &caps,
            );
            Some(buf)
        }
        _ => None,
    }
}
