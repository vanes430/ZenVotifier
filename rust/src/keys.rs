//! RSA key pair persistence: loads `<rsaDir>/private.key` +
//! `<rsaDir>/public.key` (base64 DER), generating them on first run.

use std::path::Path;

use anyhow::{Context, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use rsa::pkcs8::{DecodePrivateKey, DecodePublicKey, EncodePrivateKey, EncodePublicKey};
use rsa::{RsaPrivateKey, RsaPublicKey};

pub(crate) fn load_or_generate_keys(dir: &Path) -> Result<(RsaPrivateKey, RsaPublicKey)> {
    std::fs::create_dir_all(dir)
        .with_context(|| format!("create rsa directory {}", dir.display()))?;
    let pub_path = dir.join("public.key");
    let priv_path = dir.join("private.key");
    if pub_path.exists() && priv_path.exists() {
        let pub_der = B64
            .decode(std::fs::read_to_string(&pub_path)?.trim())
            .context("decode public.key (expected base64 DER)")?;
        let priv_der = B64
            .decode(std::fs::read_to_string(&priv_path)?.trim())
            .context("decode private.key (expected base64 DER)")?;
        let public = RsaPublicKey::from_public_key_der(&pub_der)
            .context("parse public.key (X.509 SubjectPublicKeyInfo)")?;
        let private = RsaPrivateKey::from_pkcs8_der(&priv_der)
            .context("parse private.key (PKCS#8)")?;
        println!("ZenVotifier: loaded RSA keys from {}", dir.display());
        return Ok((private, public));
    }

    let mut rng = rand::rngs::OsRng;
    let private = RsaPrivateKey::new(&mut rng, 2048).context("generate RSA key pair")?;
    let public = RsaPublicKey::from(&private);
    std::fs::write(
        &pub_path,
        B64.encode(public.to_public_key_der()?.as_bytes()),
    )?;
    std::fs::write(
        &priv_path,
        B64.encode(private.to_pkcs8_der()?.as_bytes()),
    )?;
    println!(
        "ZenVotifier: generated new RSA key pair in {} (copy public.key contents into your voting site)",
        dir.display()
    );
    Ok((private, public))
}
