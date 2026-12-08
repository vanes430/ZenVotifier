//! Vote payload parsing and verification: V1 RSA-encrypted text format,
//! V2 HMAC-SHA256 challenge-response, challenge generation, unit tests.

use std::collections::HashMap;

use anyhow::{anyhow, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use hmac::{Hmac, Mac};
use rand::RngCore;
use sha2::Sha256;

use super::model::ParsedVote;

type HmacSha256 = Hmac<Sha256>;

pub(crate) fn new_challenge() -> String {
    let mut bytes = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut bytes);
    bytes.iter().map(|b| format!("{:02x}", b)).collect()
}

pub(crate) fn parse_v1_text(text: &str) -> Result<ParsedVote> {
    let mut lines = text.lines();
    let opcode = lines.next().ok_or_else(|| anyhow!("empty vote payload"))?;
    if !opcode.trim().eq_ignore_ascii_case("VOTE") {
        return Err(anyhow!("invalid vote opcode"));
    }
    let service_name = lines
        .next()
        .ok_or_else(|| anyhow!("missing service name"))?
        .to_string();
    let username = lines.next().ok_or_else(|| anyhow!("missing username"))?.to_string();
    if username.chars().count() > 16 {
        return Err(anyhow!("username too long"));
    }
    let address = lines.next().ok_or_else(|| anyhow!("missing address"))?.to_string();
    let time_stamp = lines
        .next()
        .ok_or_else(|| anyhow!("missing timestamp"))?
        .trim()
        .to_string();
    Ok(ParsedVote {
        service_name,
        username,
        address,
        time_stamp,
    })
}

pub(crate) fn parse_v2(raw: &[u8], challenge: &str, tokens: &HashMap<String, String>) -> Result<ParsedVote> {
    let text = String::from_utf8_lossy(raw);
    let json_start = text
        .find('{')
        .ok_or_else(|| anyhow!("expected JSON-formatted vote payload"))?;
    let json_end = text
        .rfind('}')
        .ok_or_else(|| anyhow!("expected JSON-formatted vote payload"))?;
    if json_start > json_end {
        return Err(anyhow!("expected JSON-formatted vote payload"));
    }
    let slice = &text[json_start..=json_end];
    let outer: serde_json::Value = serde_json::from_str(slice)?;
    let outer = if let serde_json::Value::Array(arr) = &outer {
        arr.first()
            .ok_or_else(|| anyhow!("empty JSON array in vote payload"))?
            .clone()
    } else {
        outer
    };
    let payload = outer
        .get("payload")
        .and_then(|v| v.as_str())
        .ok_or_else(|| anyhow!("missing payload field"))?;
    let signature_b64 = outer
        .get("signature")
        .and_then(|v| v.as_str())
        .ok_or_else(|| anyhow!("missing signature field"))?;
    let provided_sig = B64
        .decode(signature_b64)
        .map_err(|e| anyhow!("signature is not valid Base64: {e}"))?;

    let inner: serde_json::Value = serde_json::from_str(payload)?;
    let get = |k: &str| -> Result<String> {
        inner
            .get(k)
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .ok_or_else(|| anyhow!("missing or invalid field '{k}'"))
    };
    let service_name = get("serviceName")?;
    let username = get("username")?;
    if username.chars().count() > 16 {
        return Err(anyhow!("username too long"));
    }
    let address = get("address")?;
    let get_ts = |k: &str| -> Option<String> {
        inner.get(k).and_then(|v| {
            v.as_str()
                .map(|s| s.to_string())
                .or_else(|| v.as_i64().map(|n| n.to_string()))
                .or_else(|| v.as_u64().map(|n| n.to_string()))
        })
    };
    let time_stamp = get_ts("timestamp")
        .or_else(|| get_ts("timeStamp"))
        .ok_or_else(|| anyhow!("missing or invalid field 'timestamp'"))?;
    let received_challenge = get("challenge")?;

    let token = tokens
        .get(&service_name)
        .or_else(|| tokens.get("default"))
        .ok_or_else(|| anyhow!("no token configured for service '{service_name}'"))?;

    let mut mac =
        HmacSha256::new_from_slice(token.as_bytes()).map_err(|e| anyhow!("invalid token key: {e}"))?;
    mac.update(payload.as_bytes());
    mac.verify_slice(&provided_sig)
        .map_err(|_| anyhow!("signature verification failed for service '{service_name}'"))?;

    if received_challenge.trim() != challenge.trim() {
        return Err(anyhow!("invalid challenge"));
    }

    Ok(ParsedVote {
        service_name,
        username,
        address,
        time_stamp,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use rsa::pkcs1v15::Pkcs1v15Encrypt;
    use rsa::{RsaPrivateKey, RsaPublicKey};

    #[test]
    fn v1_roundtrip() {
        let mut rng = rand::rngs::OsRng;
        let private = RsaPrivateKey::new(&mut rng, 1024).unwrap();
        let public = RsaPublicKey::from(&private);
        let plain = b"VOTE\nvotifier.bencodez.com\nsteve\n127.0.0.1\n2024-01-01 00:00:00\n";
        let encrypted = public
            .encrypt(&mut rng, Pkcs1v15Encrypt, plain)
            .unwrap();
        assert_eq!(encrypted.len(), 128);
        let decrypted = private
            .decrypt(Pkcs1v15Encrypt, &encrypted)
            .unwrap();
        let parsed = parse_v1_text(&String::from_utf8_lossy(&decrypted)).unwrap();
        assert_eq!(parsed.service_name, "votifier.bencodez.com");
        assert_eq!(parsed.username, "steve");
        assert_eq!(parsed.address, "127.0.0.1");
        assert_eq!(parsed.time_stamp, "2024-01-01 00:00:00");
    }

    fn sign(payload: &str, token: &str) -> String {
        let mut mac = HmacSha256::new_from_slice(token.as_bytes()).unwrap();
        mac.update(payload.as_bytes());
        B64.encode(mac.finalize().into_bytes())
    }

    #[test]
    fn v2_verify_ok_and_challenge_mismatch() {
        let payload = r#"{"serviceName":"svc","username":"steve","address":"127.0.0.1","timestamp":"t1","challenge":"CHAL"}"#;
        let outer = format!(
            r#"{{"payload":{},"signature":"{}"}}"#,
            serde_json::to_string(payload).unwrap(),
            sign(payload, "secret")
        );
        let mut tokens = HashMap::new();
        tokens.insert("default".to_string(), "secret".to_string());

        let parsed = parse_v2(outer.as_bytes(), "CHAL", &tokens).unwrap();
        assert_eq!(parsed.username, "steve");
        assert!(parse_v2(outer.as_bytes(), "WRONG", &tokens).is_err());
    }

    #[test]
    fn v2_bad_signature_rejected() {
        let payload = r#"{"serviceName":"svc","username":"steve","address":"127.0.0.1","timestamp":"t1","challenge":"CHAL"}"#;
        let outer = format!(
            r#"{{"payload":{},"signature":"{}"}}"#,
            serde_json::to_string(payload).unwrap(),
            sign(payload, "other-token")
        );
        let mut tokens = HashMap::new();
        tokens.insert("default".to_string(), "secret".to_string());
        assert!(parse_v2(outer.as_bytes(), "CHAL", &tokens).is_err());
    }

    #[test]
    fn challenge_is_32_hex_chars() {
        let c = new_challenge();
        assert_eq!(c.len(), 32);
        assert!(c.chars().all(|ch| ch.is_ascii_hexdigit()));
    }
}
