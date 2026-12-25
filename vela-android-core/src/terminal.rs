//! SSH-backed terminal emulation. There is deliberately no local PTY or clipboard access.
mod colors;
mod keys;
mod model;
mod transport;

#[cfg(test)]
mod tests;

use std::path::{Component, Path};
use std::sync::{Arc, Mutex};

use alacritty_terminal::event::WindowSize;
use alacritty_terminal::grid::{Dimensions, Scroll};
use alacritty_terminal::index::Side;
use alacritty_terminal::selection::{Selection, SelectionType};
use alacritty_terminal::term::TermMode;
use tokio::sync::{Notify, mpsc, oneshot, watch};

use model::Model;
use transport::{Command, Request};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum TerminalError {
    #[error("The terminal is closed")]
    Closed,
    #[error("Use 2..1000 columns, 1..1000 rows and nonzero cells, within 65535 pixels per axis")]
    InvalidSize,
    #[error("Enter a terminal type using 1..64 ASCII letters, digits, hyphens or underscores")]
    InvalidTerm,
    #[error("Enter a valid absolute remote folder without newlines or NUL characters")]
    InvalidDirectory,
    #[error("Unsupported key or control character combination")]
    InvalidKey,
    #[error("Supply sixteen ANSI colors and 24-bit RGB foreground, background and cursor colors")]
    InvalidColors,
    #[error("History cannot exceed 100000 lines")]
    InvalidHistory,
    #[error("A terminal input request cannot exceed 1 MiB")]
    InputTooLarge,
    #[error("The SSH terminal channel failed or the server refused a PTY or shell")]
    Channel,
    #[error("The server did not acknowledge the terminal request in time")]
    Timeout,
}

impl From<russh::Error> for TerminalError {
    fn from(_: russh::Error) -> Self {
        Self::Channel
    }
}

#[derive(Debug, Clone, uniffi::Enum)]
pub enum TerminalKey {
    /// One Unicode scalar, already resolved for case by Kotlin. Use write for IME text.
    Text {
        text: String,
    },
    Escape,
    Tab,
    Backspace,
    Enter,
    Up,
    Down,
    Left,
    Right,
    Home,
    End,
    PageUp,
    PageDown,
    Insert,
    Delete,
    Function {
        number: u8,
    },
    /// "0".."9", ".", ",", "*", "+", "-", "/", "=" or "enter".
    Keypad {
        symbol: String,
    },
}

#[derive(Debug, Clone, Copy, Default, uniffi::Record)]
pub struct TerminalModifiers {
    pub shift: bool,
    pub alt: bool,
    pub control: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TerminalColors {
    pub foreground: u32,
    pub background: u32,
    pub cursor: u32,
    pub ansi: Vec<u32>,
}

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum TerminalSelectionKind {
    Simple,
    Word,
    Line,
}

impl From<TerminalSelectionKind> for SelectionType {
    fn from(kind: TerminalSelectionKind) -> Self {
        match kind {
            TerminalSelectionKind::Simple => Self::Simple,
            TerminalSelectionKind::Word => Self::Semantic,
            TerminalSelectionKind::Line => Self::Lines,
        }
    }
}

#[derive(Debug, PartialEq, Eq, uniffi::Enum)]
pub enum TerminalCursorShape {
    Block,
    Underline,
    Beam,
    HollowBlock,
    Hidden,
}

#[derive(Debug, uniffi::Record)]
pub struct TerminalCursor {
    pub column: u32,
    /// Viewport coordinate; can be outside the visible rows while scrolled back.
    pub row: i32,
    pub shape: TerminalCursorShape,
    pub visible: bool,
    pub blinking: bool,
    pub color: u32,
}

/// A run spans grid columns and a UTF-8 byte range in TerminalRow.text (end exclusive).
/// Wide/leading spacers have empty text. Combining scalars stay with their base cell.
#[derive(Debug, uniffi::Record)]
pub struct TerminalRun {
    pub column: u32,
    pub columns: u32,
    pub text_start: u32,
    pub text_end: u32,
    pub foreground: u32,
    pub background: u32,
    pub underline_color: u32,
    /// Stable bit layout documented in docs/terminal-core.md. Colors are unswapped/undimmed.
    pub flags: u32,
    pub selected: bool,
}

#[derive(Debug, uniffi::Record)]
pub struct TerminalRow {
    pub row: u32,
    pub text: String,
    pub runs: Vec<TerminalRun>,
}

#[derive(Debug, uniffi::Record)]
pub struct TerminalFrame {
    pub full: bool,
    pub columns: u32,
    pub screen_rows: u32,
    pub rows: Vec<TerminalRow>,
    pub cursor: TerminalCursor,
    pub display_offset: u32,
    pub scrollback_lines: u32,
    pub title: String,
    /// Accumulated since the last frame; independent of next_update's bell bit.
    pub bell: bool,
    pub alternate_screen: bool,
    pub bracketed_paste: bool,
    pub mouse_mode: bool,
    pub closed: bool,
    pub exit_status: Option<u32>,
}

/// Coalesced changes since the last next_update call. All bits can be true together.
#[derive(Debug, Clone, Default, uniffi::Record)]
pub struct TerminalUpdate {
    pub output: bool,
    pub bell: bool,
    pub title_changed: bool,
    pub closed: bool,
    pub exit_status: Option<u32>,
}

impl TerminalUpdate {
    fn pending(&self) -> bool {
        self.output || self.bell || self.title_changed || self.closed
    }
}

pub(super) struct Shared {
    model: Mutex<Model>,
    update: Notify,
    finished: Notify,
}

impl Shared {
    fn change<R>(&self, change: impl FnOnce(&mut Model) -> R) -> R {
        let mut model = self.model.lock().unwrap_or_else(|error| error.into_inner());
        let result = change(&mut model);
        drop(model);
        self.update.notify_one();
        result
    }

    fn finish(&self) {
        self.change(|model| {
            model.closed = true;
            model.pending.closed = true;
            model.pending.exit_status = model.exit_status;
        });
        self.finished.notify_waiters();
    }
}

#[derive(uniffi::Object)]
pub struct Terminal {
    shared: Arc<Shared>,
    commands: mpsc::Sender<Request>,
    shutdown: watch::Sender<bool>,
}

impl Terminal {
    pub(crate) async fn open(
        channel: russh::Channel<russh::client::Msg>,
        size: WindowSize,
        term: String,
        start_command: Option<String>,
    ) -> Result<Arc<Self>, TerminalError> {
        let shared = Arc::new(Shared {
            model: Mutex::new(Model::new(size)),
            update: Notify::new(),
            finished: Notify::new(),
        });
        let (commands, receiver) = mpsc::channel(16);
        let (shutdown, shutdown_rx) = watch::channel(false);
        let (ready, opened) = oneshot::channel();
        let terminal = Arc::new(Self {
            shared: shared.clone(),
            commands,
            shutdown,
        });
        // Tasks retain only Shared, never Terminal. Dropping the last foreign handle closes
        // the channel even if output is idle or a write is waiting for SSH window credit.
        tokio::spawn(transport::run(
            channel,
            shared,
            receiver,
            shutdown_rx,
            ready,
            size,
            term,
            start_command,
        ));
        opened.await.map_err(|_| TerminalError::Closed)??;
        Ok(terminal)
    }

    async fn request(&self, command: Command) -> Result<(), TerminalError> {
        if *self.shutdown.borrow() {
            return Err(TerminalError::Closed);
        }
        let (answer, response) = oneshot::channel();
        self.commands
            .send(Request { command, answer })
            .await
            .map_err(|_| TerminalError::Closed)?;
        response.await.map_err(|_| TerminalError::Closed)?
    }
}

pub(crate) fn validate_size(size: WindowSize) -> Result<(), TerminalError> {
    if !(2..=1000).contains(&size.num_cols)
        || !(1..=1000).contains(&size.num_lines)
        || size.cell_width == 0
        || size.cell_height == 0
        || size.num_cols.checked_mul(size.cell_width).is_none()
        || size.num_lines.checked_mul(size.cell_height).is_none()
    {
        Err(TerminalError::InvalidSize)
    } else {
        Ok(())
    }
}

pub(crate) fn validate_term(term: &str) -> Result<(), TerminalError> {
    if term.is_empty()
        || term.len() > 64
        || !term
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || b"-_".contains(&byte))
    {
        Err(TerminalError::InvalidTerm)
    } else {
        Ok(())
    }
}

/// Quote one shell word. Backslash, quote and history expansion characters
/// are escaped outside single quotes to work across OpenSSH login shells.
pub(crate) fn shell_quote(value: &str) -> String {
    let mut quoted = String::from("'");
    for ch in value.chars() {
        if matches!(ch, '\\' | '\'' | '!') {
            quoted.push_str("'\\");
            quoted.push(ch);
            quoted.push('\'');
        } else {
            quoted.push(ch);
        }
    }
    quoted.push('\'');
    quoted
}

pub(crate) fn validate_initial_dir(dir: &str) -> Result<(), TerminalError> {
    if dir.contains(['\n', '\r', '\0']) {
        return Err(TerminalError::InvalidDirectory);
    }
    let path = Path::new(dir);
    if !path.is_absolute() || path.components().any(|part| part == Component::ParentDir) {
        return Err(TerminalError::InvalidDirectory);
    }
    Ok(())
}

pub(crate) fn start_command(dir: &str) -> Result<String, TerminalError> {
    validate_initial_dir(dir)?;
    Ok(format!(
        "exec /bin/sh -c 'export COLORTERM=truecolor; cd -- \"$1\" 2>/dev/null; exec \"${{SHELL:-/bin/sh}}\" -l' sh {}",
        shell_quote(dir),
    ))
}

#[uniffi::export(async_runtime = "tokio")]
impl Terminal {
    /// Raw input/IME bytes. A successful return means queued to russh, not executed remotely.
    pub async fn write(&self, bytes: Vec<u8>) -> Result<(), TerminalError> {
        if bytes.len() > 1024 * 1024 {
            return Err(TerminalError::InputTooLarge);
        }
        self.scroll_to_bottom();
        self.request(Command::Input(bytes)).await
    }

    pub async fn key(
        &self,
        key: TerminalKey,
        modifiers: TerminalModifiers,
    ) -> Result<(), TerminalError> {
        let mode = *self
            .shared
            .model
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .term
            .mode();
        self.write(keys::encode(key, modifiers, mode)?).await
    }

    pub async fn paste(&self, text: String) -> Result<(), TerminalError> {
        if text.len() > 1024 * 1024 - 12 {
            return Err(TerminalError::InputTooLarge);
        }
        let bracketed = self
            .shared
            .model
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .term
            .mode()
            .contains(TermMode::BRACKETED_PASTE);
        self.write(keys::paste(&text, bracketed)).await
    }

    pub async fn resize(
        &self,
        cols: u16,
        rows: u16,
        cell_width_px: u16,
        cell_height_px: u16,
    ) -> Result<(), TerminalError> {
        let size = WindowSize {
            num_cols: cols,
            num_lines: rows,
            cell_width: cell_width_px,
            cell_height: cell_height_px,
        };
        validate_size(size)?;
        self.request(Command::Resize(size)).await
    }

    /// One render consumer per Terminal. Unchanged rows are omitted; metadata is always current.
    pub fn take_frame(&self, force_full: bool) -> TerminalFrame {
        self.shared
            .model
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .frame(force_full)
    }

    pub fn set_colors(&self, colors: TerminalColors) -> Result<(), TerminalError> {
        colors.validate()?;
        self.shared.change(|model| {
            model.colors = colors;
            model.full_damage();
        });
        Ok(())
    }

    pub fn set_history_limit(&self, lines: u32) -> Result<(), TerminalError> {
        if lines > 100_000 {
            return Err(TerminalError::InvalidHistory);
        }
        self.shared.change(|model| model.set_history(lines));
        Ok(())
    }

    /// Positive lines scroll into history, negative lines toward the live screen.
    pub fn scroll(&self, lines: i32) {
        self.shared.change(|model| {
            // Alacritty adds this delta using i32; clamp before passing untrusted FFI input.
            let offset = model.term.grid().display_offset() as i32;
            let history = model.term.grid().history_size() as i32;
            let lines = lines.clamp(-offset, history - offset);
            model.term.scroll_display(Scroll::Delta(lines));
            model.changed();
        });
    }

    pub fn scroll_to_bottom(&self) {
        self.shared.change(|model| {
            model.term.scroll_display(Scroll::Bottom);
            model.changed();
        });
    }

    /// Selection coordinates are zero-based visible cells, clamped to the viewport.
    pub fn select_start(&self, col: u32, row: u32, kind: TerminalSelectionKind) {
        self.shared.change(|model| {
            let point = model.point(col, row);
            let mut selection = Selection::new(kind.into(), point, Side::Left);
            selection.update(point, Side::Right);
            model.term.selection = Some(selection);
            model.selection_anchor = Some(point);
            model.full_damage();
        });
    }

    pub fn select_update(&self, col: u32, row: u32) {
        self.shared.change(|model| {
            let point = model.point(col, row);
            if let Some(anchor) = model.selection_anchor
                && let Some(previous) = model.term.selection.as_ref()
            {
                let reverse = point < anchor;
                let mut selection = Selection::new(
                    previous.ty,
                    anchor,
                    if reverse { Side::Right } else { Side::Left },
                );
                selection.update(point, if reverse { Side::Left } else { Side::Right });
                model.term.selection = Some(selection);
                model.full_damage();
            }
        });
    }

    /// Re-expands the current selection as another kind, keeping its endpoints.
    pub fn select_kind(&self, kind: TerminalSelectionKind) {
        self.shared.change(|model| {
            if let Some(selection) = model.term.selection.as_mut() {
                selection.ty = kind.into();
                model.full_damage();
            }
        });
    }

    pub fn selection_text(&self) -> Option<String> {
        self.shared
            .model
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .term
            .selection_to_string()
    }

    pub fn clear_selection(&self) {
        self.shared.change(|model| {
            if model.term.selection.take().is_some() {
                model.selection_anchor = None;
                model.full_damage();
            }
        });
    }

    /// One async consumer. Cancellation does not consume an update. After closed, stop waiting;
    /// subsequent calls return closed immediately, retaining the remote exit status if supplied.
    pub async fn next_update(&self) -> TerminalUpdate {
        loop {
            let notified = self.shared.update.notified();
            {
                let mut model = self
                    .shared
                    .model
                    .lock()
                    .unwrap_or_else(|error| error.into_inner());
                if model.pending.pending() || model.closed {
                    let mut update = std::mem::take(&mut model.pending);
                    update.closed = model.closed;
                    update.exit_status = model.exit_status;
                    return update;
                }
            }
            notified.await;
        }
    }

    /// Idempotent; closes only this channel. Cleanup has a five-second transport bound.
    pub async fn close_channel(&self) {
        let _ = self.shutdown.send(true);
        loop {
            let notified = self.shared.finished.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if self
                .shared
                .model
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .closed
            {
                return;
            }
            notified.await;
        }
    }
}

impl Drop for Terminal {
    fn drop(&mut self) {
        let _ = self.shutdown.send(true);
    }
}
