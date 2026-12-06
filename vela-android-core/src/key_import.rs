use std::fmt;

use russh::keys::ssh_key::{PrivateKey, private::Ed25519Keypair};

#[derive(uniffi::Record)]
pub struct ParsedEd25519Key {
    pub seed: Vec<u8>,
    pub public_key: Vec<u8>,
    pub comment: String,
}

impl fmt::Debug for ParsedEd25519Key {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        // Even a user-supplied comment could contain sensitive text.
        f.debug_struct("ParsedEd25519Key").finish_non_exhaustive()
    }
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum ImportError {
    #[error("Passphrase-protected keys cannot be imported")]
    Encrypted,
    #[error("Only Ed25519 keys can be imported")]
    UnsupportedKeyType,
    #[error("Invalid OpenSSH private key")]
    InvalidKey,
}

/// Parses only OpenSSH private-key text. The caller must wipe the returned seed after import.
#[uniffi::export]
pub fn parse_openssh_ed25519(text: String) -> Result<ParsedEd25519Key, ImportError> {
    let key = PrivateKey::from_openssh(text.trim()).map_err(|_| ImportError::InvalidKey)?;
    if key.is_encrypted() {
        return Err(ImportError::Encrypted);
    }
    let keypair = key
        .key_data()
        .ed25519()
        .ok_or(ImportError::UnsupportedKeyType)?;
    // Do not trust either stored public-key copy: derive it from the private seed.
    let derived = Ed25519Keypair::from_seed(keypair.private.as_ref());
    if derived.public != keypair.public {
        return Err(ImportError::InvalidKey);
    }
    Ok(ParsedEd25519Key {
        seed: keypair.private.as_ref().to_vec(),
        public_key: keypair.public.as_ref().to_vec(),
        comment: key.comment().to_string(),
    })
}

#[cfg(test)]
mod tests {
    use russh::keys::ssh_key::{LineEnding, PrivateKey, private::Ed25519Keypair};

    use super::{ImportError, parse_openssh_ed25519};

    const VALID: &str = include_str!("../tests/fixtures/ed25519");

    #[test]
    fn valid_key_round_trips_seed_public_key_and_comment() {
        let parsed = parse_openssh_ed25519(VALID.into()).expect("valid test-only key");
        let original = PrivateKey::from_openssh(VALID).expect("valid test-only key");
        let keypair = original.key_data().ed25519().expect("Ed25519 fixture");
        assert!(parsed.seed.as_slice() == keypair.private.as_ref());
        assert_eq!(parsed.public_key.as_slice(), keypair.public.0.as_slice());
        assert_eq!(parsed.comment, "vela-test-only");
        assert_eq!(format!("{parsed:?}"), "ParsedEd25519Key { .. }");
    }

    #[test]
    fn encrypted_key_is_rejected_without_decryption() {
        assert!(matches!(
            parse_openssh_ed25519(include_str!("../tests/fixtures/ed25519_encrypted").into()),
            Err(ImportError::Encrypted)
        ));
    }

    #[test]
    fn rsa_key_is_not_supported() {
        assert!(matches!(
            parse_openssh_ed25519(include_str!("../tests/fixtures/rsa").into()),
            Err(ImportError::UnsupportedKeyType)
        ));
    }

    #[test]
    fn garbage_and_public_keys_are_invalid() {
        for text in ["garbage", include_str!("../tests/fixtures/ed25519.pub")] {
            assert!(matches!(
                parse_openssh_ed25519(text.into()),
                Err(ImportError::InvalidKey)
            ));
        }
    }

    #[test]
    fn mismatched_public_key_and_seed_are_invalid() {
        let mut keypair = Ed25519Keypair::from_seed(&[7; 32]);
        keypair.public = Ed25519Keypair::from_seed(&[8; 32]).public;
        let key = PrivateKey::new(keypair.into(), "test-only mismatch")
            .expect("encoding does not validate the seed");
        let text = key.to_openssh(LineEnding::LF).expect("OpenSSH encoding");
        assert!(matches!(
            parse_openssh_ed25519(text.to_string()),
            Err(ImportError::InvalidKey)
        ));
    }
}
