//! Listener settings handed over from the Java plugin via `zen_start`
//! (host, port, enableV2, enableV1, throttle settings, tokens, rsaDir).

use std::collections::HashMap;
use std::time::Duration;

#[derive(Debug, Clone)]
pub(crate) struct Config {
    pub(crate) host: String,
    pub(crate) port: u16,
    pub(crate) enable_v2: bool,
    pub(crate) enable_v1: bool,
    pub(crate) throttle_enabled: bool,
    pub(crate) throttle_failures: u32,
    pub(crate) throttle_window: Duration,
    pub(crate) throttle_duration: Duration,
    pub(crate) tokens: HashMap<String, String>,
    pub(crate) rsa_dir: String,
}
