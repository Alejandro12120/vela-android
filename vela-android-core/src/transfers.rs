use std::path::Path;

use vela_core::transfer::{self, Answer, Choice, Event, ItemResult, Status};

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

#[derive(uniffi::Object)]
pub struct TransferJob {
    job: transfer::Job,
}

impl TransferJob {
    pub(crate) fn new(job: transfer::Job) -> Self {
        Self { job }
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl TransferJob {
    /// Read serially until None; the worker closes the channel after its final event.
    pub async fn next_event(&self) -> Option<TransferEvent> {
        self.job.events.recv().await.ok().map(map_event)
    }

    pub fn cancel(&self) {
        self.job.cancel.cancel();
    }
}

impl Drop for TransferJob {
    fn drop(&mut self) {
        self.job.cancel.cancel();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
    fn unexpected_staging_conflict_is_cancelled_and_reported_as_failure() {
        let entry = || vela_core::Entry {
            name: "file".into(),
            kind: vela_core::EntryKind::File,
            symlink_target_kind: None,
            size: Some(1),
            mtime: None,
            mode: None,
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
