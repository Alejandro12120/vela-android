use std::path::Path;

use russh::keys::{HashAlg, PublicKey, known_hosts};
use tokio::sync::Mutex;

use crate::{ConnectError, ConnectTarget, HostKeyPrompt};

// Serialize lookup, user decision and append, including concurrent connections/rekeys.
static HOST_KEYS: Mutex<()> = Mutex::const_new(());

pub(crate) fn fingerprint(key: &PublicKey) -> String {
    key.fingerprint(HashAlg::Sha256).to_string()
}

fn file_error() -> ConnectError {
    ConnectError::Protocol {
        message: "Could not read or persist the app's known_hosts file".into(),
    }
}

fn lookup(path: &Path, host: &str, port: u16, key: &PublicKey) -> Result<bool, ConnectError> {
    // russh's helper treats every File::open failure as an absent file. Fail closed
    // on permission/read errors, and only treat NotFound as a first connection.
    match std::fs::read(path) {
        Ok(_) => {}
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(_) => return Err(file_error()),
    }
    let recorded = known_hosts::known_host_keys_path(host, port, path).map_err(|_| file_error())?;
    if recorded.is_empty() {
        return Ok(false);
    }
    // Compare key data (not comments). A switch of algorithm is also a changed key;
    // check_known_hosts_path alone would instead offer TOFU for the new algorithm.
    if recorded
        .iter()
        .all(|(_, old)| old.key_data() == key.key_data())
    {
        Ok(true)
    } else {
        Err(ConnectError::HostKeyChanged {
            fingerprint: fingerprint(key),
        })
    }
}

fn learn(path: &Path, host: &str, port: u16, key: &PublicKey) -> Result<(), ConnectError> {
    known_hosts::learn_known_hosts_path(host, port, key, path).map_err(|_| file_error())?;
    // The upstream helper flushes its BufWriter on drop (which discards flush errors).
    // Read back the complete key and sync the file before reporting trust as persisted.
    if !lookup(path, host, port, key)? {
        return Err(file_error());
    }
    std::fs::File::open(path)
        .and_then(|file| file.sync_all())
        .map_err(|_| file_error())
}

pub(crate) async fn check(
    target: &ConnectTarget,
    key: PublicKey,
    prompt: &dyn HostKeyPrompt,
) -> Result<bool, ConnectError> {
    let _guard = HOST_KEYS.lock().await;
    let path = target.known_hosts_path.clone();
    let host = target.host.clone();
    let port = target.port;
    let candidate = key.clone();
    let known =
        tokio::task::spawn_blocking(move || lookup(Path::new(&path), &host, port, &candidate))
            .await
            .map_err(|_| file_error())??;
    if known {
        return Ok(true);
    }
    if !prompt
        .trust_new_host(
            target.host.clone(),
            port,
            key.algorithm().to_string(),
            fingerprint(&key),
        )
        .await
    {
        return Err(ConnectError::HostKeyRejected);
    }
    let path = target.known_hosts_path.clone();
    let host = target.host.clone();
    tokio::task::spawn_blocking(move || learn(Path::new(&path), &host, port, &key))
        .await
        .map_err(|_| file_error())??;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key() -> PublicKey {
        PublicKey::from_openssh(
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINdamAGCsQq31Uv+08lkBzoO4XLz2qYjJa8CGmj3B1Ea",
        )
        .unwrap()
    }

    #[test]
    fn sha256_fingerprint_is_openssh_without_padding() {
        let fingerprint = fingerprint(&key());
        assert!(fingerprint.starts_with("SHA256:"));
        assert_eq!(fingerprint.len(), 50);
        assert!(!fingerprint.contains('='));
    }

    #[test]
    fn lookup_append_and_changed_keys_on_both_port_formats() {
        for port in [22, 2222] {
            let directory = tempfile::tempdir().unwrap();
            let path = directory.path().join("known_hosts");
            let key = key();
            assert!(!lookup(&path, "example.test", port, &key).unwrap());
            learn(&path, "example.test", port, &key).unwrap();
            assert!(lookup(&path, "example.test", port, &key).unwrap());
            let text = std::fs::read_to_string(&path).unwrap();
            let prefix = if port == 22 {
                "example.test ssh-ed25519"
            } else {
                "[example.test]:2222 ssh-ed25519"
            };
            assert!(text.trim().starts_with(prefix));
            assert!(!lookup(&path, "other.test", port, &key).unwrap());
            let changed = russh::keys::PrivateKey::random(
                &mut russh::keys::key::safe_rng(),
                russh::keys::Algorithm::Ed25519,
            )
            .unwrap();
            assert!(matches!(
                lookup(&path, "example.test", port, changed.public_key()),
                Err(ConnectError::HostKeyChanged { .. })
            ));
            let other_algorithm = russh::keys::PrivateKey::random(
                &mut russh::keys::key::safe_rng(),
                russh::keys::Algorithm::Ecdsa {
                    curve: russh::keys::EcdsaCurve::NistP256,
                },
            )
            .unwrap();
            assert!(matches!(
                lookup(&path, "example.test", port, other_algorithm.public_key()),
                Err(ConnectError::HostKeyChanged { .. })
            ));
            assert_eq!(text, std::fs::read_to_string(path).unwrap());
        }
    }

    #[test]
    fn unreadable_known_hosts_is_an_error() {
        let directory = tempfile::tempdir().unwrap();
        assert!(lookup(directory.path(), "host", 22, &key()).is_err());
    }
}
