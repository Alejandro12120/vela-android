use std::path::{Component, Path, PathBuf};
use std::sync::{Arc, RwLock};
use std::time::{Duration, UNIX_EPOCH};

use russh::MethodKind;
use russh::client::{self, AuthResult, KeyboardInteractiveAuthResponse};
use russh::keys::agent::AgentIdentity;
use russh::keys::signature::Verifier;
use russh::keys::ssh_encoding::Encode;
use russh::keys::ssh_key::Signature;
use russh::keys::{Algorithm, HashAlg, PublicKey, PublicKeyOrCertificate};
use tokio::sync::Mutex;
use vela_core::transfer::{Direction, Spec};
use vela_core::{Entry, EntryKind, KexInfo, Session, kex::Cipher};

use crate::{
    ChmodJob, ChmodScope, ConnectError, ConnectTarget, HostKeyPrompt, KexSecurity, KeySigner,
    PasswordPrompt, RemoteEntry, SignerError, Terminal, TerminalError, TransferJob,
    TransferLeftovers, host_keys, permissions, terminal,
};

type Negotiation = Arc<RwLock<Option<KexInfo>>>;

struct Handler {
    target: ConnectTarget,
    prompt: Arc<dyn HostKeyPrompt>,
    kex: Negotiation,
}

impl client::Handler for Handler {
    type Error = ConnectError;

    async fn check_server_key(
        &mut self,
        server_public_key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        // This app uses TOFU of bare keys, not certificate authority trust.
        if server_public_key.certificate().is_some() {
            return Err(ConnectError::Protocol {
                message: "Host certificates are not supported".into(),
            });
        }
        host_keys::check(&self.target, server_public_key.public_key(), &*self.prompt).await
    }

    async fn kex_done(
        &mut self,
        _shared_secret: Option<&[u8]>,
        names: &russh::Names,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        let cipher = |name: russh::cipher::Name, mac: russh::mac::Name| Cipher {
            name: name.as_ref().to_owned(),
            mac: (!matches!(
                name,
                russh::cipher::CHACHA20_POLY1305
                    | russh::cipher::AES_128_GCM
                    | russh::cipher::AES_256_GCM
            ))
            .then(|| mac.as_ref().to_owned()),
        };
        *self.kex.write().unwrap_or_else(|error| error.into_inner()) = Some(KexInfo {
            algorithm: names.kex.as_ref().to_owned(),
            host_key: Some(names.key.to_string()),
            outgoing: Some(cipher(names.client_cipher, names.client_mac)),
            incoming: Some(cipher(names.server_cipher, names.server_mac)),
        });
        Ok(())
    }
}

fn signer_error(reason: &str) -> SignerError {
    SignerError::Failed {
        reason: reason.into(),
    }
}

fn public_key(signer: &dyn KeySigner) -> Result<PublicKey, SignerError> {
    let key = PublicKey::from_openssh(signer.public_key().trim())
        .map_err(|_| signer_error("Invalid OpenSSH public key"))?;
    if key.algorithm() != Algorithm::Ed25519 {
        return Err(signer_error("Only Ed25519 signing keys are supported"));
    }
    Ok(key)
}

async fn sign_verified(
    signer: &dyn KeySigner,
    key: &PublicKey,
    data: &[u8],
) -> Result<Signature, SignerError> {
    let raw = signer.sign(data.to_vec()).await?;
    let signature = Signature::new(Algorithm::Ed25519, raw)
        .map_err(|_| signer_error("Invalid Ed25519 signature"))?;
    Verifier::verify(key.key_data(), data, &signature)
        .map_err(|_| signer_error("Signature does not match the public key"))?;
    Ok(signature)
}

struct ExternalSigner(Arc<dyn KeySigner>);

impl russh::Signer for ExternalSigner {
    type Error = ConnectError;

    async fn auth_sign(
        &mut self,
        key: &AgentIdentity,
        _hash_alg: Option<HashAlg>,
        mut to_sign: Vec<u8>,
    ) -> Result<Vec<u8>, Self::Error> {
        let signature = sign_verified(&*self.0, &key.public_key(), &to_sign)
            .await
            .map_err(|_| ConnectError::Signer {
                message: "The Keystore signer could not sign the SSH challenge".into(),
            })?;
        // russh expects the original authentication data followed by an SSH string
        // containing the encoded signature, just like AgentClient::sign_request.
        signature
            .encode_prefixed(&mut to_sign)
            .map_err(|_| ConnectError::Signer {
                message: "Could not encode the SSH signature".into(),
            })?;
        Ok(to_sign)
    }
}

#[uniffi::export(async_runtime = "tokio")]
pub async fn self_test_signer(signer: Arc<dyn KeySigner>) -> Result<(), SignerError> {
    let key = public_key(&*signer)?;
    let mut challenge = [0; 32];
    getrandom::fill(&mut challenge).map_err(|_| signer_error("Could not generate a challenge"))?;
    sign_verified(&*signer, &key, &challenge).await?;
    Ok(())
}

#[derive(uniffi::Object)]
pub struct Connection {
    sftp: Mutex<Option<Session>>,
    ssh: Mutex<Option<client::Handle<Handler>>>,
    kex: Negotiation,
}

const MAX_PASSWORD_ATTEMPTS: usize = 3;
const MAX_KBD_INTERACTIVE_ROUNDS: usize = 4;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PasswordOutcome {
    Success,
    TryKeyboardInteractive,
    Retry,
    Failed,
}

fn validate_target(target: &ConnectTarget) -> Result<(), ConnectError> {
    // Hostnames go into known_hosts: never allow line/pattern injection. DNS names,
    // IPv4 and unbracketed IPv6 literals are accepted; ports are separate.
    if target.host.is_empty()
        || target
            .host
            .bytes()
            .any(|byte| !byte.is_ascii_alphanumeric() && !b".-:_".contains(&byte))
        || target.port == 0
        || target.user.is_empty()
        || target.known_hosts_path.is_empty()
    {
        return Err(ConnectError::Protocol {
            message: "Invalid SSH target".into(),
        });
    }
    Ok(())
}

fn classify_password_result(result: &AuthResult) -> PasswordOutcome {
    match result {
        AuthResult::Success => PasswordOutcome::Success,
        AuthResult::Failure {
            remaining_methods,
            partial_success,
        } => {
            if *partial_success {
                return PasswordOutcome::Failed;
            }
            let has_password = remaining_methods.contains(&MethodKind::Password);
            let has_kbd = remaining_methods.contains(&MethodKind::KeyboardInteractive);
            if has_kbd && !has_password {
                PasswordOutcome::TryKeyboardInteractive
            } else if has_password {
                PasswordOutcome::Retry
            } else {
                PasswordOutcome::Failed
            }
        }
    }
}

fn kbd_interactive_prompt_accepts_password(prompts: &[russh::client::Prompt]) -> bool {
    prompts.len() == 1 && !prompts[0].echo
}

async fn authenticate_kbd_interactive(
    ssh: &mut client::Handle<Handler>,
    user: &str,
    password: &str,
) -> Result<PasswordOutcome, ConnectError> {
    let mut response = ssh
        .authenticate_keyboard_interactive_start(user, None::<String>)
        .await?;
    let mut sent_password = false;
    for _ in 0..MAX_KBD_INTERACTIVE_ROUNDS {
        match response {
            KeyboardInteractiveAuthResponse::Success => return Ok(PasswordOutcome::Success),
            KeyboardInteractiveAuthResponse::Failure {
                remaining_methods,
                partial_success,
            } => {
                return if !partial_success
                    && remaining_methods.contains(&MethodKind::KeyboardInteractive)
                {
                    Ok(PasswordOutcome::Retry)
                } else {
                    Ok(PasswordOutcome::Failed)
                };
            }
            KeyboardInteractiveAuthResponse::InfoRequest { prompts, .. } => {
                if prompts.is_empty() {
                    response = ssh
                        .authenticate_keyboard_interactive_respond(Vec::new())
                        .await?;
                } else if !sent_password && kbd_interactive_prompt_accepts_password(&prompts) {
                    sent_password = true;
                    response = ssh
                        .authenticate_keyboard_interactive_respond(vec![password.to_owned()])
                        .await?;
                } else {
                    return Ok(PasswordOutcome::Failed);
                }
            }
        }
    }
    Ok(PasswordOutcome::Failed)
}

async fn authenticate_with_password(
    ssh: &mut client::Handle<Handler>,
    host: &str,
    port: u16,
    user: &str,
    prompt: &dyn PasswordPrompt,
) -> Result<(), ConnectError> {
    for attempt in 0..MAX_PASSWORD_ATTEMPTS {
        let Some(mut password) = prompt
            .request_password(host.to_owned(), port, user.to_owned(), attempt > 0)
            .await
        else {
            return Err(ConnectError::AuthCancelled);
        };
        let auth_result = ssh.authenticate_password(user, password.as_str()).await;
        let outcome = match auth_result {
            Ok(result) => match classify_password_result(&result) {
                PasswordOutcome::TryKeyboardInteractive => {
                    authenticate_kbd_interactive(ssh, user, password.as_str()).await
                }
                other => Ok(other),
            },
            Err(error) => Err(ConnectError::from(error)),
        };
        password.clear();
        drop(password);
        match outcome? {
            PasswordOutcome::Success => return Ok(()),
            PasswordOutcome::Retry if attempt + 1 < MAX_PASSWORD_ATTEMPTS => continue,
            PasswordOutcome::Retry
            | PasswordOutcome::TryKeyboardInteractive
            | PasswordOutcome::Failed => return Err(ConnectError::AuthFailed),
        }
    }
    Err(ConnectError::AuthFailed)
}

async fn open_sftp_session(
    ssh: &client::Handle<Handler>,
    kex: &Negotiation,
) -> Result<Session, ConnectError> {
    let mut channel = ssh.channel_open_session().await?;
    channel.request_subsystem(true, "sftp").await?;
    // Wait for acknowledgement: do not hand a rejected subsystem to SFTP.
    loop {
        match channel.wait().await {
            Some(russh::ChannelMsg::Success) => break,
            Some(russh::ChannelMsg::WindowAdjusted { .. }) => {}
            _ => {
                return Err(ConnectError::Protocol {
                    message: "The server did not accept the SFTP subsystem".into(),
                });
            }
        }
    }
    let (reader, writer) = tokio::io::split(channel.into_stream());
    let info = kex
        .read()
        .unwrap_or_else(|error| error.into_inner())
        .clone();
    Session::from_stream(reader, writer, info)
        .await
        .map_err(sftp_error)
}

#[uniffi::export(async_runtime = "tokio")]
pub async fn connect(
    target: ConnectTarget,
    signer: Arc<dyn KeySigner>,
    prompt: Arc<dyn HostKeyPrompt>,
) -> Result<Arc<Connection>, ConnectError> {
    validate_target(&target)?;
    let key = public_key(&*signer).map_err(|_| ConnectError::Signer {
        message: "Invalid Ed25519 OpenSSH public key".into(),
    })?;
    let kex: Negotiation = Arc::default();
    let address = (target.host.clone(), target.port);
    let user = target.user.clone();
    let handler = Handler {
        target,
        prompt,
        kex: kex.clone(),
    };
    // SAF preparation/planning and conflict decisions can be idle on the SSH wire.
    let config = client::Config {
        keepalive_interval: Some(Duration::from_secs(30)),
        ..client::Config::default()
    };
    let mut ssh = client::connect(Arc::new(config), address, handler).await?;
    let opened = async {
        let result = ssh
            .authenticate_publickey_with(user, key, None, &mut ExternalSigner(signer))
            .await?;
        if !result.success() {
            return Err(ConnectError::AuthFailed);
        }
        open_sftp_session(&ssh, &kex).await
    }
    .await;
    match opened {
        Ok(sftp) => Ok(Arc::new(Connection {
            sftp: Mutex::new(Some(sftp)),
            ssh: Mutex::new(Some(ssh)),
            kex,
        })),
        Err(error) => {
            let _ = ssh
                .disconnect(russh::Disconnect::ByApplication, "", "")
                .await;
            Err(error)
        }
    }
}

#[uniffi::export(async_runtime = "tokio")]
pub async fn connect_with_password(
    target: ConnectTarget,
    password_prompt: Arc<dyn PasswordPrompt>,
    host_key_prompt: Arc<dyn HostKeyPrompt>,
) -> Result<Arc<Connection>, ConnectError> {
    validate_target(&target)?;
    let kex: Negotiation = Arc::default();
    let host = target.host.clone();
    let port = target.port;
    let user = target.user.clone();
    let address = (host.clone(), port);
    let handler = Handler {
        target,
        prompt: host_key_prompt,
        kex: kex.clone(),
    };
    let config = client::Config {
        keepalive_interval: Some(Duration::from_secs(30)),
        ..client::Config::default()
    };
    // Host-key verification finishes inside client::connect before any password is requested.
    let mut ssh = client::connect(Arc::new(config), address, handler).await?;
    let opened = async {
        authenticate_with_password(&mut ssh, &host, port, &user, &*password_prompt).await?;
        open_sftp_session(&ssh, &kex).await
    }
    .await;
    match opened {
        Ok(sftp) => Ok(Arc::new(Connection {
            sftp: Mutex::new(Some(sftp)),
            ssh: Mutex::new(Some(ssh)),
            kex,
        })),
        Err(error) => {
            let _ = ssh
                .disconnect(russh::Disconnect::ByApplication, "", "")
                .await;
            Err(error)
        }
    }
}

pub(crate) fn sftp_error(error: vela_core::Error) -> ConnectError {
    match error.io_kind() {
        Some(std::io::ErrorKind::AlreadyExists) => ConnectError::AlreadyExists,
        Some(std::io::ErrorKind::PermissionDenied) => ConnectError::Sftp {
            message: "Permission denied".into(),
        },
        Some(std::io::ErrorKind::NotFound) => ConnectError::Sftp {
            message: "The remote item was not found".into(),
        },
        _ => match error {
            vela_core::Error::Sftp(msg) => {
                let trimmed = msg.trim();
                let message = if trimmed.is_empty() {
                    "The SFTP operation failed".into()
                } else {
                    vela_core::text::visible(trimmed).into_owned()
                };
                ConnectError::Sftp { message }
            }
            _ => ConnectError::Sftp {
                message: "The SFTP operation failed".into(),
            },
        },
    }
}

fn validate_name(name: &str) -> Result<(), ConnectError> {
    if name.is_empty() || matches!(name, "." | "..") || name.contains(['/', '\0']) {
        Err(ConnectError::InvalidName)
    } else {
        Ok(())
    }
}

fn remote_path(path: &str) -> Result<PathBuf, ConnectError> {
    let path = Path::new(path);
    if !path.is_absolute()
        || path.as_os_str().as_encoded_bytes().contains(&0)
        || path.components().any(|part| part == Component::ParentDir)
    {
        return Err(ConnectError::InvalidRemotePath);
    }
    Ok(path.components().collect())
}

fn child_path(parent: &str, name: &str) -> Result<PathBuf, ConnectError> {
    validate_name(name)?;
    Ok(remote_path(parent)?.join(name))
}

fn download_sources(sources: &[String]) -> Result<Vec<PathBuf>, ConnectError> {
    let paths = sources
        .iter()
        .map(|path| remote_path(path))
        .collect::<Result<Vec<_>, _>>()?;
    if paths.is_empty() || paths.iter().any(|path| path.file_name().is_none()) {
        return Err(ConnectError::InvalidName);
    }
    Ok(paths)
}

async fn upload_sources(sources: Vec<String>) -> Result<Vec<PathBuf>, ConnectError> {
    if sources.is_empty() {
        return Err(ConnectError::InvalidUploadSource);
    }
    let mut paths = Vec::with_capacity(sources.len());
    for source in sources {
        let path = PathBuf::from(source);
        if !path.is_absolute()
            || path.file_name().is_none()
            || path.as_os_str().as_encoded_bytes().contains(&0)
            || path.components().any(|part| part == Component::ParentDir)
        {
            return Err(ConnectError::InvalidUploadSource);
        }
        let metadata = tokio::fs::symlink_metadata(&path)
            .await
            .map_err(|_| ConnectError::InvalidUploadSource)?;
        if !metadata.is_file() && !metadata.is_dir() {
            return Err(ConnectError::InvalidUploadSource);
        }
        paths.push(path);
    }
    Ok(paths)
}

fn protect_remote_path(path: &Path, home: &Path) -> Result<(), ConnectError> {
    if path == Path::new("/") || path == home {
        Err(ConnectError::ProtectedPath)
    } else {
        Ok(())
    }
}

fn is_self_or_descendant(source: &Path, destination: &Path) -> bool {
    destination == source || destination.starts_with(source)
}

fn validate_move_paths(source: &Path, destination_dir: &Path) -> Result<PathBuf, ConnectError> {
    if source == Path::new("/") {
        return Err(ConnectError::ProtectedPath);
    }
    let file_name = source.file_name().ok_or(ConnectError::InvalidName)?;
    if is_self_or_descendant(source, destination_dir) {
        return Err(ConnectError::InvalidMoveDestination);
    }
    Ok(destination_dir.join(file_name))
}

fn closed() -> ConnectError {
    ConnectError::Sftp {
        message: "The connection is closed".into(),
    }
}

fn remote_entry(entry: Entry) -> RemoteEntry {
    let is_dir = entry.is_directory();
    let name = entry.name.to_string_lossy().into_owned();
    let display_name = vela_core::text::visible(&name).into_owned();
    let owner = entry
        .owner_name
        .as_deref()
        .filter(|value| !value.is_empty())
        .map(|value| vela_core::text::visible(value).into_owned())
        .or_else(|| entry.uid.map(|id| id.to_string()));
    let group = entry
        .group_name
        .as_deref()
        .filter(|value| !value.is_empty())
        .map(|value| vela_core::text::visible(value).into_owned())
        .or_else(|| entry.gid.map(|id| id.to_string()));
    RemoteEntry {
        name,
        display_name,
        is_dir,
        is_symlink: entry.kind == EntryKind::Symlink,
        size: entry.size,
        modified_epoch_secs: entry
            .mtime
            .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
            .and_then(|duration| i64::try_from(duration.as_secs()).ok()),
        mode: entry.mode,
        owner,
        group,
    }
}

fn sort_entries(entries: &mut [RemoteEntry]) {
    entries
        .sort_by_cached_key(|entry| (!entry.is_dir, entry.name.to_lowercase(), entry.name.clone()));
}

#[uniffi::export(async_runtime = "tokio")]
impl Connection {
    /// Opens an independent PTY/shell channel on the authenticated SSH transport.
    /// Pass None for the conventional xterm-256color terminal type, and optionally
    /// an absolute remote directory to start the login shell in.
    pub async fn open_terminal(
        &self,
        cols: u16,
        rows: u16,
        cell_width_px: u16,
        cell_height_px: u16,
        term: Option<String>,
        initial_dir: Option<String>,
    ) -> Result<Arc<Terminal>, TerminalError> {
        let size = alacritty_terminal::event::WindowSize {
            num_cols: cols,
            num_lines: rows,
            cell_width: cell_width_px,
            cell_height: cell_height_px,
        };
        terminal::validate_size(size)?;
        let term = term.unwrap_or_else(|| "xterm-256color".into());
        terminal::validate_term(&term)?;
        let start_command = initial_dir
            .as_deref()
            .map(terminal::start_command)
            .transpose()?;
        // Release the connection mutex before requesting/reading PTY/shell acknowledgements.
        let channel = self
            .ssh
            .lock()
            .await
            .as_ref()
            .ok_or(TerminalError::Closed)?
            .channel_open_session()
            .await?;
        Terminal::open(channel, size, term, start_command).await
    }

    /// Lets the browser distinguish a closed transport from a failed directory read.
    pub async fn is_connected(&self) -> bool {
        self.ssh
            .lock()
            .await
            .as_ref()
            .is_some_and(|ssh| !ssh.is_closed())
    }

    /// Reads the latest negotiation, including subsequent rekeys.
    pub fn security(&self) -> KexSecurity {
        KexSecurity::from_kex(
            self.kex
                .read()
                .unwrap_or_else(|error| error.into_inner())
                .as_ref(),
        )
    }

    pub async fn home_dir(&self) -> Result<String, ConnectError> {
        self.sftp
            .lock()
            .await
            .as_ref()
            .ok_or_else(closed)?
            .home_dir()
            .await
            .map(|path| path.to_string_lossy().into_owned())
            .map_err(sftp_error)
    }

    pub async fn list_dir(&self, path: String) -> Result<Vec<RemoteEntry>, ConnectError> {
        let entries = self
            .sftp
            .lock()
            .await
            .as_ref()
            .ok_or_else(closed)?
            .list_dir(path.into())
            .await
            .map_err(|error| {
                if error.io_kind() == Some(std::io::ErrorKind::NotFound) {
                    ConnectError::RemotePathMissing
                } else {
                    sftp_error(error)
                }
            })?;
        let mut entries: Vec<_> = entries.into_iter().map(remote_entry).collect();
        sort_entries(&mut entries);
        Ok(entries)
    }

    pub async fn create_dir(&self, parent: String, name: String) -> Result<(), ConnectError> {
        let path = child_path(&parent, &name)?;
        self.sftp
            .lock()
            .await
            .as_ref()
            .ok_or_else(closed)?
            .mkdir(path)
            .await
            .map_err(sftp_error)
    }

    /// Only explicitly selected top-level folder links are resolved. Nested links keep
    /// vela-core's skip policy. The caller preserves the selected name when saving to SAF.
    pub async fn download(
        &self,
        sources: Vec<String>,
        staging_dir: String,
        limit_bytes: u64,
    ) -> Result<Arc<TransferJob>, ConnectError> {
        let paths = download_sources(&sources)?;
        // Clone the worker handle, then release the bridge mutex before any planning/copying.
        let session = self.sftp.lock().await.as_ref().ok_or_else(closed)?.clone();
        let mut resolved = Vec::with_capacity(paths.len());
        for path in paths {
            let entry = session.stat(path.clone()).await.map_err(sftp_error)?;
            let source = if entry.kind == EntryKind::Symlink && entry.is_directory() {
                session.realpath(path).await.map_err(sftp_error)?
            } else {
                path
            };
            resolved.push(source);
        }
        let job = session
            .enqueue_staging(resolved, staging_dir.into(), limit_bytes)
            .await
            .map_err(sftp_error)?;
        Ok(Arc::new(TransferJob::new(job, Direction::Download)))
    }

    pub async fn upload(
        &self,
        sources: Vec<String>,
        remote_dir: String,
    ) -> Result<Arc<TransferJob>, ConnectError> {
        let destination = remote_path(&remote_dir)?;
        let sources = upload_sources(sources).await?;
        // Release the bridge mutex before planning, copying or waiting for a decision.
        let session = self.sftp.lock().await.as_ref().ok_or_else(closed)?.clone();
        let job = session
            .enqueue_transfer(Spec {
                direction: Direction::Upload,
                sources,
                destination,
            })
            .await
            .map_err(sftp_error)?;
        Ok(Arc::new(TransferJob::new(job, Direction::Upload)))
    }

    /// Retries an unfinished upload using the previous attempt's tracked leftovers,
    /// removing partial files left by that attempt and flagging truncated overwrites.
    pub async fn retry_upload(
        &self,
        sources: Vec<String>,
        remote_dir: String,
        leftovers: Arc<TransferLeftovers>,
    ) -> Result<Arc<TransferJob>, ConnectError> {
        let destination = remote_path(&remote_dir)?;
        let sources = upload_sources(sources).await?;
        // Release the bridge mutex before planning, copying or waiting for a decision.
        let session = self.sftp.lock().await.as_ref().ok_or_else(closed)?.clone();
        let job = session
            .retry_transfer(
                Spec {
                    direction: Direction::Upload,
                    sources,
                    destination,
                },
                None,
                leftovers.0.clone(),
            )
            .await
            .map_err(sftp_error)?;
        Ok(Arc::new(TransferJob::new(job, Direction::Upload)))
    }

    /// Rename only within the source's parent, refusing an occupied destination.
    pub async fn rename(&self, path: String, new_name: String) -> Result<(), ConnectError> {
        validate_name(&new_name)?;
        let path = remote_path(&path)?;
        let parent = path.parent().ok_or(ConnectError::InvalidName)?;
        let target = parent.join(new_name);
        self.sftp
            .lock()
            .await
            .as_ref()
            .ok_or_else(closed)?
            .rename(path, target)
            .await
            .map_err(sftp_error)
    }

    /// Move a remote entry into another directory on the same server without overwriting.
    pub async fn move_entry(
        &self,
        source_path: String,
        destination_dir: String,
    ) -> Result<(), ConnectError> {
        let source = remote_path(&source_path)?;
        let destination_dir = remote_path(&destination_dir)?;
        let target = validate_move_paths(&source, &destination_dir)?;
        let guard = self.sftp.lock().await;
        let session = guard.as_ref().ok_or_else(closed)?;
        let home = session.home_dir().await.map_err(sftp_error)?;
        protect_remote_path(&source, &home)?;
        let entry = session.stat(source.clone()).await.map_err(sftp_error)?;
        if entry.kind == EntryKind::Directory {
            let resolved_source = session.realpath(source.clone()).await.map_err(sftp_error)?;
            protect_remote_path(&resolved_source, &home)?;
            let resolved_dest = session
                .realpath(destination_dir.clone())
                .await
                .map_err(sftp_error)?;
            if is_self_or_descendant(&resolved_source, &resolved_dest) {
                return Err(ConnectError::InvalidMoveDestination);
            }
        }
        if target == source {
            return Ok(());
        }
        session.rename(source, target).await.map_err(sftp_error)
    }

    /// Starts changing the bits in `mask` to their value in `bits`; other bits keep each
    /// item's own value. A recursive `scope` also reaches the contents of a folder.
    /// Symbolic links are skipped, never followed.
    pub async fn start_chmod(
        &self,
        path: String,
        mask: u32,
        bits: u32,
        scope: ChmodScope,
    ) -> Result<Arc<ChmodJob>, ConnectError> {
        let path = remote_path(&path)?;
        let change = permissions::mode_change(mask, bits)?;
        // Release the bridge mutex so other operations and cancellation are not blocked.
        let session = self.sftp.lock().await.as_ref().ok_or_else(closed)?.clone();
        Ok(Arc::new(ChmodJob::start(session, path, change, scope)))
    }

    /// `is_directory` records consent to recursive deletion, not a cached file type.
    pub async fn delete(&self, path: String, is_directory: bool) -> Result<(), ConnectError> {
        let path = remote_path(&path)?;
        let guard = self.sftp.lock().await;
        let session = guard.as_ref().ok_or_else(closed)?;
        let home = session.home_dir().await.map_err(sftp_error)?;
        protect_remote_path(&path, &home)?;
        let entry = session.stat(path.clone()).await.map_err(sftp_error)?;
        if entry.kind == EntryKind::Directory {
            // Resolve parent aliases too, but never resolve a symlink being unlinked.
            let resolved = session.realpath(path.clone()).await.map_err(sftp_error)?;
            protect_remote_path(&resolved, &home)?;
            if !is_directory {
                return Err(ConnectError::DirectoryConfirmationRequired);
            }
            session.remove_tree(path).await.map_err(sftp_error)
        } else {
            session.remove_file(path).await.map_err(sftp_error)
        }
    }

    pub async fn disconnect(&self) -> Result<(), ConnectError> {
        let sftp_result = match self.sftp.lock().await.take() {
            Some(sftp) => sftp.disconnect().await.map_err(sftp_error),
            None => Ok(()),
        };
        let ssh_result = match self.ssh.lock().await.take() {
            Some(ssh) => ssh
                .disconnect(russh::Disconnect::ByApplication, "", "")
                .await
                .map_err(ConnectError::from),
            None => Ok(()),
        };
        sftp_result.and(ssh_result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::SecurityLevel;

    #[tokio::test]
    async fn chmod_validates_its_path_and_change_before_using_the_session() {
        let connection = Connection {
            sftp: Mutex::new(None),
            ssh: Mutex::new(None),
            kex: Arc::default(),
        };
        for path in ["", "relative", "/home/../file", "/home/\0file"] {
            assert!(matches!(
                connection
                    .start_chmod(path.into(), 0o7777, 0o644, ChmodScope::Selected)
                    .await,
                Err(ConnectError::InvalidRemotePath)
            ));
        }
        assert!(matches!(
            connection
                .start_chmod("/file".into(), 0o170000, 0o644, ChmodScope::Selected)
                .await,
            Err(ConnectError::InvalidPermissions)
        ));
        assert!(matches!(
            connection
                .start_chmod("/file".into(), 0o7777, 0o644, ChmodScope::Selected)
                .await,
            Err(ConnectError::Sftp { message }) if message == "The connection is closed"
        ));
    }

    #[tokio::test]
    async fn uploads_require_existing_absolute_files_or_directories() {
        assert!(matches!(
            upload_sources(Vec::new()).await,
            Err(ConnectError::InvalidUploadSource)
        ));
        for path in ["/", "relative", "/tmp/../file", "/tmp/\0file"] {
            assert!(matches!(
                upload_sources(vec![path.into()]).await,
                Err(ConnectError::InvalidUploadSource)
            ));
        }
        let root = tempfile::tempdir().unwrap();
        let file = root.path().join("file");
        std::fs::write(&file, b"upload").unwrap();
        let sources = vec![file.clone(), root.path().to_path_buf()];
        assert_eq!(
            upload_sources(
                sources
                    .iter()
                    .map(|path| path.to_string_lossy().into_owned())
                    .collect()
            )
            .await
            .unwrap(),
            sources
        );
        std::fs::remove_file(&file).unwrap();
        assert!(matches!(
            upload_sources(vec![file.to_string_lossy().into()]).await,
            Err(ConnectError::InvalidUploadSource)
        ));
    }

    #[tokio::test]
    async fn retry_upload_validates_destination_and_sources_before_using_the_session() {
        let connection = Connection {
            sftp: Mutex::new(None),
            ssh: Mutex::new(None),
            kex: Arc::default(),
        };
        let leftovers = Arc::new(TransferLeftovers(vela_core::transfer::Leftovers::default()));
        let root = tempfile::tempdir().unwrap();
        let file = root.path().join("retry.txt");
        std::fs::write(&file, b"retry").unwrap();
        let valid_source = vec![file.to_string_lossy().into_owned()];

        for path in ["", "relative", "/home/../dir", "/home/\0dir"] {
            assert!(matches!(
                connection
                    .retry_upload(valid_source.clone(), path.into(), leftovers.clone())
                    .await,
                Err(ConnectError::InvalidRemotePath)
            ));
        }
        for sources in [
            Vec::new(),
            vec!["relative".into()],
            vec!["/tmp/../file".into()],
            vec![root.path().join("missing").to_string_lossy().into_owned()],
        ] {
            assert!(matches!(
                connection
                    .retry_upload(sources, "/remote".into(), leftovers.clone())
                    .await,
                Err(ConnectError::InvalidUploadSource)
            ));
        }
        assert!(matches!(
            connection
                .retry_upload(valid_source, "/remote".into(), leftovers)
                .await,
            Err(ConnectError::Sftp { message }) if message == "The connection is closed"
        ));
    }

    #[test]
    fn download_sources_require_named_absolute_paths_without_traversal() {
        assert!(download_sources(&[]).is_err());
        for path in ["/", "relative", "/home/../file", "/home/\0file"] {
            assert!(download_sources(&[path.into()]).is_err());
        }
        assert_eq!(
            download_sources(&["/home/user/folder/".into(), "/home/user/file".into()]).unwrap(),
            [
                PathBuf::from("/home/user/folder"),
                PathBuf::from("/home/user/file"),
            ]
        );
    }

    #[test]
    fn validates_remote_names_without_trimming_them() {
        for name in ["", ".", "..", "a/b", "a\0b"] {
            assert!(matches!(
                validate_name(name),
                Err(ConnectError::InvalidName)
            ));
        }
        for name in ["folder", " spaced name ", ".hidden", "café", "a\\b"] {
            assert!(validate_name(name).is_ok());
        }
    }

    #[test]
    fn builds_absolute_remote_paths_and_protects_root_and_home() {
        assert_eq!(child_path("/", "folder").unwrap(), Path::new("/folder"));
        assert_eq!(
            child_path("/home/user/", "new folder").unwrap(),
            Path::new("/home/user/new folder")
        );
        for path in ["relative", "/home/../user", "/home/\0user"] {
            assert!(remote_path(path).is_err());
        }
        let home = Path::new("/home/user");
        for path in ["/", "///./", "/home/user/."] {
            assert!(matches!(
                protect_remote_path(&remote_path(path).unwrap(), home),
                Err(ConnectError::ProtectedPath)
            ));
        }
        assert!(protect_remote_path(Path::new("/home/user/child"), home).is_ok());
    }

    #[test]
    fn move_paths_reject_root_self_and_descendants_while_allowing_siblings() {
        assert!(matches!(
            validate_move_paths(Path::new("/"), Path::new("/tmp")),
            Err(ConnectError::ProtectedPath)
        ));
        for dest in ["/a/foo", "/a/foo/bar", "/a/foo/bar/baz"] {
            assert!(is_self_or_descendant(Path::new("/a/foo"), Path::new(dest)));
            assert!(matches!(
                validate_move_paths(Path::new("/a/foo"), Path::new(dest)),
                Err(ConnectError::InvalidMoveDestination)
            ));
        }
        assert!(!is_self_or_descendant(
            Path::new("/a/foo"),
            Path::new("/a/foobar")
        ));
        assert_eq!(
            validate_move_paths(Path::new("/a/foo"), Path::new("/a/foobar")).unwrap(),
            Path::new("/a/foobar/foo")
        );
        assert_eq!(
            validate_move_paths(Path::new("/a/file.txt"), Path::new("/")).unwrap(),
            Path::new("/file.txt")
        );
        assert_eq!(
            validate_move_paths(Path::new("/a/file.txt"), Path::new("/a")).unwrap(),
            Path::new("/a/file.txt")
        );
    }

    struct InvalidSigner(PublicKey);

    #[allow(clippy::double_must_use)]
    #[async_trait::async_trait]
    impl KeySigner for InvalidSigner {
        fn public_key(&self) -> String {
            self.0.to_openssh().unwrap()
        }

        async fn sign(&self, _data: Vec<u8>) -> Result<Vec<u8>, SignerError> {
            Ok(vec![0; 64])
        }
    }

    #[tokio::test]
    async fn signer_self_test_rejects_an_invalid_signature() {
        let private =
            russh::keys::PrivateKey::random(&mut russh::keys::key::safe_rng(), Algorithm::Ed25519)
                .unwrap();
        let signer = Arc::new(InvalidSigner(private.public_key().clone()));
        assert!(self_test_signer(signer).await.is_err());
    }

    #[test]
    fn security_classifies_negotiation() {
        for (name, level) in [
            ("mlkem768x25519-sha256", SecurityLevel::PostQuantum),
            ("curve25519-sha256", SecurityLevel::Classical),
            ("", SecurityLevel::Unknown),
        ] {
            let info = KexInfo {
                algorithm: name.into(),
                ..KexInfo::default()
            };
            assert_eq!(KexSecurity::from_kex(Some(&info)).level, level);
        }
        assert_eq!(KexSecurity::from_kex(None).level, SecurityLevel::Unknown);
    }

    #[test]
    fn directories_and_directory_symlinks_sort_first_then_names() {
        let make = |name: &str, kind, symlink_target_kind| {
            remote_entry(Entry {
                name: name.into(),
                kind,
                symlink_target_kind,
                size: Some(12),
                mtime: Some(UNIX_EPOCH + std::time::Duration::from_secs(123)),
                mode: None,
                uid: None,
                gid: None,
                owner_name: None,
                group_name: None,
            })
        };
        use vela_core::EntryKind::{Directory, File, Symlink};
        let mut entries = vec![
            make("alpha", File, None),
            make("Zoo", Directory, None),
            make("beta", File, None),
            make("Link", Symlink, Some(Directory)),
        ];
        sort_entries(&mut entries);
        assert_eq!(
            entries
                .iter()
                .map(|entry| entry.name.as_str())
                .collect::<Vec<_>>(),
            ["Link", "Zoo", "alpha", "beta"]
        );
        assert!(entries[0].is_dir);
        assert!(entries[0].is_symlink);
        assert!(!entries[1].is_symlink);
        assert_eq!(entries[2].size, Some(12));
        assert_eq!(entries[2].modified_epoch_secs, Some(123));
    }

    #[test]
    fn remote_entry_sanitizes_display_name_and_maps_owner_group_and_mode() {
        let named = remote_entry(Entry {
            name: "bad\u{202e}name\n".into(),
            kind: EntryKind::File,
            symlink_target_kind: None,
            size: Some(42),
            mtime: None,
            mode: Some(0o100644),
            uid: Some(1000),
            gid: Some(1001),
            owner_name: Some(Arc::from("al\u{202e}ice")),
            group_name: Some(Arc::from("staff\t")),
        });
        assert_eq!(named.name, "bad\u{202e}name\n");
        assert_eq!(named.display_name, r"bad\u{202e}name\u{a}");
        assert_eq!(named.mode, Some(0o100644));
        assert_eq!(named.owner.as_deref(), Some(r"al\u{202e}ice"));
        assert_eq!(named.group.as_deref(), Some(r"staff\u{9}"));

        let numeric = remote_entry(Entry {
            name: "plain.txt".into(),
            kind: EntryKind::File,
            symlink_target_kind: None,
            size: None,
            mtime: None,
            mode: Some(0o600),
            uid: Some(501),
            gid: Some(20),
            owner_name: None,
            group_name: Some(Arc::from("")),
        });
        assert_eq!(numeric.display_name, "plain.txt");
        assert_eq!(numeric.mode, Some(0o600));
        assert_eq!(numeric.owner.as_deref(), Some("501"));
        assert_eq!(numeric.group.as_deref(), Some("20"));
    }

    #[test]
    fn sftp_error_preserves_sanitized_server_message_and_specific_io_kinds() {
        assert!(matches!(
            sftp_error(vela_core::Error::Io(
                std::io::ErrorKind::AlreadyExists.into()
            )),
            ConnectError::AlreadyExists
        ));
        assert!(matches!(
            sftp_error(vela_core::Error::Io(std::io::ErrorKind::PermissionDenied.into())),
            ConnectError::Sftp { message } if message == "Permission denied"
        ));
        assert!(matches!(
            sftp_error(vela_core::Error::Io(std::io::ErrorKind::NotFound.into())),
            ConnectError::Sftp { message } if message == "The remote item was not found"
        ));
        assert!(matches!(
            sftp_error(vela_core::Error::Sftp("Quota\n\u{202e}exceeded".into())),
            ConnectError::Sftp { message } if message == r"Quota\u{a}\u{202e}exceeded"
        ));
        assert!(matches!(
            sftp_error(vela_core::Error::Sftp("   ".into())),
            ConnectError::Sftp { message } if message == "The SFTP operation failed"
        ));
        assert!(matches!(
            sftp_error(vela_core::Error::Io(std::io::ErrorKind::Other.into())),
            ConnectError::Sftp { message } if message == "The SFTP operation failed"
        ));
    }

    #[test]
    fn password_auth_classification_handles_retry_kbd_interactive_and_partial_success() {
        let failure = |methods: &[MethodKind], partial_success| AuthResult::Failure {
            remaining_methods: russh::MethodSet::from(methods),
            partial_success,
        };
        assert_eq!(
            classify_password_result(&AuthResult::Success),
            PasswordOutcome::Success
        );
        assert_eq!(
            classify_password_result(&failure(&[MethodKind::Password], false)),
            PasswordOutcome::Retry
        );
        assert_eq!(
            classify_password_result(&failure(
                &[MethodKind::Password, MethodKind::KeyboardInteractive],
                false,
            )),
            PasswordOutcome::Retry
        );
        assert_eq!(
            classify_password_result(&failure(&[MethodKind::KeyboardInteractive], false)),
            PasswordOutcome::TryKeyboardInteractive
        );
        assert_eq!(
            classify_password_result(&failure(&[MethodKind::PublicKey], false)),
            PasswordOutcome::Failed
        );
        assert_eq!(
            classify_password_result(&failure(&[MethodKind::Password], true)),
            PasswordOutcome::Failed
        );

        let hidden = russh::client::Prompt {
            prompt: "Password: ".into(),
            echo: false,
        };
        let visible = russh::client::Prompt {
            prompt: "OTP: ".into(),
            echo: true,
        };
        assert!(kbd_interactive_prompt_accepts_password(&[hidden]));
        assert!(!kbd_interactive_prompt_accepts_password(&[visible]));
        assert!(!kbd_interactive_prompt_accepts_password(&[]));
        assert!(!kbd_interactive_prompt_accepts_password(&[
            russh::client::Prompt {
                prompt: "Password: ".into(),
                echo: false,
            },
            russh::client::Prompt {
                prompt: "Code: ".into(),
                echo: false,
            },
        ]));
    }
}
