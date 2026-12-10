use ec0_crypto::PersistentPeerStore;
use ec0_engine::ContinuityHub;
use ec0_protocol::{route_quick_share, QuickShareDecision};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};

static ANDROID_HUB: OnceLock<Arc<ContinuityHub>> = OnceLock::new();

fn hub() -> &'static Arc<ContinuityHub> {
    ANDROID_HUB.get_or_init(|| {
        let dir = std::env::temp_dir().join("ec0-android");
        ContinuityHub::new("Android Phone", dir)
    })
}

pub fn should_auto_start_on_boot(store_dir: &std::path::Path) -> bool {
    PersistentPeerStore::new(store_dir).has_paired_peers()
}

#[cfg(target_os = "android")]
#[no_mangle]
pub fn android_main(app: android_activity::AndroidApp) {
    struct AndroidUiApp { ui: ec0_ui::Ec0AppUi }
    impl eframe::App for AndroidUiApp {
        fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
            self.ui.render(ctx);
        }
    }
    let hub_ref = hub().clone();
    let options = eframe::NativeOptions {
        android_app: Some(app),
        ..Default::default()
    };
    let _ = eframe::run_native(
        "ec0",
        options,
        Box::new(move |_cc| Ok(Box::new(AndroidUiApp { ui: ec0_ui::Ec0AppUi::new(hub_ref, true) }))),
    );
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_RustBridge_shouldAutoStartOnBoot(
    mut env: JNIEnv,
    _class: JClass,
    store_dir: JString,
) -> jboolean {
    let Ok(dir_str) = env.get_string(&store_dir) else { return JNI_FALSE };
    let path = PathBuf::from(dir_str.to_str().unwrap_or(""));
    if should_auto_start_on_boot(&path) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_RustBridge_pushClipboardToPc(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
) -> jboolean {
    let Ok(txt) = env.get_string(&text) else { return JNI_FALSE };
    if let Ok(s) = txt.to_str() {
        hub().push_clipboard_text(s, "Android");
        return JNI_TRUE;
    }
    JNI_FALSE
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_RustBridge_toggleFocusMode(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if hub().toggle_focus_mode() { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_RustBridge_routeQuickShare(
    mut env: JNIEnv,
    _class: JClass,
    is_paired: jboolean,
    shared_text: JString,
    shared_uri: JString,
) -> jstring {
    let text_opt = env
        .get_string(&shared_text)
        .ok()
        .and_then(|s| s.to_str().ok().map(|v| v.to_string()))
        .filter(|s| !s.is_empty());
    let uri_vec = env
        .get_string(&shared_uri)
        .ok()
        .and_then(|s| s.to_str().ok().map(|v| v.to_string()))
        .filter(|s| !s.is_empty())
        .map(|u| vec![u])
        .unwrap_or_default();

    let decision = route_quick_share(is_paired != 0, text_opt.as_deref(), &uri_vec);
    let label = match decision {
        QuickShareDecision::HandoffUrl(url) => {
            hub().set_handoff_url(url, "Shared from Android");
            "HANDOFF_URL"
        }
        QuickShareDecision::ClipboardText(txt) => {
            hub().push_clipboard_text(txt, "Android Quick Share");
            "CLIPBOARD_TEXT"
        }
        QuickShareDecision::FileTransfer { uris } => {
            hub().enqueue_file_transfer(format!("{} shared file(s)", uris.len()), 4_096_000);
            "FILE_TRANSFER"
        }
        QuickShareDecision::OpenPairingUi => "OPEN_PAIRING",
    };

    env.new_string(label).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_RustBridge_getStatusJson(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let json = serde_json::to_string(&hub().snapshot()).unwrap_or_else(|_| "{}".into());
    env.new_string(json).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ec0_crypto::PinnedPeer;

    #[test]
    fn boot_policy_stays_silent_until_peer_paired() {
        let dir = std::env::temp_dir().join("ec0-android-boot-test");
        let _ = std::fs::remove_dir_all(&dir);
        assert!(!should_auto_start_on_boot(&dir));
        let store = PersistentPeerStore::new(&dir);
        store
            .save_peers(&[PinnedPeer {
                device_id: "pc-1".into(),
                alias: "Arch Linux".into(),
                platform: "linux".into(),
                ed25519_pub_b64: "AAAA".into(),
                safety_number: "1234 5678 9012 3456".into(),
                last_host: Some("192.168.1.10".into()),
                last_port: 53318,
                paired_at_ms: 1,
                pq_verified: true,
            }])
            .unwrap();
        assert!(should_auto_start_on_boot(&dir));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
