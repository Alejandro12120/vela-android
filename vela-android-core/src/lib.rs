uniffi::setup_scaffolding!();

mod connection;
mod host_keys;
mod key_import;
mod permissions;
mod terminal;
mod transfers;

pub use connection::{Connection, connect, connect_with_password, self_test_signer};
pub use key_import::{ImportError, ParsedEd25519Key, parse_openssh_ed25519};
pub use permissions::{ChmodJob, ChmodOutcome, ChmodScope};
pub use terminal::{
    Terminal, TerminalColors, TerminalCursor, TerminalCursorShape, TerminalError, TerminalFrame,
    TerminalKey, TerminalModifiers, TerminalRow, TerminalRun, TerminalSelectionKind,
    TerminalUpdate,
};
pub use transfers::{
    ConflictChoice, ConflictError, ConflictItemKind, TransferEvent, TransferItemKind, TransferJob,
    TransferLeftovers, TransferStatus,
};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum SignerError {
    #[error("{reason}")]
    Failed { reason: String },
}

impl From<uniffi::UnexpectedUniFFICallbackError> for SignerError {
    fn from(_: uniffi::UnexpectedUniFFICallbackError) -> Self {
        Self::Failed {
            reason: "The key signer failed".into(),
        }
    }
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum ConnectError {
    #[error("The host key was rejected")]
    HostKeyRejected,
    #[error("The host key changed: {fingerprint}")]
    HostKeyChanged { fingerprint: String },
    #[error("SSH authentication failed")]
    AuthFailed,
    #[error("Authentication was cancelled")]
    AuthCancelled,
    #[error("Network: {message}")]
    Network { message: String },
    #[error("SSH protocol: {message}")]
    Protocol { message: String },
    #[error("SFTP: {message}")]
    Sftp { message: String },
    #[error("The remote path no longer exists")]
    RemotePathMissing,
    #[error("Upload sources must be existing absolute local files or directories")]
    InvalidUploadSource,
    #[error("Enter a valid absolute remote path")]
    InvalidRemotePath,
    #[error("Enter a valid remote name")]
    InvalidName,
    #[error("An item with that name already exists")]
    AlreadyExists,
    #[error("The remote root and home directory cannot be deleted or moved")]
    ProtectedPath,
    #[error("Cannot move an item into itself or one of its subfolders")]
    InvalidMoveDestination,
    #[error("Choose at least one permission to change")]
    InvalidPermissions,
    #[error("The item is now a folder; confirm recursive deletion first")]
    DirectoryConfirmationRequired,
    #[error("Signer: {message}")]
    Signer { message: String },
}

impl From<russh::Error> for ConnectError {
    fn from(error: russh::Error) -> Self {
        match error {
            russh::Error::IO(_) => Self::Network {
                message: "SSH transport failed".into(),
            },
            _ => Self::Protocol {
                message: "SSH negotiation or channel operation failed".into(),
            },
        }
    }
}

impl From<russh::SendError> for ConnectError {
    fn from(_: russh::SendError) -> Self {
        Self::Network {
            message: "SSH connection closed".into(),
        }
    }
}

#[uniffi::export(rust, foreign)]
#[allow(clippy::double_must_use)]
#[async_trait::async_trait]
pub trait KeySigner: Send + Sync {
    fn public_key(&self) -> String;
    /// Returns the raw 64-byte Ed25519 signature, never private key material.
    async fn sign(&self, data: Vec<u8>) -> Result<Vec<u8>, SignerError>;
}

#[uniffi::export(rust, foreign)]
#[allow(clippy::double_must_use)]
#[async_trait::async_trait]
pub trait HostKeyPrompt: Send + Sync {
    async fn trust_new_host(
        &self,
        host: String,
        port: u16,
        algorithm: String,
        fingerprint_sha256: String,
    ) -> bool;
}

#[uniffi::export(rust, foreign)]
#[allow(clippy::double_must_use)]
#[async_trait::async_trait]
pub trait PasswordPrompt: Send + Sync {
    /// Returns the password entered by the user, or None if cancelled.
    async fn request_password(
        &self,
        host: String,
        port: u16,
        user: String,
        retry: bool,
    ) -> Option<String>;
}

#[derive(uniffi::Record)]
pub struct ConnectTarget {
    pub host: String,
    pub port: u16,
    pub user: String,
    /// An app-private file, shared by all connections in this app process.
    pub known_hosts_path: String,
}

#[derive(Debug, PartialEq, Eq, uniffi::Enum)]
pub enum SecurityLevel {
    PostQuantum,
    Classical,
    Unknown,
}

#[derive(Debug, uniffi::Record)]
pub struct KexSecurity {
    pub level: SecurityLevel,
    pub algorithm: Option<String>,
}

impl KexSecurity {
    fn from_kex(kex: Option<&vela_core::KexInfo>) -> Self {
        let algorithm = kex
            .map(|info| info.algorithm.clone())
            .filter(|s| !s.is_empty());
        let level = match algorithm.as_deref() {
            Some(name) if vela_core::kex::is_post_quantum(name) => SecurityLevel::PostQuantum,
            Some(_) => SecurityLevel::Classical,
            None => SecurityLevel::Unknown,
        };
        Self { level, algorithm }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct RemoteEntry {
    pub name: String,
    pub display_name: String,
    pub is_dir: bool,
    pub is_symlink: bool,
    pub size: Option<u64>,
    pub modified_epoch_secs: Option<i64>,
    pub mode: Option<u32>,
    pub owner: Option<String>,
    pub group: Option<String>,
}

#[uniffi::export]
pub fn sanitize_display_text(text: String) -> String {
    vela_core::text::visible(&text).into_owned()
}

#[uniffi::export]
pub fn core_version() -> String {
    env!("CARGO_PKG_VERSION").to_owned()
}

#[cfg(test)]
mod tests {
    use super::{core_version, sanitize_display_text};

    #[test]
    fn reports_crate_version() {
        assert_eq!(core_version(), env!("CARGO_PKG_VERSION"));
    }

    #[test]
    fn sanitizes_hidden_and_bidi_characters_for_display() {
        assert_eq!(sanitize_display_text("report.txt".into()), "report.txt");
        assert_eq!(
            sanitize_display_text("pay\u{202e}fdp.exe\n\t".into()),
            r"pay\u{202e}fdp.exe\u{a}\u{9}"
        );
    }
}
