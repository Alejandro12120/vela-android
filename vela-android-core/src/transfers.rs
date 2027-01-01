use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use vela_core::EntryKind;
use vela_core::transfer::{self, Answer, Choice, Conflict, Direction, Event, ItemResult, Status};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ConflictChoice {
    Overwrite,
    Skip,
    Rename,
    Cancel,
}

impl From<ConflictChoice> for Choice {
    fn from(choice: ConflictChoice) -> Self {
        match choice {
            ConflictChoice::Overwrite => Self::Overwrite,
            ConflictChoice::Skip => Self::Skip,
            ConflictChoice::Rename => Self::Rename,
            ConflictChoice::Cancel => Self::Cancel,
        }
    }
}

#[derive(Debug, PartialEq, Eq, uniffi::Enum)]
pub enum ConflictItemKind {
    File,
    Directory,
    Symlink,
    Other,
}

impl From<EntryKind> for ConflictItemKind {
    fn from(kind: EntryKind) -> Self {
        match kind {
            EntryKind::File => Self::File,
            EntryKind::Directory => Self::Directory,
            EntryKind::Symlink => Self::Symlink,
            EntryKind::Other => Self::Other,
        }
    }
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum ConflictError {
    #[error("There is no pending conflict")]
    NoPendingConflict,
    #[error("Only a regular file can replace another regular file")]
    CannotOverwrite,
}

fn epoch_secs(time: Option<SystemTime>) -> Option<i64> {
    time.and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .and_then(|duration| i64::try_from(duration.as_secs()).ok())
}

fn can_overwrite(conflict: &Conflict) -> bool {
    conflict.source.kind == EntryKind::File && conflict.existing.kind == EntryKind::File
}

fn conflict_event(conflict: &Conflict) -> TransferEvent {
    let raw_name = name(&conflict.destination);
    TransferEvent::Conflict {
        name: vela_core::text::visible(&raw_name).into_owned(),
        existing_kind: conflict.existing.kind.into(),
        existing_size: conflict.existing.size,
        existing_mtime: epoch_secs(conflict.existing.mtime),
        source_kind: conflict.source.kind.into(),
        source_size: conflict.source.size,
        source_mtime: epoch_secs(conflict.source.mtime),
        can_overwrite: can_overwrite(conflict),
        incomplete: conflict.incomplete,
    }
}

#[derive(Debug, PartialEq, Eq, uniffi::Enum)]
pub enum TransferStatus {
    Queued,
    Preparing,
    Running,
    Completed,
    CompletedWithErrors,
    Cancelled,
    Error,
}

impl From<Status> for TransferStatus {
    fn from(status: Status) -> Self {
        match status {
            Status::Queued => Self::Queued,
            Status::Preparing => Self::Preparing,
            Status::Running => Self::Running,
            Status::Completed => Self::Completed,
            Status::CompletedWithErrors => Self::CompletedWithErrors,
            Status::Cancelled => Self::Cancelled,
            Status::Error => Self::Error,
        }
    }
}

#[derive(Debug, PartialEq, Eq, uniffi::Enum)]
pub enum TransferItemKind {
    Copied,
    Directory,
    Skipped,
    Failed,
    Incomplete,
}

#[derive(Debug, PartialEq, Eq, uniffi::Enum)]
pub enum TransferEvent {
    Conflict {
        name: String,
        existing_kind: ConflictItemKind,
        existing_size: Option<u64>,
        existing_mtime: Option<i64>,
        source_kind: ConflictItemKind,
        source_size: Option<u64>,
        source_mtime: Option<i64>,
        can_overwrite: bool,
        incomplete: bool,
    },
    Status {
        status: TransferStatus,
    },
    Planned {
        files: u64,
        bytes: u64,
    },
    SizeLimit {
        bytes: u64,
    },
    File {
        index: u64,
        name: String,
    },
    /// Cumulative bytes for this entire staging job, never a delta or per-file count.
    Progress {
        bytes: u64,
    },
    Item {
        name: String,
        kind: TransferItemKind,
        message: String,
    },
    Finished {
        status: TransferStatus,
        files: u64,
        bytes: u64,
        copied: u64,
        skipped: u64,
        errors: u64,
    },
}

fn name(path: &Path) -> String {
    path.file_name()
        .unwrap_or(path.as_os_str())
        .to_string_lossy()
        .into_owned()
}

fn map_event(event: Event) -> TransferEvent {
    match event {
        Event::Status(status) => TransferEvent::Status {
            status: status.into(),
        },
        Event::Planned(totals) => TransferEvent::Planned {
            files: totals.files as u64,
            bytes: totals.bytes,
        },
        Event::SizeLimit(bytes) => TransferEvent::SizeLimit { bytes },
        Event::File { index, path } => TransferEvent::File {
            index: index as u64,
            name: name(&path),
        },
        Event::Progress { bytes } => TransferEvent::Progress { bytes },
        Event::Item { source, result, .. } => {
            let (kind, message) = match result {
                ItemResult::Copied => (TransferItemKind::Copied, String::new()),
                ItemResult::Directory => (TransferItemKind::Directory, String::new()),
                ItemResult::Skipped(reason) => (TransferItemKind::Skipped, reason),
                ItemResult::Failed(reason) => (TransferItemKind::Failed, reason),
                ItemResult::Incomplete(reason) => (TransferItemKind::Incomplete, reason),
            };
            TransferEvent::Item {
                name: name(&source),
                kind,
                message,
            }
        }
        Event::Conflict(conflict) => {
            // Staging is private and empty. Never overwrite if that invariant is broken.
            let name = name(&conflict.destination);
            conflict.answer(Answer {
                choice: Choice::Cancel,
                apply_to_all: false,
            });
            TransferEvent::Item {
                name,
                kind: TransferItemKind::Failed,
                message: "Unexpected conflict in private staging; transfer cancelled".into(),
            }
        }
        Event::Finished(summary) => TransferEvent::Finished {
            status: summary.status.into(),
            files: summary.totals.files as u64,
            bytes: summary.totals.bytes,
            copied: summary.copied as u64,
            skipped: summary.skipped as u64,
            errors: summary.errors as u64,
        },
    }
}

fn answer_pending(
    pending: &mut Option<Conflict>,
    choice: ConflictChoice,
    apply_to_all: bool,
) -> Result<(), ConflictError> {
    let conflict = pending.as_ref().ok_or(ConflictError::NoPendingConflict)?;
    if choice == ConflictChoice::Overwrite && !can_overwrite(conflict) {
        return Err(ConflictError::CannotOverwrite);
    }
    if let Some(conflict) = pending.take() {
        conflict.answer(Answer {
            choice: choice.into(),
            apply_to_all,
        });
    }
    Ok(())
}

/// Tracks partial files and truncated overwrites left on a server by an unfinished upload
/// so a later `Connection::retry_upload` can clean up only this job's leftovers.
#[derive(uniffi::Object)]
pub struct TransferLeftovers(pub(crate) transfer::Leftovers);

#[derive(uniffi::Object)]
pub struct TransferJob {
    job: transfer::Job,
    direction: Direction,
    pending: Mutex<Option<Conflict>>,
    cancelled: AtomicBool,
}

impl TransferJob {
    pub(crate) fn new(job: transfer::Job, direction: Direction) -> Self {
        Self {
            job,
            direction,
            pending: Mutex::new(None),
            cancelled: AtomicBool::new(false),
        }
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl TransferJob {
    /// Returns a handle to the job's tracked remote leftovers for `Connection::retry_upload`.
    pub fn leftovers(&self) -> Arc<TransferLeftovers> {
        Arc::new(TransferLeftovers(self.job.leftovers.clone()))
    }

    /// Read serially until None; the worker closes the channel after its final event.
    pub async fn next_event(&self) -> Option<TransferEvent> {
        let event = self.job.events.recv().await.ok()?;
        if let Event::Conflict(conflict) = event {
            if self.direction == Direction::Upload {
                let event = conflict_event(&conflict);
                let mut pending = self
                    .pending
                    .lock()
                    .unwrap_or_else(|error| error.into_inner());
                if !self.cancelled.load(Ordering::Acquire) {
                    *pending = Some(conflict);
                }
                return Some(event);
            }
            return Some(map_event(Event::Conflict(conflict)));
        }
        if matches!(event, Event::Finished(_)) {
            let _ = self
                .pending
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .take();
        }
        Some(map_event(event))
    }

    /// A stale answer is a typed error; an unsafe overwrite leaves the prompt pending.
    pub fn answer_conflict(
        &self,
        choice: ConflictChoice,
        apply_to_all: bool,
    ) -> Result<(), ConflictError> {
        let mut pending = self
            .pending
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        answer_pending(&mut pending, choice, apply_to_all)
    }

    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::Release);
        self.job.cancel.cancel();
        let _ = self
            .pending
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take();
    }
}

impl Drop for TransferJob {
    fn drop(&mut self) {
        self.cancel();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(kind: EntryKind) -> vela_core::Entry {
        vela_core::Entry {
            name: "file".into(),
            kind,
            symlink_target_kind: None,
            size: Some(12),
            mtime: Some(UNIX_EPOCH + std::time::Duration::from_secs(123)),
            mode: None,
            uid: None,
            gid: None,
            owner_name: None,
            group_name: None,
        }
    }

    #[test]
    fn upload_conflict_maps_metadata_and_forwards_each_answer() {
        for (choice, expected) in [
            (ConflictChoice::Overwrite, Choice::Overwrite),
            (ConflictChoice::Skip, Choice::Skip),
            (ConflictChoice::Rename, Choice::Rename),
            (ConflictChoice::Cancel, Choice::Cancel),
        ] {
            let (conflict, answer) = Conflict::new(
                "/remote/file".into(),
                entry(EntryKind::File),
                entry(EntryKind::File),
            );
            assert_eq!(
                conflict_event(&conflict),
                TransferEvent::Conflict {
                    name: "file".into(),
                    existing_kind: ConflictItemKind::File,
                    existing_size: Some(12),
                    existing_mtime: Some(123),
                    source_kind: ConflictItemKind::File,
                    source_size: Some(12),
                    source_mtime: Some(123),
                    can_overwrite: true,
                    incomplete: false,
                }
            );
            let mut pending = Some(conflict);
            answer_pending(&mut pending, choice, true).unwrap();
            let answer = answer.try_recv().unwrap();
            assert_eq!(answer.choice, expected);
            assert!(answer.apply_to_all);
            assert!(matches!(
                answer_pending(&mut pending, choice, false),
                Err(ConflictError::NoPendingConflict)
            ));
        }
    }

    #[test]
    fn rejects_non_file_overwrite_and_dropping_pending_closes_answer() {
        let (conflict, answer) = Conflict::new(
            "/remote/folder".into(),
            entry(EntryKind::File),
            entry(EntryKind::Directory),
        );
        assert!(matches!(
            conflict_event(&conflict),
            TransferEvent::Conflict {
                existing_kind: ConflictItemKind::Directory,
                can_overwrite: false,
                ..
            }
        ));
        let mut pending = Some(conflict);
        assert!(matches!(
            answer_pending(&mut pending, ConflictChoice::Overwrite, false),
            Err(ConflictError::CannotOverwrite)
        ));
        assert!(pending.is_some());
        drop(pending.take());
        assert!(answer.is_closed());
    }

    #[test]
    fn preserves_cumulative_progress_and_summary_counts() {
        for bytes in [12, 42] {
            assert_eq!(
                map_event(Event::Progress { bytes }),
                TransferEvent::Progress { bytes }
            );
        }
        assert_eq!(
            map_event(Event::Finished(transfer::Summary {
                status: Status::CompletedWithErrors,
                totals: transfer::Totals {
                    files: 3,
                    bytes: 42,
                },
                copied: 2,
                skipped: 1,
                errors: 1,
            })),
            TransferEvent::Finished {
                status: TransferStatus::CompletedWithErrors,
                files: 3,
                bytes: 42,
                copied: 2,
                skipped: 1,
                errors: 1,
            }
        );
    }

    #[test]
    fn maps_names_results_planning_and_limits() {
        assert_eq!(
            map_event(Event::Item {
                source: "/tree/link".into(),
                destination: None,
                result: ItemResult::Skipped("Skipped: link to a folder".into()),
            }),
            TransferEvent::Item {
                name: "link".into(),
                kind: TransferItemKind::Skipped,
                message: "Skipped: link to a folder".into(),
            }
        );
        assert_eq!(
            map_event(Event::Planned(transfer::Totals { files: 2, bytes: 9 })),
            TransferEvent::Planned { files: 2, bytes: 9 }
        );
        assert_eq!(
            map_event(Event::SizeLimit(10)),
            TransferEvent::SizeLimit { bytes: 10 }
        );
        assert_eq!(
            map_event(Event::File {
                index: 1,
                path: "/tree/file".into(),
            }),
            TransferEvent::File {
                index: 1,
                name: "file".into(),
            }
        );
    }

    #[test]
    fn upload_conflict_maps_incomplete_flag_and_sanitizes_display_name() {
        let (mut conflict, _answer) = Conflict::new(
            "/remote/part\u{202e}ial\n".into(),
            entry(EntryKind::File),
            entry(EntryKind::File),
        );
        conflict.incomplete = true;
        assert_eq!(
            conflict_event(&conflict),
            TransferEvent::Conflict {
                name: r"part\u{202e}ial\u{a}".into(),
                existing_kind: ConflictItemKind::File,
                existing_size: Some(12),
                existing_mtime: Some(123),
                source_kind: ConflictItemKind::File,
                source_size: Some(12),
                source_mtime: Some(123),
                can_overwrite: true,
                incomplete: true,
            }
        );
    }

    #[test]
    fn unexpected_staging_conflict_is_cancelled_and_reported_as_failure() {
        let entry = || vela_core::Entry {
            name: "file".into(),
            kind: vela_core::EntryKind::File,
            symlink_target_kind: None,
            size: Some(1),
            mtime: None,
            mode: None,
            uid: None,
            gid: None,
            owner_name: None,
            group_name: None,
        };
        let (conflict, answer) = transfer::Conflict::new("/staging/file".into(), entry(), entry());
        assert!(matches!(
            map_event(Event::Conflict(conflict)),
            TransferEvent::Item {
                kind: TransferItemKind::Failed,
                ..
            }
        ));
        let answer = answer.try_recv().unwrap();
        assert_eq!(answer.choice, Choice::Cancel);
        assert!(!answer.apply_to_all);
    }
}
