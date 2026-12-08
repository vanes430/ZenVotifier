//! TCP listener and per-connection handling: accept loop, VOTIFIER 2
//! greeting, V1/V2 payload reads, verification timing log, dispatch
//! of verified votes to the Java callback.

use std::collections::HashMap;
use std::ffi::{c_char, CString};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use anyhow::{anyhow, Context, Result};
use rsa::pkcs1v15::Pkcs1v15Encrypt;
use rsa::RsaPrivateKey;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Semaphore;
use tokio::time::timeout;

use super::config::Config;
use super::model::VoteOut;
use super::parse::{new_challenge, parse_v1_text, parse_v2};

pub(crate) type VoteCallback = extern "C" fn(*const c_char);

/// Hard cap on simultaneously handled connections (loadshed beyond this).
const MAX_CONNECTIONS: usize = 64;
/// Largest accepted V2 payload; real envelopes are a few hundred bytes.
const MAX_V2_PAYLOAD: usize = 8192;

struct IpThrottle {
    window_start: Instant,
    failures: u32,
    banned_until: Option<Instant>,
}

type IpThrottleMap = Arc<Mutex<HashMap<String, IpThrottle>>>;

fn is_banned(throttle: &IpThrottleMap, ip: &str) -> bool {
    let mut map = throttle.lock().unwrap();
    let now = Instant::now();
    match map.get_mut(ip) {
        Some(state) => {
            if let Some(until) = state.banned_until {
                if until > now {
                    return true;
                }
                state.banned_until = None;
                state.failures = 0;
                state.window_start = now;
            }
            false
        }
        None => false,
    }
}

/// Records one invalid vote. Returns true when this IP just got throttled.
fn record_failure(throttle: &IpThrottleMap, ip: &str, cfg: &Config) -> bool {
    if !cfg.throttle_enabled {
        return false;
    }
    let now = Instant::now();
    let mut map = throttle.lock().unwrap();
    if map.len() > 10_000 {
        map.retain(|_, s| {
            s.banned_until.is_some_and(|until| until > now)
                || now.duration_since(s.window_start) <= cfg.throttle_window
        });
    }
    let state = map.entry(ip.to_string()).or_insert(IpThrottle {
        window_start: now,
        failures: 0,
        banned_until: None,
    });
    if state.banned_until.is_some_and(|until| until > now) {
        return false;
    }
    if now.duration_since(state.window_start) > cfg.throttle_window {
        state.window_start = now;
        state.failures = 0;
    }
    state.failures += 1;
    if state.failures >= cfg.throttle_failures {
        state.banned_until = Some(now + cfg.throttle_duration);
        state.failures = 0;
        state.window_start = now;
        return true;
    }
    false
}

fn log_rejected(remote_ip: &str, message: &str) {
    static LAST_LOG: std::sync::OnceLock<Mutex<(Instant, u32)>> = std::sync::OnceLock::new();
    let slot = LAST_LOG.get_or_init(|| Mutex::new((Instant::now() - Duration::from_secs(10), 0)));
    let mut state = slot.lock().unwrap();
    let now = Instant::now();
    if now.duration_since(state.0) >= Duration::from_secs(2) {
        let suppressed = state.1;
        state.0 = now;
        state.1 = 0;
        if suppressed > 0 {
            eprintln!(
                "ZenVotifier: vote from {remote_ip} rejected: {message} (+{suppressed} more suppressed)"
            );
        } else {
            eprintln!("ZenVotifier: vote from {remote_ip} rejected: {message}");
        }
    } else {
        state.1 += 1;
    }
}

pub(crate) async fn accept_loop(
    cfg: Arc<Config>,
    private_key: Arc<RsaPrivateKey>,
    on_vote: VoteCallback,
    running: Arc<AtomicBool>,
) {
    let listener = match TcpListener::bind((cfg.host.as_str(), cfg.port)).await {
        Ok(l) => l,
        Err(e) => {
            eprintln!("ZenVotifier: failed to bind {}:{}: {e:#}", cfg.host, cfg.port);
            return;
        }
    };
    println!(
        "ZenVotifier: listening on {}:{} (enableV2={})",
        cfg.host, cfg.port, cfg.enable_v2
    );
    let permits = Arc::new(Semaphore::new(MAX_CONNECTIONS));
    let throttle: IpThrottleMap = Arc::new(Mutex::new(HashMap::new()));
    while running.load(Ordering::Relaxed) {
        match timeout(Duration::from_millis(200), listener.accept()).await {
            Ok(Ok((socket, peer))) => {
                let remote_ip = peer.ip().to_string();
                if cfg.throttle_enabled && is_banned(&throttle, &remote_ip) {
                    drop(socket);
                    continue;
                }
                let permit = match Arc::clone(&permits).try_acquire_owned() {
                    Ok(p) => p,
                    Err(_) => {
                        drop(socket);
                        continue;
                    }
                };
                let cfg = Arc::clone(&cfg);
                let private_key = Arc::clone(&private_key);
                let throttle = Arc::clone(&throttle);
                tokio::spawn(async move {
                    let _permit = permit;
                    handle_client(socket, cfg, private_key, on_vote, throttle).await;
                });
            }
            Ok(Err(e)) => {
                eprintln!("ZenVotifier: accept error: {e:#}");
            }
            Err(_) => {}
        }
    }
    println!("ZenVotifier: listener stopped");
}

async fn handle_client(
    mut stream: TcpStream,
    cfg: Arc<Config>,
    private_key: Arc<RsaPrivateKey>,
    on_vote: VoteCallback,
    throttle: IpThrottleMap,
) {
    let remote_ip = stream
        .peer_addr()
        .map(|a| a.ip().to_string())
        .unwrap_or_else(|_| "unknown".to_string());
    let _ = stream.set_nodelay(true);
    let outcome = timeout(
        Duration::from_secs(5),
        handle_inner(&mut stream, &cfg, &private_key, remote_ip.clone(), on_vote),
    )
    .await;
    let failed = match &outcome {
        Ok(Ok(())) => false,
        Ok(Err(e)) => {
            log_rejected(&remote_ip, &format!("{e:#}"));
            true
        }
        Err(_) => {
            log_rejected(&remote_ip, "timed out");
            true
        }
    };
    if failed && record_failure(&throttle, &remote_ip, &cfg) {
        eprintln!(
            "ZenVotifier: throttling {remote_ip} for {}s after {} invalid votes within {}s",
            cfg.throttle_duration.as_secs(),
            cfg.throttle_failures,
            cfg.throttle_window.as_secs()
        );
    }
}

async fn handle_inner(
    stream: &mut TcpStream,
    cfg: &Config,
    private_key: &RsaPrivateKey,
    remote_ip: String,
    on_vote: VoteCallback,
) -> Result<()> {
    let challenge = if cfg.enable_v2 {
        let c = new_challenge();
        stream.write_all(format!("VOTIFIER 2 {c}\n").as_bytes()).await?;
        c
    } else {
        stream.write_all(b"VOTIFIER 1\n").await?;
        String::new()
    };
    stream.flush().await?;

    // Distinguish the protocol from the payload itself, not just the config:
    // a leading '{' or the 0x733A magic means V2 JSON, anything else is a
    // 256-byte RSA-encrypted V1 block.
    let mut peek_buf = [0u8; 2];
    let mut peeked = 0usize;
    while peeked < peek_buf.len() {
        match timeout(
            Duration::from_secs(5),
            stream.peek(&mut peek_buf[peeked..]),
        )
        .await
        {
            Ok(Ok(0)) => break,
            Ok(Ok(n)) => {
                peeked += n;
                if peek_buf[0] == b'{' {
                    break;
                }
            }
            Ok(Err(e)) => return Err(e.into()),
            Err(_) => return Err(anyhow!("timed out waiting for vote payload")),
        }
    }
    let is_v2 = peeked >= 1
        && (peek_buf[0] == b'{' || (peeked >= 2 && peek_buf[0] == 0x73 && peek_buf[1] == 0x3A));

    let (parsed, process_us) = if is_v2 {
        let raw = read_v2_raw(stream).await?;
        let started = std::time::Instant::now();
        let parsed = parse_v2(&raw, &challenge, &cfg.tokens)?;
        (parsed, started.elapsed().as_micros() as u64)
    } else {
        if !cfg.enable_v1 {
            return Err(anyhow!("V1 votes are disabled by configuration"));
        }
        let mut buf = [0u8; 256];
        timeout(Duration::from_secs(5), stream.read_exact(&mut buf))
            .await
            .map_err(|_| anyhow!("timed out reading V1 payload"))??;
        let started = std::time::Instant::now();
        let decrypted = private_key
            .decrypt(Pkcs1v15Encrypt, &buf)
            .map_err(|e| anyhow!("RSA decryption failed: {e}"))?;
        let parsed = parse_v1_text(&String::from_utf8_lossy(&decrypted))?;
        (parsed, started.elapsed().as_micros() as u64)
    };

    let process_ms = (process_us as f64 / 1000.0).max(0.01);
    println!(
        "ZenVotifier: vote verified in {:.2}ms service={} user={} from {}",
        process_ms, parsed.service_name, parsed.username, remote_ip
    );

    if parsed.time_stamp.eq_ignore_ascii_case("TestVote") {
        println!("ZenVotifier: test vote received from {remote_ip}");
        stream.write_all(b"{\"status\":\"ok\"}\r\n").await?;
        return Ok(());
    }

    let vote = VoteOut {
        service_name: parsed.service_name,
        username: parsed.username,
        address: parsed.address,
        time_stamp: parsed.time_stamp,
        source_address: remote_ip.clone(),
        process_us,
    };
    println!(
        "ZenVotifier: vote received service={} user={} from {}",
        vote.service_name, vote.username, remote_ip
    );
    let json = serde_json::to_string(&vote)?;
    let cstr = CString::new(json).context("vote JSON contains NUL byte")?;
    on_vote(cstr.as_ptr());
    stream.write_all(b"{\"status\":\"ok\"}\r\n").await?;
    Ok(())
}

async fn read_v2_raw(stream: &mut TcpStream) -> Result<Vec<u8>> {
    let mut data = Vec::new();
    let mut buf = [0u8; 4096];
    loop {
        match timeout(Duration::from_millis(250), stream.read(&mut buf)).await {
            Ok(Ok(0)) => break,
            Ok(Ok(n)) => {
                data.extend_from_slice(&buf[..n]);
                if data.len() > MAX_V2_PAYLOAD {
                    return Err(anyhow!("V2 payload too large (max {MAX_V2_PAYLOAD} bytes)"));
                }
            }
            Ok(Err(e)) => return Err(e.into()),
            Err(_) => {
                if data.is_empty() {
                    return Err(anyhow!("timed out reading vote payload"));
                }
                break;
            }
        }
    }
    Ok(data)
}
