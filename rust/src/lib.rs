//! ZenVotifier native vote host (cdylib).
//! Module map:
//! - `config`  listener settings handed over from Java
//! - `model`   parsed/serialized vote data
//! - `keys`    RSA key pair load/generate (base64 DER files)
//! - `parse`   V1 RSA and V2 HMAC vote payload parsing/verification
//! - `server`  TCP listener and per-connection handling
//! - this file FFI entry points (`zen_start` / `zen_stop`) used by the Paper plugin via FFM

mod config;
mod keys;
mod model;
mod parse;
mod server;

use std::collections::HashMap;
use std::ffi::{c_char, CStr};
use std::path::Path;
use std::time::Duration;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use config::Config;
use keys::load_or_generate_keys;
use server::VoteCallback;

struct ListenerState {
    running: Arc<AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
}

static STATE: OnceLock<Mutex<Option<ListenerState>>> = OnceLock::new();

fn state_slot() -> &'static Mutex<Option<ListenerState>> {
    STATE.get_or_init(|| Mutex::new(None))
}

fn cstr_to_string(ptr: *const c_char) -> Option<String> {
    if ptr.is_null() {
        return None;
    }
    // SAFETY: caller (Java via FFM) guarantees a valid NUL-terminated string
    // that outlives this call (arena-backed, copied here immediately).
    unsafe { CStr::from_ptr(ptr) }
        .to_str()
        .ok()
        .map(|s| s.to_string())
}

#[no_mangle]
pub extern "C" fn zen_start(
    host: *const c_char,
    port: i32,
    enable_v2: i32,
    disable_v1: i32,
    throttle_enabled: i32,
    throttle_failures: i32,
    throttle_window_secs: u64,
    throttle_duration_secs: u64,
    rsa_dir: *const c_char,
    tokens_json: *const c_char,
    on_vote: Option<VoteCallback>,
) -> i32 {
    let Some(on_vote) = on_vote else {
        eprintln!("ZenVotifier: zen_start called without vote callback");
        return -2;
    };
    let Some(host) = cstr_to_string(host) else {
        return -2;
    };
    let Some(rsa_dir) = cstr_to_string(rsa_dir) else {
        return -2;
    };
    if !(0..=65535).contains(&port) {
        return -2;
    }
    let tokens: HashMap<String, String> = match cstr_to_string(tokens_json) {
        Some(text) if !text.is_empty() => serde_json::from_str(&text).unwrap_or_default(),
        _ => HashMap::new(),
    };
    let cfg = Arc::new(Config {
        host,
        port: port as u16,
        enable_v2: enable_v2 != 0,
        enable_v1: disable_v1 == 0,
        throttle_enabled: throttle_enabled != 0,
        throttle_failures: if throttle_failures > 0 {
            throttle_failures as u32
        } else {
            20
        },
        throttle_window: Duration::from_secs(throttle_window_secs.max(1)),
        throttle_duration: Duration::from_secs(throttle_duration_secs.max(1)),
        tokens,
        rsa_dir,
    });

    let (private_key, _public_key) = match load_or_generate_keys(Path::new(&cfg.rsa_dir)) {
        Ok(keys) => keys,
        Err(e) => {
            eprintln!("ZenVotifier: failed to load RSA keys: {e:#}");
            return -3;
        }
    };
    let private_key = Arc::new(private_key);

    let mut slot = state_slot().lock().unwrap();
    if slot.is_some() {
        return -1;
    }
    let running = Arc::new(AtomicBool::new(true));
    let thread_running = Arc::clone(&running);
    let thread_cfg = Arc::clone(&cfg);
    let thread_key = Arc::clone(&private_key);
    let thread = std::thread::spawn(move || {
        let runtime = match tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
        {
            Ok(rt) => rt,
            Err(e) => {
                eprintln!("ZenVotifier: failed to build tokio runtime: {e:#}");
                return;
            }
        };
        runtime.block_on(server::accept_loop(
            thread_cfg,
            thread_key,
            on_vote,
            thread_running,
        ));
    });
    *slot = Some(ListenerState {
        running,
        thread: Some(thread),
    });
    0
}

#[no_mangle]
pub extern "C" fn zen_stop() {
    let mut slot = state_slot().lock().unwrap();
    if let Some(mut state) = slot.take() {
        state.running.store(false, Ordering::Relaxed);
        if let Some(thread) = state.thread.take() {
            let _ = thread.join();
        }
    }
}
