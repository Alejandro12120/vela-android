#![cfg(unix)]

//! CI-only tests. Fixtures run an isolated loopback sshd, never the system service.
use std::fs;
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, Instant};

use russh::keys::signature::Signer as _;
use russh::keys::ssh_key::Signature;
use russh::keys::{Algorithm, PrivateKey};
use tempfile::TempDir;
use vela_android_core::{
    ChmodScope, ConflictChoice, ConnectError, ConnectTarget, Connection, HostKeyPrompt, KeySigner,
    PasswordPrompt, SecurityLevel, SignerError, Terminal, TerminalFrame, TransferEvent,
    TransferItemKind, TransferJob, TransferStatus, connect, connect_with_password, self_test_signer,
};

struct SoftwareSigner(PrivateKey);

#[allow(clippy::double_must_use)]
#[async_trait::async_trait]
impl KeySigner for SoftwareSigner {
    fn public_key(&self) -> String {
        self.0.public_key().to_openssh().unwrap()
    }

    async fn sign(&self, data: Vec<u8>) -> Result<Vec<u8>, SignerError> {
        let signature: Signature = self.0.try_sign(&data).map_err(|_| SignerError::Failed {
            reason: "Test signing failed".into(),
        })?;
        Ok(signature.as_bytes().to_vec())
    }
}

struct Prompt {
    accept: bool,
    calls: AtomicUsize,
}

impl Prompt {
    fn new(accept: bool) -> Arc<Self> {
        Arc::new(Self {
            accept,
            calls: AtomicUsize::new(0),
        })
    }

    fn calls(&self) -> usize {
        self.calls.load(Ordering::SeqCst)
    }
}

#[async_trait::async_trait]
impl HostKeyPrompt for Prompt {
    async fn trust_new_host(
        &self,
        host: String,
        port: u16,
        algorithm: String,
        fingerprint_sha256: String,
    ) -> bool {
        assert_eq!(host, "127.0.0.1");
        assert_ne!(port, 22);
        assert_eq!(algorithm, "ssh-ed25519");
        assert!(fingerprint_sha256.starts_with("SHA256:"));
        assert!(!fingerprint_sha256.contains('='));
        self.calls.fetch_add(1, Ordering::SeqCst);
        self.accept
    }
}

struct Sshd {
    directory: TempDir,
    child: Option<Child>,
    port: u16,
    user: String,
    signer: Arc<SoftwareSigner>,
}

impl Sshd {
    fn start(kex: &str) -> Self {
        Self::start_with_auth(
            kex,
            "PasswordAuthentication no\nKbdInteractiveAuthentication no\n\
             PubkeyAuthentication yes\nAuthenticationMethods publickey\n",
        )
    }

    fn start_password(kex: &str) -> Self {
        Self::start_with_auth(
            kex,
            "PasswordAuthentication yes\nKbdInteractiveAuthentication yes\n\
             PermitEmptyPasswords no\nPubkeyAuthentication no\n",
        )
    }

    fn start_with_auth(kex: &str, auth_config: &str) -> Self {
        let directory = tempfile::tempdir().unwrap();
        // The daemon drops privileges to the test account before opening authorized_keys.
        fs::set_permissions(directory.path(), fs::Permissions::from_mode(0o755)).unwrap();
        let signer = Arc::new(SoftwareSigner(
            PrivateKey::random(&mut russh::keys::key::safe_rng(), Algorithm::Ed25519).unwrap(),
        ));
        let authorized_keys = directory.path().join("authorized_keys");
        fs::write(&authorized_keys, signer.public_key()).unwrap();
        fs::set_permissions(authorized_keys, fs::Permissions::from_mode(0o644)).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let user = std::env::var("VELA_SSH_TEST_USER").expect("CI must set VELA_SSH_TEST_USER");
        let mut fixture = Self {
            directory,
            child: None,
            port,
            user,
            signer,
        };
        fixture.generate_host_key();
        let root = fixture.directory.path().display();
        fs::write(
            fixture.directory.path().join("sshd_config"),
            format!(
                "ListenAddress 127.0.0.1\nPort {port}\n\
                 HostKey {root}/host_key\nPidFile {root}/sshd.pid\n\
                 AuthorizedKeysFile {root}/authorized_keys\n\
                 AllowUsers {}\nStrictModes no\nUsePAM no\n\
                 {auth_config}\
                 KexAlgorithms {kex}\nHostKeyAlgorithms ssh-ed25519\n\
                 Subsystem sftp internal-sftp\nLogLevel VERBOSE\n",
                fixture.user,
            ),
        )
        .unwrap();
        fixture.spawn();
        fixture
    }

    fn generate_host_key(&self) {
        let path = self.directory.path().join("host_key");
        for path in [path.clone(), path.with_extension("pub")] {
            if path.exists() {
                fs::remove_file(path).unwrap();
            }
        }
        assert!(
            Command::new("ssh-keygen")
                .args(["-q", "-t", "ed25519", "-N", "", "-f"])
                .arg(path)
                .status()
                .unwrap()
                .success()
        );
    }

    fn spawn(&mut self) {
        let log = fs::File::create(self.directory.path().join("sshd.log")).unwrap();
        self.child = Some(
            Command::new("/usr/sbin/sshd")
                .args(["-D", "-e", "-f"])
                .arg(self.directory.path().join("sshd_config"))
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(log)
                .spawn()
                .unwrap(),
        );
        let deadline = Instant::now() + Duration::from_secs(10);
        let address: SocketAddr = format!("127.0.0.1:{}", self.port).parse().unwrap();
        loop {
            if let Some(status) = self.child.as_mut().unwrap().try_wait().unwrap() {
                panic!("sshd exited {status}: {}", self.log());
            }
            if TcpStream::connect_timeout(&address, Duration::from_millis(100)).is_ok() {
                break;
            }
            assert!(
                Instant::now() < deadline,
                "sshd did not listen: {}",
                self.log()
            );
            std::thread::sleep(Duration::from_millis(25));
        }
    }

    fn stop(&mut self) {
        if let Some(mut child) = self.child.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
    }

    fn log(&self) -> String {
        fs::read_to_string(self.directory.path().join("sshd.log")).unwrap_or_default()
    }

    fn known_hosts(&self) -> PathBuf {
        self.directory.path().join("known_hosts")
    }

    fn allow_writes(&self, path: &Path) {
        // CI runs as root; only this disposable tree belongs to the SFTP account.
        assert!(
            Command::new("chown")
                .arg("-R")
                .arg(&self.user)
                .arg(path)
                .status()
                .unwrap()
                .success()
        );
    }

    async fn connect(&self, prompt: Arc<Prompt>) -> Result<Arc<Connection>, ConnectError> {
        tokio::time::timeout(
            Duration::from_secs(20),
            connect(
                ConnectTarget {
                    host: "127.0.0.1".into(),
                    port: self.port,
                    user: self.user.clone(),
                    known_hosts_path: self.known_hosts().to_string_lossy().into_owned(),
                },
                self.signer.clone(),
                prompt,
            ),
        )
        .await
        .unwrap_or_else(|_| panic!("Connection timed out: {}", self.log()))
    }

    async fn connected(&self, prompt: Arc<Prompt>) -> Arc<Connection> {
        self.connect(prompt)
            .await
            .unwrap_or_else(|error| panic!("{error}: {}", self.log()))
    }
}

impl Drop for Sshd {
    fn drop(&mut self) {
        self.stop();
    }
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn mlkem_is_post_quantum() {
    let fixture = Sshd::start("mlkem768x25519-sha256");
    self_test_signer(fixture.signer.clone()).await.unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    assert_eq!(connection.security().level, SecurityLevel::PostQuantum);
    assert_eq!(
        connection.security().algorithm.as_deref(),
        Some("mlkem768x25519-sha256")
    );
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn curve25519_is_classical() {
    let fixture = Sshd::start("curve25519-sha256");
    let connection = fixture.connected(Prompt::new(true)).await;
    assert!(connection.is_connected().await);
    assert_eq!(connection.security().level, SecurityLevel::Classical);
    assert_eq!(
        connection.security().algorithm.as_deref(),
        Some("curve25519-sha256")
    );
    assert!(connection.home_dir().await.unwrap().starts_with('/'));
    connection.disconnect().await.unwrap();
    connection.disconnect().await.unwrap();
    assert!(!connection.is_connected().await);
    assert!(connection.home_dir().await.is_err());
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn changed_host_key_never_prompts_or_rewrites_trust() {
    let mut fixture = Sshd::start("curve25519-sha256");
    let prompt = Prompt::new(true);
    let connection = fixture.connected(prompt.clone()).await;
    connection.disconnect().await.unwrap();
    assert_eq!(prompt.calls(), 1);
    let trusted = fs::read(fixture.known_hosts()).unwrap();
    assert!(!trusted.is_empty());
    // The same server no longer prompts.
    fixture
        .connected(prompt.clone())
        .await
        .disconnect()
        .await
        .unwrap();
    assert_eq!(prompt.calls(), 1);
    fixture.stop();
    fixture.generate_host_key();
    fixture.spawn();
    let result = fixture.connect(prompt.clone()).await;
    assert!(matches!(
        result,
        Err(ConnectError::HostKeyChanged { fingerprint }) if fingerprint.starts_with("SHA256:")
    ));
    assert_eq!(prompt.calls(), 1);
    assert_eq!(trusted, fs::read(fixture.known_hosts()).unwrap());
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn rejected_host_key_does_not_write_known_hosts() {
    let fixture = Sshd::start("curve25519-sha256");
    fs::write(fixture.known_hosts(), "").unwrap();
    let prompt = Prompt::new(false);
    assert!(matches!(
        fixture.connect(prompt.clone()).await,
        Err(ConnectError::HostKeyRejected)
    ));
    assert_eq!(prompt.calls(), 1);
    assert!(fs::read(fixture.known_hosts()).unwrap().is_empty());
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn sftp_lists_folders_first_with_names_sizes_and_times() {
    let fixture = Sshd::start("curve25519-sha256");
    let listing = fixture.directory.path().join("listing");
    fs::create_dir(&listing).unwrap();
    fs::create_dir(listing.join("Zoo")).unwrap();
    fs::write(listing.join("beta.txt"), b"12345").unwrap();
    fs::write(listing.join("Alpha.txt"), b"abc").unwrap();
    std::os::unix::fs::symlink("Zoo", listing.join("Link")).unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let entries = connection
        .list_dir(listing.to_string_lossy().into_owned())
        .await
        .unwrap();
    assert_eq!(
        entries
            .iter()
            .map(|entry| entry.name.as_str())
            .collect::<Vec<_>>(),
        ["Link", "Zoo", "Alpha.txt", "beta.txt"]
    );
    assert!(entries[0].is_dir);
    assert!(entries[0].is_symlink);
    assert!(entries[1].is_dir);
    assert!(!entries[2].is_dir);
    assert_eq!(entries[2].size, Some(3));
    assert_eq!(entries[3].size, Some(5));
    assert!(
        entries
            .iter()
            .all(|entry| entry.modified_epoch_secs.is_some())
    );
    // Resume falls back to home only for a removed folder, never for denied access.
    assert!(matches!(
        connection
            .list_dir(listing.join("missing").to_string_lossy().into_owned())
            .await,
        Err(ConnectError::RemotePathMissing)
    ));
    let denied = listing.join("denied");
    fs::create_dir(&denied).unwrap();
    fs::set_permissions(&denied, fs::Permissions::from_mode(0o000)).unwrap();
    assert!(matches!(
        connection
            .list_dir(denied.to_string_lossy().into_owned())
            .await,
        Err(ConnectError::Sftp { .. })
    ));
    fs::set_permissions(&denied, fs::Permissions::from_mode(0o755)).unwrap();
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn sftp_creates_a_folder_and_refuses_an_occupied_name() {
    let fixture = Sshd::start("curve25519-sha256");
    let root = fixture.directory.path().join("remote");
    fs::create_dir(&root).unwrap();
    fixture.allow_writes(&root);
    let connection = fixture.connected(Prompt::new(true)).await;
    let parent = root.to_string_lossy().into_owned();
    connection
        .create_dir(parent.clone(), "new folder".into())
        .await
        .unwrap();
    assert!(root.join("new folder").is_dir());
    assert!(matches!(
        connection.create_dir(parent, "new folder".into()).await,
        Err(ConnectError::AlreadyExists)
    ));
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn sftp_renames_files_and_folders_without_overwriting() {
    let fixture = Sshd::start("curve25519-sha256");
    let root = fixture.directory.path().join("remote");
    fs::create_dir(&root).unwrap();
    fs::create_dir(root.join("folder")).unwrap();
    fs::write(root.join("source"), b"source").unwrap();
    fs::write(root.join("occupied"), b"keep").unwrap();
    fixture.allow_writes(&root);
    let connection = fixture.connected(Prompt::new(true)).await;
    let source = root.join("source").to_string_lossy().into_owned();
    assert!(matches!(
        connection.rename(source.clone(), "occupied".into()).await,
        Err(ConnectError::AlreadyExists)
    ));
    assert_eq!(fs::read(root.join("occupied")).unwrap(), b"keep");
    connection.rename(source, "renamed".into()).await.unwrap();
    assert!(!root.join("source").exists());
    assert_eq!(fs::read(root.join("renamed")).unwrap(), b"source");
    connection
        .rename(
            root.join("folder").to_string_lossy().into_owned(),
            "renamed folder".into(),
        )
        .await
        .unwrap();
    assert!(root.join("renamed folder").is_dir());
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn sftp_deletes_a_file_but_requires_fresh_consent_for_a_folder() {
    let fixture = Sshd::start("curve25519-sha256");
    let root = fixture.directory.path().join("remote");
    fs::create_dir(&root).unwrap();
    fs::write(root.join("file"), b"delete").unwrap();
    fs::create_dir(root.join("changed")).unwrap();
    fs::write(root.join("changed/keep"), b"keep").unwrap();
    fixture.allow_writes(&root);
    let connection = fixture.connected(Prompt::new(true)).await;
    connection
        .delete(root.join("file").to_string_lossy().into_owned(), false)
        .await
        .unwrap();
    assert!(!root.join("file").exists());
    assert!(matches!(
        connection
            .delete(root.join("changed").to_string_lossy().into_owned(), false)
            .await,
        Err(ConnectError::DirectoryConfirmationRequired)
    ));
    assert_eq!(fs::read(root.join("changed/keep")).unwrap(), b"keep");
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn sftp_recursively_deletes_a_tree_without_following_nested_links() {
    let fixture = Sshd::start("curve25519-sha256");
    let root = fixture.directory.path().join("remote");
    fs::create_dir_all(root.join("tree/one/two")).unwrap();
    fs::create_dir(root.join("target")).unwrap();
    fs::write(root.join("tree/one/two/file"), b"delete").unwrap();
    fs::write(root.join("target/keep"), b"keep").unwrap();
    std::os::unix::fs::symlink("../../target", root.join("tree/one/link")).unwrap();
    fixture.allow_writes(&root);
    let connection = fixture.connected(Prompt::new(true)).await;
    for path in ["/".into(), connection.home_dir().await.unwrap()] {
        assert!(matches!(
            connection.delete(path, true).await,
            Err(ConnectError::ProtectedPath)
        ));
    }
    connection
        .delete(root.join("tree").to_string_lossy().into_owned(), true)
        .await
        .unwrap();
    assert!(!root.join("tree").exists());
    assert_eq!(fs::read(root.join("target/keep")).unwrap(), b"keep");
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn sftp_deletes_only_a_directory_symlink_even_with_cached_folder_consent() {
    let fixture = Sshd::start("curve25519-sha256");
    let root = fixture.directory.path().join("remote");
    fs::create_dir_all(root.join("target/nested")).unwrap();
    fs::write(root.join("target/nested/keep"), b"keep").unwrap();
    std::os::unix::fs::symlink("target", root.join("link")).unwrap();
    fixture.allow_writes(&root);
    let connection = fixture.connected(Prompt::new(true)).await;
    connection
        .delete(root.join("link").to_string_lossy().into_owned(), true)
        .await
        .unwrap();
    assert!(fs::symlink_metadata(root.join("link")).is_err());
    assert_eq!(fs::read(root.join("target/nested/keep")).unwrap(), b"keep");
    connection.disconnect().await.unwrap();
}

async fn transfer_events(job: &TransferJob) -> Vec<TransferEvent> {
    let mut events = Vec::new();
    while let Some(event) = tokio::time::timeout(Duration::from_secs(30), job.next_event())
        .await
        .expect("transfer event timed out")
    {
        events.push(event);
    }
    events
}

fn assert_download_completed(events: &[TransferEvent], skipped: u64) {
    assert!(matches!(
        events.last(),
        Some(TransferEvent::Finished {
            status: TransferStatus::Completed,
            skipped: actual,
            errors: 0,
            ..
        }) if *actual == skipped
    ));
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn download_file_and_file_link_preserve_contents() {
    let fixture = Sshd::start("curve25519-sha256");
    fs::write(fixture.directory.path().join("file.txt"), b"download me").unwrap();
    std::os::unix::fs::symlink("file.txt", fixture.directory.path().join("file-link")).unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    for name in ["file.txt", "file-link"] {
        let staging = tempfile::tempdir().unwrap();
        let job = connection
            .download(
                vec![fixture.directory.path().join(name).to_string_lossy().into()],
                staging.path().to_string_lossy().into(),
                1024,
            )
            .await
            .unwrap();
        assert_download_completed(&transfer_events(&job).await, 0);
        assert_eq!(fs::read(staging.path().join(name)).unwrap(), b"download me");
    }
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn download_nested_tree_preserves_empty_directories() {
    let fixture = Sshd::start("curve25519-sha256");
    let tree = fixture.directory.path().join("tree");
    fs::create_dir_all(tree.join("nested/empty")).unwrap();
    fs::write(tree.join("nested/file"), b"nested contents").unwrap();
    let staging = tempfile::tempdir().unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .download(
            vec![tree.to_string_lossy().into()],
            staging.path().to_string_lossy().into(),
            1024,
        )
        .await
        .unwrap();
    assert_download_completed(&transfer_events(&job).await, 0);
    assert_eq!(
        fs::read(staging.path().join("tree/nested/file")).unwrap(),
        b"nested contents"
    );
    assert!(staging.path().join("tree/nested/empty").is_dir());
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn download_size_limit_fails_before_copying() {
    let fixture = Sshd::start("curve25519-sha256");
    let file = fixture.directory.path().join("file");
    fs::write(&file, b"too large").unwrap();
    let staging = tempfile::tempdir().unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .download(
            vec![file.to_string_lossy().into()],
            staging.path().to_string_lossy().into(),
            1,
        )
        .await
        .unwrap();
    let events = transfer_events(&job).await;
    assert!(events.contains(&TransferEvent::SizeLimit { bytes: 9 }));
    assert!(matches!(
        events.last(),
        Some(TransferEvent::Finished {
            status: TransferStatus::Error,
            ..
        })
    ));
    assert_eq!(fs::read_dir(staging.path()).unwrap().count(), 0);
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn cancel_stops_a_large_download() {
    let fixture = Sshd::start("curve25519-sha256");
    let file = fixture.directory.path().join("large");
    let size = 1024 * 1024 * 1024;
    fs::File::create(&file).unwrap().set_len(size).unwrap();
    let staging = tempfile::tempdir().unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .download(
            vec![file.to_string_lossy().into()],
            staging.path().to_string_lossy().into(),
            size,
        )
        .await
        .unwrap();
    loop {
        let event = tokio::time::timeout(Duration::from_secs(30), job.next_event())
            .await
            .unwrap()
            .expect("closed before file event");
        if matches!(event, TransferEvent::File { .. }) {
            job.cancel();
            break;
        }
        assert!(!matches!(event, TransferEvent::Finished { .. }));
    }
    let events = transfer_events(&job).await;
    assert!(matches!(
        events.last(),
        Some(TransferEvent::Finished {
            status: TransferStatus::Cancelled,
            ..
        })
    ));
    assert!(!staging.path().join("large").exists());
    assert!(!staging.path().join("large.vela-part").exists());
    assert_eq!(fs::read_dir(staging.path()).unwrap().count(), 0);
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn download_resolves_selected_folder_link_and_reports_nested_link_skip() {
    let fixture = Sshd::start("curve25519-sha256");
    let root = fixture.directory.path();
    fs::create_dir_all(root.join("target/empty")).unwrap();
    fs::write(root.join("target/file"), b"target contents").unwrap();
    std::os::unix::fs::symlink(".", root.join("target/nested-link")).unwrap();
    std::os::unix::fs::symlink("target", root.join("selected-link")).unwrap();
    let staging = tempfile::tempdir().unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .download(
            vec![root.join("selected-link").to_string_lossy().into()],
            staging.path().to_string_lossy().into(),
            1024,
        )
        .await
        .unwrap();
    let events = transfer_events(&job).await;
    assert_download_completed(&events, 1);
    assert!(events.contains(&TransferEvent::Item {
        name: "nested-link".into(),
        kind: TransferItemKind::Skipped,
        message: "Skipped: link to a folder".into(),
    }));
    // The single staged root has the resolved basename. Kotlin saves this root's
    // contents into a new SAF directory named after the user's selected link.
    let staged = fs::read_dir(staging.path())
        .unwrap()
        .next()
        .unwrap()
        .unwrap()
        .path();
    let saved = tempfile::tempdir().unwrap();
    let destination = saved.path().join("selected-link");
    fs::rename(staged, &destination).unwrap();
    assert_eq!(
        fs::read(destination.join("file")).unwrap(),
        b"target contents"
    );
    assert!(destination.join("empty").is_dir());
    assert!(!destination.join("nested-link").exists());
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn upload_file_preserves_contents_mode_and_modified_time() {
    let fixture = Sshd::start("curve25519-sha256");
    let remote = fixture.directory.path().join("remote");
    fs::create_dir(&remote).unwrap();
    fixture.allow_writes(&remote);
    let staging = tempfile::tempdir().unwrap();
    let source = staging.path().join("file.txt");
    fs::write(&source, b"upload me").unwrap();
    fs::set_permissions(&source, fs::Permissions::from_mode(0o644)).unwrap();
    let modified = std::time::UNIX_EPOCH + Duration::from_secs(1_700_000_000);
    fs::File::options()
        .write(true)
        .open(&source)
        .unwrap()
        .set_times(fs::FileTimes::new().set_modified(modified))
        .unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .upload(
            vec![source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
        )
        .await
        .unwrap();
    assert_download_completed(&transfer_events(&job).await, 0);
    assert_eq!(fs::read(remote.join("file.txt")).unwrap(), b"upload me");
    let metadata = fs::metadata(remote.join("file.txt")).unwrap();
    assert_eq!(metadata.permissions().mode() & 0o777, 0o644);
    assert_eq!(metadata.modified().unwrap(), modified);
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn upload_nested_tree_keeps_its_name_empty_folders_and_merges_folders() {
    let fixture = Sshd::start("curve25519-sha256");
    let remote = fixture.directory.path().join("remote");
    fs::create_dir_all(remote.join("selected/nested")).unwrap();
    fs::write(remote.join("selected/keep"), b"keep").unwrap();
    fixture.allow_writes(&remote);
    let staging = tempfile::tempdir().unwrap();
    let source = staging.path().join("selected");
    fs::create_dir_all(source.join("nested/empty")).unwrap();
    fs::write(source.join("nested/file"), b"nested contents").unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .upload(
            vec![source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
        )
        .await
        .unwrap();
    // Same-type folders merge without a conflict prompt (a prompt would time out).
    assert_download_completed(&transfer_events(&job).await, 0);
    assert_eq!(
        fs::read(remote.join("selected/nested/file")).unwrap(),
        b"nested contents"
    );
    assert!(remote.join("selected/nested/empty").is_dir());
    assert_eq!(fs::read(remote.join("selected/keep")).unwrap(), b"keep");
    connection.disconnect().await.unwrap();
}

async fn upload_conflict_case(choice: ConflictChoice) {
    let fixture = Sshd::start("curve25519-sha256");
    let remote = fixture.directory.path().join("remote");
    fs::create_dir(&remote).unwrap();
    fs::write(remote.join("file.txt"), b"old").unwrap();
    fixture.allow_writes(&remote);
    let staging = tempfile::tempdir().unwrap();
    let source = staging.path().join("file.txt");
    fs::write(&source, b"new contents").unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .upload(
            vec![source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
        )
        .await
        .unwrap();
    let mut prompts = 0;
    let mut events = Vec::new();
    while let Some(event) = tokio::time::timeout(Duration::from_secs(30), job.next_event())
        .await
        .expect("upload conflict timed out")
    {
        if let TransferEvent::Conflict {
            name,
            existing_size,
            source_size,
            can_overwrite,
            ..
        } = &event
        {
            prompts += 1;
            assert_eq!(name, "file.txt");
            assert_eq!(*existing_size, Some(3));
            assert_eq!(*source_size, Some(12));
            assert!(*can_overwrite);
            job.answer_conflict(choice, false).unwrap();
        }
        events.push(event);
    }
    assert_eq!(prompts, 1);
    if choice == ConflictChoice::Cancel {
        assert!(matches!(
            events.last(),
            Some(TransferEvent::Finished {
                status: TransferStatus::Cancelled,
                ..
            })
        ));
    } else {
        let skipped = u64::from(choice == ConflictChoice::Skip);
        assert_download_completed(&events, skipped);
    }
    let expected: &[u8] = if choice == ConflictChoice::Overwrite {
        b"new contents"
    } else {
        b"old"
    };
    assert_eq!(fs::read(remote.join("file.txt")).unwrap(), expected);
    if choice == ConflictChoice::Rename {
        assert_eq!(
            fs::read(remote.join("file (1).txt")).unwrap(),
            b"new contents"
        );
    }
    let expected_count = if choice == ConflictChoice::Rename {
        2
    } else {
        1
    };
    assert_eq!(fs::read_dir(&remote).unwrap().count(), expected_count);
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn upload_conflict_overwrite() {
    upload_conflict_case(ConflictChoice::Overwrite).await;
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn upload_conflict_skip() {
    upload_conflict_case(ConflictChoice::Skip).await;
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn upload_conflict_keep_both() {
    upload_conflict_case(ConflictChoice::Rename).await;
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn upload_conflict_cancel() {
    upload_conflict_case(ConflictChoice::Cancel).await;
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn upload_apply_to_all_handles_second_duplicate_without_prompting() {
    for choice in [
        ConflictChoice::Overwrite,
        ConflictChoice::Skip,
        ConflictChoice::Rename,
    ] {
        let fixture = Sshd::start("curve25519-sha256");
        let remote = fixture.directory.path().join("remote");
        fs::create_dir(&remote).unwrap();
        fs::write(remote.join("same.txt"), b"original").unwrap();
        fixture.allow_writes(&remote);
        let staging = tempfile::tempdir().unwrap();
        let mut sources = Vec::new();
        for (index, contents) in ["first", "second"].into_iter().enumerate() {
            let parent = staging.path().join(index.to_string());
            fs::create_dir(&parent).unwrap();
            let file = parent.join("same.txt");
            fs::write(&file, contents).unwrap();
            sources.push(file.to_string_lossy().into());
        }
        let connection = fixture.connected(Prompt::new(true)).await;
        let job = connection
            .upload(sources, remote.to_string_lossy().into())
            .await
            .unwrap();
        let mut prompts = 0;
        let mut events = Vec::new();
        while let Some(event) = tokio::time::timeout(Duration::from_secs(30), job.next_event())
            .await
            .expect("apply-to-all timed out")
        {
            if matches!(event, TransferEvent::Conflict { .. }) {
                prompts += 1;
                assert_eq!(prompts, 1, "apply-to-all must suppress the second prompt");
                job.answer_conflict(choice, true).unwrap();
            }
            events.push(event);
        }
        assert_eq!(prompts, 1);
        let skipped = u64::from(choice == ConflictChoice::Skip) * 2;
        assert_download_completed(&events, skipped);
        let expected: &[u8] = if choice == ConflictChoice::Overwrite {
            b"second"
        } else {
            b"original"
        };
        assert_eq!(fs::read(remote.join("same.txt")).unwrap(), expected);
        if choice == ConflictChoice::Rename {
            assert_eq!(fs::read(remote.join("same (1).txt")).unwrap(), b"first");
            assert_eq!(fs::read(remote.join("same (2).txt")).unwrap(), b"second");
        }
        connection.disconnect().await.unwrap();
    }
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn cancel_large_upload_removes_remote_partial_and_temporary_files() {
    let fixture = Sshd::start("curve25519-sha256");
    let remote = fixture.directory.path().join("remote");
    fs::create_dir(&remote).unwrap();
    fixture.allow_writes(&remote);
    let staging = tempfile::tempdir().unwrap();
    let source = staging.path().join("large");
    fs::File::create(&source)
        .unwrap()
        .set_len(1024 * 1024 * 1024)
        .unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .upload(
            vec![source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
        )
        .await
        .unwrap();
    loop {
        let event = tokio::time::timeout(Duration::from_secs(30), job.next_event())
            .await
            .unwrap()
            .expect("closed before upload progress");
        if matches!(event, TransferEvent::Progress { bytes } if bytes > 0) {
            job.cancel();
            break;
        }
        assert!(!matches!(event, TransferEvent::Finished { .. }));
    }
    let events = transfer_events(&job).await;
    assert!(matches!(
        events.last(),
        Some(TransferEvent::Finished {
            status: TransferStatus::Cancelled,
            ..
        })
    ));
    assert_eq!(fs::read_dir(&remote).unwrap().count(), 0);
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn cancelling_or_dropping_a_pending_upload_conflict_unblocks_the_queue() {
    for drop_job in [false, true] {
        let fixture = Sshd::start("curve25519-sha256");
        let remote = fixture.directory.path().join("remote");
        fs::create_dir(&remote).unwrap();
        fs::write(remote.join("occupied"), b"keep").unwrap();
        fixture.allow_writes(&remote);
        let staging = tempfile::tempdir().unwrap();
        let source = staging.path().join("occupied");
        fs::write(&source, b"new").unwrap();
        let connection = fixture.connected(Prompt::new(true)).await;
        let job = connection
            .upload(
                vec![source.to_string_lossy().into()],
                remote.to_string_lossy().into(),
            )
            .await
            .unwrap();
        loop {
            let event = tokio::time::timeout(Duration::from_secs(30), job.next_event())
                .await
                .unwrap()
                .expect("closed before conflict");
            if matches!(event, TransferEvent::Conflict { .. }) {
                break;
            }
            assert!(!matches!(event, TransferEvent::Finished { .. }));
        }
        if !drop_job {
            job.cancel();
            let events = transfer_events(&job).await;
            assert!(matches!(
                events.last(),
                Some(TransferEvent::Finished {
                    status: TransferStatus::Cancelled,
                    ..
                })
            ));
            assert!(job.answer_conflict(ConflictChoice::Skip, false).is_err());
        }
        drop(job);
        let next = staging.path().join("next");
        fs::write(&next, b"next job").unwrap();
        let next_job = connection
            .upload(
                vec![next.to_string_lossy().into()],
                remote.to_string_lossy().into(),
            )
            .await
            .unwrap();
        assert_download_completed(&transfer_events(&next_job).await, 0);
        assert_eq!(fs::read(remote.join("occupied")).unwrap(), b"keep");
        assert_eq!(fs::read(remote.join("next")).unwrap(), b"next job");
        connection.disconnect().await.unwrap();
    }
}

async fn open_terminal(connection: &Connection) -> Arc<Terminal> {
    open_terminal_with_dir(connection, None).await
}

async fn open_terminal_with_dir(
    connection: &Connection,
    initial_dir: Option<String>,
) -> Arc<Terminal> {
    tokio::time::timeout(
        Duration::from_secs(30),
        connection.open_terminal(80, 24, 8, 16, None, initial_dir),
    )
    .await
    .expect("terminal open timed out")
    .expect("PTY/shell rejected")
}

async fn terminal_input(terminal: &Terminal, bytes: &[u8]) {
    tokio::time::timeout(Duration::from_secs(20), terminal.write(bytes.to_vec()))
        .await
        .expect("terminal input timed out")
        .unwrap();
}

async fn terminal_until(
    terminal: &Terminal,
    predicate: impl Fn(&TerminalFrame, &str) -> bool,
) -> TerminalFrame {
    tokio::time::timeout(Duration::from_secs(20), async {
        loop {
            let frame = terminal.take_frame(true);
            let text = frame
                .rows
                .iter()
                .map(|row| row.text.trim_end())
                .collect::<Vec<_>>()
                .join("\n");
            if predicate(&frame, &text) {
                return frame;
            }
            assert!(
                !frame.closed,
                "terminal closed before expected output: {text}"
            );
            terminal.next_update().await;
        }
    })
    .await
    .expect("terminal output timed out")
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn terminal_shell_executes_posix_printf_and_echoes_input() {
    let fixture = Sshd::start("curve25519-sha256");
    let connection = fixture.connected(Prompt::new(true)).await;
    let terminal = open_terminal(&connection).await;
    // The marker is split in the command so PTY input echo cannot satisfy the wait.
    terminal_input(&terminal, b"printf '%s%s\\n' '__VELA_' 'READY__'\r").await;
    let frame = terminal_until(&terminal, |_, text| text.contains("__VELA_READY__")).await;
    assert!(frame.rows.iter().any(|row| row.text.contains("printf")));
    terminal.close_channel().await;
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn terminal_resize_updates_remote_stty_size() {
    let fixture = Sshd::start("curve25519-sha256");
    let connection = fixture.connected(Prompt::new(true)).await;
    let terminal = open_terminal(&connection).await;
    tokio::time::timeout(Duration::from_secs(20), terminal.resize(103, 31, 9, 18))
        .await
        .unwrap()
        .unwrap();
    terminal_input(
        &terminal,
        b"printf '%s%s\\n' '__VELA_' 'SIZE__'; stty size\r",
    )
    .await;
    let frame = terminal_until(&terminal, |_, text| {
        text.contains("__VELA_SIZE__") && text.contains("31 103")
    })
    .await;
    assert_eq!(frame.columns, 103);
    assert_eq!(frame.screen_rows, 31);
    terminal.close_channel().await;
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn terminals_are_independent_and_share_transport_with_sftp() {
    let fixture = Sshd::start("curve25519-sha256");
    let connection = fixture.connected(Prompt::new(true)).await;
    let first = open_terminal(&connection).await;
    let second = open_terminal(&connection).await;
    terminal_input(
        &first,
        b"VELA_SLOT=FIRST; printf '%s%s\\n' '__VELA_' \"$VELA_SLOT\"\r",
    )
    .await;
    terminal_input(
        &second,
        b"VELA_SLOT=SECOND; printf '%s%s\\n' '__VELA_' \"$VELA_SLOT\"\r",
    )
    .await;
    let first_frame = terminal_until(&first, |_, text| text.contains("__VELA_FIRST")).await;
    let second_frame = terminal_until(&second, |_, text| text.contains("__VELA_SECOND")).await;
    assert!(
        first_frame
            .rows
            .iter()
            .all(|row| !row.text.contains("__VELA_SECOND"))
    );
    assert!(
        second_frame
            .rows
            .iter()
            .all(|row| !row.text.contains("__VELA_FIRST"))
    );
    // Existing SFTP subsystem remains usable while both PTYs are open.
    let home = connection.home_dir().await.unwrap();
    connection.list_dir(home).await.unwrap();
    first.close_channel().await;
    terminal_input(
        &second,
        b"printf '%s%s\\n' '__VELA_' \"${VELA_SLOT}_ALIVE\"\r",
    )
    .await;
    terminal_until(&second, |_, text| text.contains("__VELA_SECOND_ALIVE")).await;
    second.close_channel().await;
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn terminal_tracks_alternate_screen_enter_and_leave() {
    let fixture = Sshd::start("curve25519-sha256");
    let connection = fixture.connected(Prompt::new(true)).await;
    let terminal = open_terminal(&connection).await;
    terminal_input(
        &terminal,
        b"printf '\\033[?1049h'; printf '%s%s\\n' '__VELA_' 'ALT__'\r",
    )
    .await;
    terminal_until(&terminal, |frame, text| {
        frame.alternate_screen && text.contains("__VELA_ALT__")
    })
    .await;
    terminal_input(
        &terminal,
        b"printf '\\033[?1049l'; printf '%s%s\\n' '__VELA_' 'NORMAL__'\r",
    )
    .await;
    terminal_until(&terminal, |frame, text| {
        !frame.alternate_screen && text.contains("__VELA_NORMAL__")
    })
    .await;
    terminal.close_channel().await;
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn closing_terminal_preserves_connection_and_sftp() {
    let fixture = Sshd::start("curve25519-sha256");
    let connection = fixture.connected(Prompt::new(true)).await;
    let terminal = open_terminal(&connection).await;
    terminal.close_channel().await;
    terminal.close_channel().await;
    assert!(terminal.next_update().await.closed);
    assert!(terminal.write(b"cannot send".to_vec()).await.is_err());
    assert!(connection.is_connected().await);
    let home = connection.home_dir().await.unwrap();
    connection.list_dir(home).await.unwrap();
    let replacement = open_terminal(&connection).await;
    terminal_input(&replacement, b"printf '%s%s\\n' '__VELA_' 'REOPENED__'\r").await;
    terminal_until(&replacement, |_, text| text.contains("__VELA_REOPENED__")).await;
    replacement.close_channel().await;
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn terminal_reports_remote_exit_status_after_eof() {
    let fixture = Sshd::start("curve25519-sha256");
    let connection = fixture.connected(Prompt::new(true)).await;
    let terminal = open_terminal(&connection).await;
    terminal_input(&terminal, b"exit 3\r").await;
    let update = tokio::time::timeout(Duration::from_secs(20), async {
        loop {
            let update = terminal.next_update().await;
            if update.closed {
                return update;
            }
        }
    })
    .await
    .expect("terminal exit timed out");
    assert_eq!(update.exit_status, Some(3));
    let frame = terminal.take_frame(false);
    assert!(frame.closed);
    assert_eq!(frame.exit_status, Some(3));
    assert!(connection.is_connected().await);
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn terminal_opens_in_initial_directory_without_cd_echo() {
    let fixture = Sshd::start("curve25519-sha256");
    let target = fixture.directory.path().join("open's! dir");
    fs::create_dir(&target).unwrap();
    let expected = fs::canonicalize(&target).unwrap();
    let expected_text = expected.to_string_lossy().into_owned();
    let connection = fixture.connected(Prompt::new(true)).await;
    let terminal =
        open_terminal_with_dir(&connection, Some(target.to_string_lossy().into_owned())).await;
    terminal_input(
        &terminal,
        b"printf '%s%s:%s\\n' '__VELA_' 'PWD' \"$(pwd)\"\r",
    )
    .await;
    let expected_line = format!("__VELA_PWD:{expected_text}");
    let frame = terminal_until(&terminal, |_, text| text.contains(&expected_line)).await;
    assert!(
        frame.rows.iter().all(|row| !row.text.contains("cd --")),
        "initial directory command should not echo into the terminal"
    );
    terminal.close_channel().await;
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn sftp_moves_files_and_folders_refusing_occupied_and_descendant_destinations() {
    let fixture = Sshd::start("curve25519-sha256");
    let work = fixture.directory.path().join("move_work");
    fs::create_dir_all(work.join("src_dir/child")).unwrap();
    fs::write(work.join("src_dir/nested.txt"), b"nested").unwrap();
    fs::write(work.join("file.txt"), b"moved file").unwrap();
    fs::create_dir_all(work.join("dest_dir")).unwrap();
    fs::write(work.join("dest_dir/existing.txt"), b"keep").unwrap();
    fs::write(work.join("existing.txt"), b"incoming").unwrap();
    fixture.allow_writes(&work);

    let connection = fixture.connected(Prompt::new(true)).await;
    let dest = work.join("dest_dir").to_string_lossy().into_owned();

    connection
        .move_entry(
            work.join("file.txt").to_string_lossy().into_owned(),
            dest.clone(),
        )
        .await
        .unwrap();
    assert!(!work.join("file.txt").exists());
    assert_eq!(
        fs::read(work.join("dest_dir/file.txt")).unwrap(),
        b"moved file"
    );

    connection
        .move_entry(
            work.join("src_dir").to_string_lossy().into_owned(),
            dest.clone(),
        )
        .await
        .unwrap();
    assert!(!work.join("src_dir").exists());
    assert_eq!(
        fs::read(work.join("dest_dir/src_dir/nested.txt")).unwrap(),
        b"nested"
    );

    assert!(matches!(
        connection
            .move_entry(
                work.join("existing.txt").to_string_lossy().into_owned(),
                dest.clone(),
            )
            .await,
        Err(ConnectError::AlreadyExists)
    ));
    assert_eq!(
        fs::read(work.join("dest_dir/existing.txt")).unwrap(),
        b"keep"
    );
    assert_eq!(fs::read(work.join("existing.txt")).unwrap(), b"incoming");

    let moved_dir = work.join("dest_dir/src_dir");
    assert!(matches!(
        connection
            .move_entry(
                moved_dir.to_string_lossy().into_owned(),
                moved_dir.join("child").to_string_lossy().into_owned(),
            )
            .await,
        Err(ConnectError::InvalidMoveDestination)
    ));

    let home = connection.home_dir().await.unwrap();
    assert!(matches!(
        connection.move_entry(home, dest).await,
        Err(ConnectError::ProtectedPath)
    ));

    connection.disconnect().await.unwrap();
}

fn mode(path: &Path) -> u32 {
    fs::metadata(path).unwrap().permissions().mode() & 0o7777
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn chmod_changes_files_and_folder_scopes_but_never_symlink_targets() {
    let fixture = Sshd::start("curve25519-sha256");
    let work = fixture.directory.path().join("chmod_work");
    let tree = work.join("tree");
    let sub = tree.join("sub");
    fs::create_dir_all(&sub).unwrap();
    fs::create_dir(work.join("outside_dir")).unwrap();
    let outside_dir = work.join("outside_dir");
    let [single, outside, outside_child, top, inner] = [
        work.join("single"),
        work.join("outside"),
        outside_dir.join("child"),
        tree.join("top"),
        sub.join("inner"),
    ];
    for file in [&single, &outside, &outside_child, &top, &inner] {
        fs::write(file, b"data").unwrap();
        fs::set_permissions(file, fs::Permissions::from_mode(0o644)).unwrap();
    }
    for folder in [&tree, &sub, &outside_dir] {
        fs::set_permissions(folder, fs::Permissions::from_mode(0o755)).unwrap();
    }
    fs::set_permissions(&outside, fs::Permissions::from_mode(0o604)).unwrap();
    std::os::unix::fs::symlink("../outside", tree.join("file_link")).unwrap();
    std::os::unix::fs::symlink("../outside_dir", tree.join("folder_link")).unwrap();
    fixture.allow_writes(&work);
    let connection = fixture.connected(Prompt::new(true)).await;
    let chmod = async |path: &Path, mask: u32, bits: u32, scope: ChmodScope| {
        let job = connection
            .start_chmod(path.to_string_lossy().into_owned(), mask, bits, scope)
            .await
            .unwrap();
        // The running job holds no lock on the connection.
        connection.home_dir().await.unwrap();
        let outcome = job.finish().await.unwrap();
        assert_eq!(job.processed(), outcome.items);
        assert!(!outcome.cancelled);
        outcome
    };

    // An explicit mode, then a partial change that keeps the other bits.
    let outcome = chmod(&single, 0o7777, 0o640, ChmodScope::Selected).await;
    assert_eq!((outcome.items, outcome.failed), (1, 0));
    assert_eq!(mode(&single), 0o640);
    chmod(&single, 0o011, 0o001, ChmodScope::Selected).await;
    assert_eq!(mode(&single), 0o641);

    // The folder alone.
    chmod(&tree, 0o020, 0o020, ChmodScope::Selected).await;
    assert_eq!([mode(&tree), mode(&sub), mode(&top)], [0o775, 0o755, 0o644]);

    // Everything: two folders and two files; both links are skipped.
    let outcome = chmod(&tree, 0o022, 0o002, ChmodScope::Everything).await;
    assert_eq!(
        (outcome.items, outcome.skipped_symlinks, outcome.failed),
        (4, 2, 0)
    );
    assert_eq!([mode(&tree), mode(&sub)], [0o757, 0o757]);
    assert_eq!([mode(&top), mode(&inner)], [0o646, 0o646]);

    let outcome = chmod(&tree, 0o7777, 0o600, ChmodScope::FilesInside).await;
    assert_eq!((outcome.items, outcome.skipped_symlinks), (2, 2));
    assert_eq!([mode(&tree), mode(&sub)], [0o757, 0o757]);
    assert_eq!([mode(&top), mode(&inner)], [0o600, 0o600]);

    let outcome = chmod(&tree, 0o7777, 0o700, ChmodScope::FoldersInside).await;
    assert_eq!((outcome.items, outcome.skipped_symlinks), (1, 2));
    assert_eq!([mode(&tree), mode(&sub)], [0o757, 0o700]);
    assert_eq!([mode(&top), mode(&inner)], [0o600, 0o600]);

    // A link chosen directly is skipped too, whatever the scope.
    for link in ["file_link", "folder_link"] {
        let outcome = chmod(&tree.join(link), 0o7777, 0o777, ChmodScope::Everything).await;
        assert_eq!((outcome.items, outcome.skipped_symlinks), (0, 1));
    }
    assert_eq!(mode(&outside), 0o604);
    assert_eq!(mode(&outside_dir), 0o755);
    assert_eq!(mode(&outside_child), 0o644);

    let outcome = chmod(&work.join("missing"), 0o7777, 0o600, ChmodScope::Selected).await;
    assert_eq!((outcome.items, outcome.failed), (0, 1));
    assert!(outcome.first_error.is_some());
    connection.disconnect().await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn cancelling_a_recursive_chmod_stops_before_the_end() {
    const FOLDERS: u64 = 1_000;
    let fixture = Sshd::start("curve25519-sha256");
    let work = fixture.directory.path().join("chmod_cancel");
    for index in 0..FOLDERS {
        fs::create_dir_all(work.join(index.to_string())).unwrap();
    }
    fixture.allow_writes(&work);
    let connection = fixture.connected(Prompt::new(true)).await;
    let job = connection
        .start_chmod(
            work.to_string_lossy().into_owned(),
            0o7777,
            0o700,
            ChmodScope::FoldersInside,
        )
        .await
        .unwrap();
    job.cancel();
    let outcome = tokio::time::timeout(Duration::from_secs(20), job.finish())
        .await
        .expect("cancelled walk did not end")
        .unwrap();
    assert!(outcome.cancelled);
    assert!(outcome.items < FOLDERS);
    // The connection stays usable.
    connection.home_dir().await.unwrap();
    connection.disconnect().await.unwrap();
}

struct RestoreDirPermissions(PathBuf);

impl Drop for RestoreDirPermissions {
    fn drop(&mut self) {
        let _ = fs::set_permissions(&self.0, fs::Permissions::from_mode(0o755));
    }
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs OpenSSH >= 9.9 sshd; run by the SSH integration CI job"]
async fn retry_upload_cleans_leftover_partial_and_flags_truncated_overwrite() {
    let fixture = Sshd::start("curve25519-sha256");
    let remote = fixture.directory.path().join("remote");
    fs::create_dir(&remote).unwrap();
    fixture.allow_writes(&remote);
    let staging = tempfile::tempdir().unwrap();
    let connection = fixture.connected(Prompt::new(true)).await;

    // Part 1: an earlier upload leaves its .vela-part behind when cleanup is blocked;
    // a fresh upload refuses to touch it, while retry_upload with the job's leftovers cleans it.
    let part_source = staging.path().join("part.bin");
    fs::File::create(&part_source)
        .unwrap()
        .set_len(1024 * 1024 * 1024)
        .unwrap();
    let partial = remote.join(".part.bin.vela-part");
    let job = connection
        .upload(
            vec![part_source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
        )
        .await
        .unwrap();
    let dir_guard = loop {
        let event = tokio::time::timeout(Duration::from_secs(30), job.next_event())
            .await
            .unwrap()
            .expect("closed before upload progress");
        if matches!(event, TransferEvent::Progress { bytes } if bytes > 0) {
            assert!(partial.exists(), "expected active remote partial file");
            fs::set_permissions(&remote, fs::Permissions::from_mode(0o555)).unwrap();
            let guard = RestoreDirPermissions(remote.clone());
            job.cancel();
            break guard;
        }
        assert!(!matches!(event, TransferEvent::Finished { .. }));
    };
    let events = transfer_events(&job).await;
    drop(dir_guard);
    assert!(matches!(
        events.last(),
        Some(TransferEvent::Finished {
            status: TransferStatus::Cancelled,
            ..
        })
    ));
    assert!(
        partial.exists(),
        "read-only directory should leave the earlier attempt's partial file behind"
    );
    let leftovers = job.leftovers();
    fs::write(&part_source, b"recovered partial").unwrap();

    // A fresh upload without leftovers must not remove someone else's .vela-part.
    let fresh_job = connection
        .upload(
            vec![part_source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
        )
        .await
        .unwrap();
    let fresh_events = transfer_events(&fresh_job).await;
    assert!(matches!(
        fresh_events.last(),
        Some(TransferEvent::Finished {
            status: TransferStatus::CompletedWithErrors,
            errors: 1,
            ..
        })
    ));
    assert!(partial.exists());

    // Retrying with the original job's leftovers removes that partial and finishes cleanly.
    let retry_job = connection
        .retry_upload(
            vec![part_source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
            leftovers,
        )
        .await
        .unwrap();
    assert_download_completed(&transfer_events(&retry_job).await, 0);
    assert_eq!(
        fs::read(remote.join("part.bin")).unwrap(),
        b"recovered partial"
    );
    assert!(!partial.exists());

    // Part 2: cancelling an in-place overwrite leaves the target truncated;
    // retry_upload flags Conflict.incomplete = true and recovers on Overwrite.
    let target = remote.join("overwrite.bin");
    fs::write(&target, b"original").unwrap();
    fixture.allow_writes(&target);
    let overwrite_source = staging.path().join("overwrite.bin");
    fs::File::create(&overwrite_source)
        .unwrap()
        .set_len(1024 * 1024 * 1024)
        .unwrap();
    let overwrite_job = connection
        .upload(
            vec![overwrite_source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
        )
        .await
        .unwrap();
    let mut saw_initial_conflict = false;
    loop {
        let event = tokio::time::timeout(Duration::from_secs(30), overwrite_job.next_event())
            .await
            .unwrap()
            .expect("closed before overwrite progress");
        match event {
            TransferEvent::Conflict {
                name,
                incomplete,
                can_overwrite,
                ..
            } => {
                assert_eq!(name, "overwrite.bin");
                assert!(!incomplete);
                assert!(can_overwrite);
                saw_initial_conflict = true;
                overwrite_job
                    .answer_conflict(ConflictChoice::Overwrite, false)
                    .unwrap();
            }
            TransferEvent::Progress { bytes } if bytes > 0 => {
                overwrite_job.cancel();
                break;
            }
            TransferEvent::Finished { .. } => panic!("overwrite finished before cancellation"),
            _ => {}
        }
    }
    assert!(saw_initial_conflict);
    let overwrite_events = transfer_events(&overwrite_job).await;
    assert!(overwrite_events.iter().any(|event| matches!(
        event,
        TransferEvent::Item {
            kind: TransferItemKind::Incomplete,
            ..
        }
    )));
    let overwrite_leftovers = overwrite_job.leftovers();
    fs::write(&overwrite_source, b"complete overwrite").unwrap();

    let overwrite_retry = connection
        .retry_upload(
            vec![overwrite_source.to_string_lossy().into()],
            remote.to_string_lossy().into(),
            overwrite_leftovers,
        )
        .await
        .unwrap();
    let mut saw_incomplete_conflict = false;
    let mut retry_events = Vec::new();
    while let Some(event) =
        tokio::time::timeout(Duration::from_secs(30), overwrite_retry.next_event())
            .await
            .expect("retry conflict timed out")
    {
        if let TransferEvent::Conflict {
            name,
            incomplete,
            can_overwrite,
            ..
        } = &event
        {
            assert_eq!(name, "overwrite.bin");
            assert!(*incomplete, "retry must flag the truncated overwrite");
            assert!(*can_overwrite);
            saw_incomplete_conflict = true;
            overwrite_retry
                .answer_conflict(ConflictChoice::Overwrite, false)
                .unwrap();
        }
        retry_events.push(event);
    }
    assert!(saw_incomplete_conflict);
    assert_download_completed(&retry_events, 0);
    assert_eq!(fs::read(&target).unwrap(), b"complete overwrite");

    connection.disconnect().await.unwrap();
}

struct TestPasswordPrompt {
    answer: Option<String>,
    calls: AtomicUsize,
    retries: std::sync::Mutex<Vec<bool>>,
}

impl TestPasswordPrompt {
    fn new(answer: Option<&str>) -> Arc<Self> {
        Arc::new(Self {
            answer: answer.map(str::to_owned),
            calls: AtomicUsize::new(0),
            retries: std::sync::Mutex::new(Vec::new()),
        })
    }

    fn calls(&self) -> usize {
        self.calls.load(Ordering::SeqCst)
    }

    fn retries(&self) -> Vec<bool> {
        self.retries.lock().unwrap().clone()
    }
}

#[async_trait::async_trait]
impl PasswordPrompt for TestPasswordPrompt {
    async fn request_password(
        &self,
        host: String,
        port: u16,
        user: String,
        retry: bool,
    ) -> Option<String> {
        assert_eq!(host, "127.0.0.1");
        assert_ne!(port, 22);
        assert!(!user.is_empty());
        self.calls.fetch_add(1, Ordering::SeqCst);
        self.retries.lock().unwrap().push(retry);
        self.answer.clone()
    }
}

#[tokio::test]
#[ignore = "requires an OpenSSH 10 sshd in CI"]
async fn password_host_key_rejection_never_prompts_for_password() {
    let sshd = Sshd::start_password("mlkem768x25519-sha256");
    let known_hosts = sshd.directory.path().join("known_hosts");
    let host_prompt = Prompt::new(false);
    let password_prompt = TestPasswordPrompt::new(Some("not-used"));
    let result = connect_with_password(
        sshd.target(&known_hosts),
        password_prompt.clone(),
        host_prompt.clone(),
    )
    .await;
    assert!(matches!(result, Err(ConnectError::HostKeyRejected)));
    assert_eq!(host_prompt.calls(), 1);
    assert_eq!(password_prompt.calls(), 0);
}

#[tokio::test]
#[ignore = "requires an OpenSSH 10 sshd in CI"]
async fn password_cancel_returns_auth_cancelled() {
    let sshd = Sshd::start_password("mlkem768x25519-sha256");
    let known_hosts = sshd.directory.path().join("known_hosts");
    let host_prompt = Prompt::new(true);
    let password_prompt = TestPasswordPrompt::new(None);
    let result = connect_with_password(
        sshd.target(&known_hosts),
        password_prompt.clone(),
        host_prompt.clone(),
    )
    .await;
    assert!(matches!(result, Err(ConnectError::AuthCancelled)));
    assert_eq!(host_prompt.calls(), 1);
    assert_eq!(password_prompt.calls(), 1);
    assert_eq!(password_prompt.retries(), vec![false]);
}

#[tokio::test]
#[ignore = "requires an OpenSSH 10 sshd in CI"]
async fn password_wrong_retries_then_fails_auth() {
    let sshd = Sshd::start_password("mlkem768x25519-sha256");
    let known_hosts = sshd.directory.path().join("known_hosts");
    let host_prompt = Prompt::new(true);
    let password_prompt = TestPasswordPrompt::new(Some("wrong-password"));
    let result = connect_with_password(
        sshd.target(&known_hosts),
        password_prompt.clone(),
        host_prompt.clone(),
    )
    .await;
    assert!(matches!(result, Err(ConnectError::AuthFailed)));
    assert_eq!(host_prompt.calls(), 1);
    assert_eq!(password_prompt.calls(), 3);
    assert_eq!(password_prompt.retries(), vec![false, true, true]);
}
