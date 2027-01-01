use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

use tokio::sync::Mutex;
use tokio::task::JoinHandle;
use vela_core::{Session, permissions};

use crate::{ConnectError, connection::sftp_error};

/// What a permission change reaches when the item is a folder.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ChmodScope {
    /// Only the item itself.
    Selected,
    /// The item and everything inside it.
    Everything,
    /// Files inside the folder, not any folder.
    FilesInside,
    /// Folders inside the folder, not the folder itself or any file.
    FoldersInside,
}

impl From<ChmodScope> for permissions::Scope {
    fn from(scope: ChmodScope) -> Self {
        match scope {
            ChmodScope::Selected => Self::Selected,
            ChmodScope::Everything => Self::Everything,
            ChmodScope::FilesInside => Self::FilesInside,
            ChmodScope::FoldersInside => Self::FoldersInside,
        }
    }
}

#[derive(Debug, PartialEq, Eq, uniffi::Record)]
pub struct ChmodOutcome {
    /// Items examined: changed, already matching or refused by the server.
    pub items: u64,
    /// Symbolic links left alone; neither they nor their targets change.
    pub skipped_symlinks: u64,
    /// Items that could not be changed and folders that could not be listed.
    pub failed: u64,
    /// The first failure's reason, sanitized for display and without its path.
    pub first_error: Option<String>,
    pub cancelled: bool,
}

impl From<permissions::ChmodOutcome> for ChmodOutcome {
    fn from(outcome: permissions::ChmodOutcome) -> Self {
        Self {
            items: outcome.items as u64,
            skipped_symlinks: outcome.skipped_symlinks as u64,
            failed: outcome.errors.len() as u64,
            first_error: outcome
                .errors
                .first()
                .map(|(_, reason)| vela_core::text::visible(reason).into_owned()),
            cancelled: outcome.cancelled,
        }
    }
}

/// The bits to change, limited to permission and special bits. An empty change is an error.
pub(crate) fn mode_change(mask: u32, bits: u32) -> Result<permissions::ModeChange, ConnectError> {
    let change = permissions::ModeChange::new(mask, bits);
    if change.is_empty() {
        Err(ConnectError::InvalidPermissions)
    } else {
        Ok(change)
    }
}

type Task = JoinHandle<Result<permissions::ChmodOutcome, vela_core::Error>>;

/// A permission change that is already running. Dropping it cancels what is left.
#[derive(uniffi::Object)]
pub struct ChmodJob {
    cancel: Arc<AtomicBool>,
    processed: Arc<AtomicU64>,
    task: Mutex<Option<Task>>,
}

impl ChmodJob {
    /// Must be called within a Tokio runtime.
    pub(crate) fn start(
        session: Session,
        path: PathBuf,
        change: permissions::ModeChange,
        scope: ChmodScope,
    ) -> Self {
        let cancel = Arc::new(AtomicBool::new(false));
        let processed = Arc::new(AtomicU64::new(0));
        let stop = cancel.clone();
        let count = processed.clone();
        let task = tokio::spawn(async move {
            session
                .chmod_tree(vec![path], change, scope.into(), stop, move |items| {
                    count.store(items as u64, Ordering::Relaxed);
                })
                .await
        });
        Self {
            cancel,
            processed,
            task: Mutex::new(Some(task)),
        }
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl ChmodJob {
    /// Waits for the change to end. Failures of single items are in the outcome; an error
    /// means the walk itself was lost. The outcome is returned once.
    pub async fn finish(&self) -> Result<ChmodOutcome, ConnectError> {
        let mut task = self.task.lock().await;
        let running = task.as_mut().ok_or_else(|| ConnectError::Sftp {
            message: "The permission change already finished".into(),
        })?;
        let result = running.await;
        *task = None;
        match result {
            Ok(result) => result.map(Into::into).map_err(sftp_error),
            Err(_) => Err(ConnectError::Sftp {
                message: "The SFTP operation failed".into(),
            }),
        }
    }

    /// Items examined so far.
    pub fn processed(&self) -> u64 {
        self.processed.load(Ordering::Relaxed)
    }

    /// Stops between items. Items already changed keep their new permissions.
    pub fn cancel(&self) {
        self.cancel.store(true, Ordering::Relaxed);
    }
}

impl Drop for ChmodJob {
    fn drop(&mut self) {
        self.cancel();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scopes_map_one_to_one_to_the_core() {
        let scopes = [
            ChmodScope::Selected,
            ChmodScope::Everything,
            ChmodScope::FilesInside,
            ChmodScope::FoldersInside,
        ];
        assert_eq!(
            scopes.map(permissions::Scope::from),
            permissions::Scope::ALL
        );
    }

    #[test]
    fn changes_keep_only_permission_bits_and_refuse_an_empty_mask() {
        let change = mode_change(0o100022, 0o100777).unwrap();
        assert_eq!((change.mask, change.bits), (0o022, 0o022));
        assert_eq!(change.apply(0o100644), 0o666);
        let explicit = mode_change(u32::MAX, 0o42755).unwrap();
        assert_eq!((explicit.mask, explicit.bits), (0o7777, 0o2755));
        for mask in [0, 0o170000] {
            assert!(matches!(
                mode_change(mask, 0o777),
                Err(ConnectError::InvalidPermissions)
            ));
        }
    }

    #[test]
    fn outcomes_count_failures_and_sanitize_only_the_first_reason() {
        assert_eq!(
            ChmodOutcome::from(permissions::ChmodOutcome::default()),
            ChmodOutcome {
                items: 0,
                skipped_symlinks: 0,
                failed: 0,
                first_error: None,
                cancelled: false,
            }
        );
        assert_eq!(
            ChmodOutcome::from(permissions::ChmodOutcome {
                items: 12,
                skipped_symlinks: 3,
                errors: vec![
                    ("/private/name".into(), "Not\n\u{202e}permitted".into()),
                    ("/other".into(), "Second".into()),
                ],
                cancelled: true,
            }),
            ChmodOutcome {
                items: 12,
                skipped_symlinks: 3,
                failed: 2,
                first_error: Some(r"Not\u{a}\u{202e}permitted".into()),
                cancelled: true,
            }
        );
    }

    #[tokio::test]
    async fn a_job_reports_progress_once_and_cancels_when_dropped() {
        let cancel = Arc::new(AtomicBool::new(false));
        let job = ChmodJob {
            cancel: cancel.clone(),
            processed: Arc::new(AtomicU64::new(7)),
            task: Mutex::new(Some(tokio::spawn(async {
                Ok(permissions::ChmodOutcome {
                    items: 7,
                    ..Default::default()
                })
            }))),
        };
        assert_eq!(job.processed(), 7);
        assert_eq!(job.finish().await.unwrap().items, 7);
        assert!(matches!(job.finish().await, Err(ConnectError::Sftp { .. })));
        assert!(!cancel.load(Ordering::Relaxed));
        drop(job);
        assert!(cancel.load(Ordering::Relaxed));
    }
}
