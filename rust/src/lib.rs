mod config;
mod dns_proxy;
mod jni_bridge;
mod socks5;
mod ssh_client;
mod transport;
mod tun2socks;
mod udpgw;

use jni::objects::{JClass, JObject, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use once_cell::sync::OnceCell;
use std::os::unix::io::RawFd;
use std::sync::{Arc, Mutex};
use tokio::runtime::Runtime;
use tokio::sync::{mpsc, watch};

use crate::config::TunnelConfig;
use crate::jni_bridge::JniBridge;
use crate::socks5::run_socks5_server;
use crate::ssh_client::SshTunnelSession;
use crate::transport::establish_transport;
use crate::tun2socks::run_tun2socks;
use crate::udpgw::run_udpgw_relay;

static RUNTIME: OnceCell<Runtime> = OnceCell::new();
static ACTIVE_SESSION: OnceCell<Mutex<Option<ActiveTunnelHandle>>> = OnceCell::new();

struct ActiveTunnelHandle {
    shutdown_tx: watch::Sender<bool>,
    task_handle: tokio::task::JoinHandle<()>,
}

fn get_runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("Gagal membuat Tokio runtime")
    })
}

fn session_lock() -> &'static Mutex<Option<ActiveTunnelHandle>> {
    ACTIVE_SESSION.get_or_init(|| Mutex::new(None))
}

fn stop_existing_session() {
    if let Ok(mut guard) = session_lock().lock() {
        if let Some(active) = guard.take() {
            let _ = active.shutdown_tx.send(true);
            active.task_handle.abort();
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_onetunnel_app_nativebridge_NativeTunnelBridge_nativeStartTunnel(
    mut env: JNIEnv,
    _class: JClass,
    tun_fd: jint,
    config_json: JString,
    protect_callback: JObject,
    event_callback: JObject,
) -> jint {
    stop_existing_session();

    let Ok(jvm) = env.get_java_vm() else {
        return -1;
    };
    let Ok(cfg_str) = env.get_string(&config_json) else {
        return -2;
    };
    let cfg_rust: String = cfg_str.into();
    let Ok(cfg) = serde_json::from_str::<TunnelConfig>(&cfg_rust) else {
        return -3;
    };

    let Ok(protect_ref) = env.new_global_ref(protect_callback) else {
        return -4;
    };
    let Ok(event_ref) = env.new_global_ref(event_callback) else {
        return -5;
    };

    let bridge = JniBridge::new(jvm, protect_ref, event_ref);
    let rt = get_runtime();

    let init_result = rt.block_on(async {
        let stream = establish_transport(&cfg, &bridge).await?;
        let ssh = Arc::new(SshTunnelSession::connect(&cfg, stream, &bridge).await?);
        Ok::<Arc<SshTunnelSession>, anyhow::Error>(ssh)
    });

    let ssh = match init_result {
        Ok(s) => s,
        Err(e) => {
            bridge.log(3, "RustCore", &format!("Koneksi gagal: {e:#}"));
            return -10;
        }
    };

    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let (udp_out_tx, udp_out_rx) = mpsc::channel(256);
    let (udp_in_tx, udp_in_rx) = mpsc::channel(256);

    let cfg_socks = cfg.clone();
    let cfg_udpgw = cfg.clone();
    let ssh_socks = ssh.clone();
    let ssh_udpgw = ssh.clone();
    let ssh_tun = ssh.clone();
    let bridge_socks = bridge.clone();
    let bridge_udpgw = bridge.clone();
    let bridge_tun = bridge.clone();
    let bridge_main = bridge.clone();

    let rx_socks = shutdown_rx.clone();
    let rx_udpgw = shutdown_rx.clone();
    let rx_tun = shutdown_rx.clone();

    let task_handle = rt.spawn(async move {
        let socks_task = tokio::spawn(async move {
            if let Err(e) = run_socks5_server(cfg_socks.local_socks_port, ssh_socks, bridge_socks.clone(), rx_socks).await {
                bridge_socks.log(3, "SOCKS5", &format!("SOCKS5 berhenti: {e}"));
            }
        });

        let udp_in_tx_dns = udp_in_tx.clone();
        let udpgw_task = tokio::spawn(async move {
            run_udpgw_relay(cfg_udpgw.udpgw_port, ssh_udpgw, bridge_udpgw, udp_out_rx, udp_in_tx, rx_udpgw).await;
        });

        let tun_res = run_tun2socks(
            tun_fd as RawFd,
            cfg,
            ssh_tun,
            bridge_tun,
            udp_out_tx,
            udp_in_rx,
            udp_in_tx_dns,
            rx_tun,
        )
        .await;

        socks_task.abort();
        udpgw_task.abort();
        ssh.disconnect().await;

        if let Err(e) = tun_res {
            bridge_main.notify_stopped(Some(&format!("{e:#}")));
        }
    });

    if let Ok(mut guard) = session_lock().lock() {
        *guard = Some(ActiveTunnelHandle {
            shutdown_tx,
            task_handle,
        });
    }

    0
}

#[no_mangle]
pub extern "system" fn Java_com_onetunnel_app_nativebridge_NativeTunnelBridge_nativeStopTunnel(
    _env: JNIEnv,
    _class: JClass,
) {
    stop_existing_session();
}

#[no_mangle]
pub extern "system" fn Java_com_onetunnel_app_nativebridge_NativeTunnelBridge_nativeIsRunning(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    let running = session_lock()
        .lock()
        .map(|g| g.is_some())
        .unwrap_or(false);
    if running {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_onetunnel_app_nativebridge_NativeTunnelBridge_nativeGetVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    env.new_string("onetunnel-core/1.0.0")
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
