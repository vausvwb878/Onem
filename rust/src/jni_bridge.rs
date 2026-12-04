use jni::objects::{GlobalRef, JValue};
use jni::JavaVM;
use std::os::unix::io::RawFd;
use std::sync::Arc;

#[derive(Clone)]
pub struct JniBridge {
    jvm: Arc<JavaVM>,
    protect_cb: Arc<GlobalRef>,
    event_cb: Arc<GlobalRef>,
}

impl JniBridge {
    pub fn new(jvm: JavaVM, protect_cb: GlobalRef, event_cb: GlobalRef) -> Self {
        Self {
            jvm: Arc::new(jvm),
            protect_cb: Arc::new(protect_cb),
            event_cb: Arc::new(event_cb),
        }
    }

    pub fn protect_socket(&self, fd: RawFd) -> bool {
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return false;
        };
        let result = env.call_method(
            self.protect_cb.as_obj(),
            "protectSocket",
            "(I)Z",
            &[JValue::Int(fd as i32)],
        );
        match result {
            Ok(val) => val.z().unwrap_or(false),
            Err(_) => {
                let _ = env.exception_clear();
                false
            }
        }
    }

    pub fn log(&self, level: i32, tag: &str, msg: &str) {
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return;
        };
        let Ok(j_tag) = env.new_string(tag) else {
            return;
        };
        let Ok(j_msg) = env.new_string(msg) else {
            return;
        };
        let res = env.call_method(
            self.event_cb.as_obj(),
            "onNativeLog",
            "(ILjava/lang/String;Ljava/lang/String;)V",
            &[
                JValue::Int(level),
                JValue::Object(&j_tag),
                JValue::Object(&j_msg),
            ],
        );
        if res.is_err() {
            let _ = env.exception_clear();
        }
    }

    pub fn update_stats(&self, tx_bytes: u64, rx_bytes: u64) {
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return;
        };
        let res = env.call_method(
            self.event_cb.as_obj(),
            "onStatsUpdate",
            "(JJ)V",
            &[JValue::Long(tx_bytes as i64), JValue::Long(rx_bytes as i64)],
        );
        if res.is_err() {
            let _ = env.exception_clear();
        }
    }

    pub fn notify_stopped(&self, reason: Option<&str>) {
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return;
        };
        let j_reason = match reason {
            Some(r) => match env.new_string(r) {
                Ok(s) => s,
                Err(_) => return,
            },
            None => return,
        };
        let res = env.call_method(
            self.event_cb.as_obj(),
            "onTunnelStopped",
            "(Ljava/lang/String;)V",
            &[JValue::Object(&j_reason)],
        );
        if res.is_err() {
            let _ = env.exception_clear();
        }
    }
}
