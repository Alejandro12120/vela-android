#![cfg(unix)]

//! CI-only tests. Fixtures run an isolated loopback sshd, never the system service.
use std::fs;
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::os::unix::fs::PermissionsExt;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, Instant};

use russh::keys::signature::Signer as _;
use russh::keys::ssh_key::Signature;
use russh::keys::{Algorithm, PrivateKey};
use tempfile::TempDir;
use vela_android_core::{
    ConnectError, ConnectTarget, Connection, HostKeyPrompt, KeySigner, SecurityLevel, SignerError,
    connect, self_test_signer,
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
                 PasswordAuthentication no\nKbdInteractiveAuthentication no\n\
                 PubkeyAuthentication yes\nAuthenticationMethods publickey\n\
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
    assert!(entries[1].is_dir);
    assert!(!entries[2].is_dir);
    assert_eq!(entries[2].size, Some(3));
    assert_eq!(entries[3].size, Some(5));
    assert!(
        entries
            .iter()
            .all(|entry| entry.modified_epoch_secs.is_some())
    );
    connection.disconnect().await.unwrap();
}
