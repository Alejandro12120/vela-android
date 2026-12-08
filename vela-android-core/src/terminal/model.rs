use std::sync::{Arc, Mutex};
use std::time::Instant;

use alacritty_terminal::Term;
use alacritty_terminal::event::{Event, EventListener, WindowSize};
use alacritty_terminal::grid::Dimensions;
use alacritty_terminal::index::{Column, Line, Point};
use alacritty_terminal::selection::SelectionRange;
use alacritty_terminal::term::cell::Flags;
use alacritty_terminal::term::{Config, Osc52, TermDamage, TermMode};
use alacritty_terminal::vte::ansi::{CursorShape, NamedColor, Processor};

use super::{
    TerminalColors, TerminalCursor, TerminalCursorShape, TerminalFrame, TerminalRow, TerminalRun,
    TerminalUpdate, colors,
};

impl Dimensions for Size {
    fn total_lines(&self) -> usize {
        self.screen_lines()
    }

    fn screen_lines(&self) -> usize {
        usize::from(self.0.num_lines)
    }

    fn columns(&self) -> usize {
        usize::from(self.0.num_cols)
    }
}

struct Size(WindowSize);

#[derive(Clone, Default)]
pub(super) struct Listener(Arc<Mutex<Vec<Event>>>);

impl EventListener for Listener {
    fn send_event(&self, event: Event) {
        if matches!(
            &event,
            Event::PtyWrite(_)
                | Event::ColorRequest(..)
                | Event::TextAreaSizeRequest(_)
                | Event::Title(_)
                | Event::ResetTitle
                | Event::Bell
        ) {
            self.0
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .push(event);
        }
    }
}

pub(super) struct Model {
    pub term: Term<Listener>,
    parser: Processor,
    listener: Listener,
    size: WindowSize,
    pub colors: TerminalColors,
    title: String,
    bell: bool,
    dirty: bool,
    full: bool,
    selection: Option<SelectionRange>,
    pub selection_anchor: Option<Point>,
    pub pending: TerminalUpdate,
    pub closed: bool,
    pub exit_status: Option<u32>,
}

impl Model {
    pub fn new(size: WindowSize) -> Self {
        let listener = Listener::default();
        let config = Config {
            scrolling_history: 10_000,
            osc52: Osc52::Disabled,
            kitty_keyboard: false,
            ..Config::default()
        };
        Self {
            term: Term::new(config, &Size(size), listener.clone()),
            parser: Processor::new(),
            listener,
            size,
            colors: TerminalColors::default(),
            title: String::new(),
            bell: false,
            dirty: true,
            full: true,
            selection: None,
            selection_anchor: None,
            pending: TerminalUpdate {
                output: true,
                ..TerminalUpdate::default()
            },
            closed: false,
            exit_status: None,
        }
    }

    pub fn changed(&mut self) {
        self.dirty = true;
        self.pending.output = true;
    }

    pub fn full_damage(&mut self) {
        self.full = true;
        self.changed();
    }

    pub fn resize(&mut self, size: WindowSize) {
        self.size = size;
        self.term.resize(Size(size));
        self.selection_anchor = None;
        self.full_damage();
    }

    pub fn set_history(&mut self, lines: u32) {
        self.selection_anchor = None;
        self.term.set_options(Config {
            scrolling_history: lines as usize,
            osc52: Osc52::Disabled,
            kitty_keyboard: false,
            ..Config::default()
        });
        self.full_damage();
        // set_options can re-emit the current title, but never needs a transport reply.
        let _ = self.events();
    }

    pub fn point(&self, col: u32, row: u32) -> Point {
        let row = row.min(u32::from(self.size.num_lines - 1)) as i32;
        let column = col.min(u32::from(self.size.num_cols - 1)) as usize;
        let line = row - self.term.grid().display_offset() as i32;
        Point::new(Line(line), Column(column))
    }

    pub fn sync_deadline(&self) -> Option<Instant> {
        self.parser.sync_timeout().sync_timeout()
    }

    pub fn feed(&mut self, bytes: &[u8]) -> Vec<Vec<u8>> {
        let selection = self.term.selection.clone();
        self.parser.advance(&mut self.term, bytes);
        if self.term.selection != selection {
            self.selection_anchor = None;
        }
        self.changed();
        self.events()
    }

    pub fn flush_sync(&mut self) -> Vec<Vec<u8>> {
        let selection = self.term.selection.clone();
        self.parser.stop_sync(&mut self.term);
        if self.term.selection != selection {
            self.selection_anchor = None;
        }
        self.changed();
        self.events()
    }

    fn events(&mut self) -> Vec<Vec<u8>> {
        let events = std::mem::take(
            &mut *self
                .listener
                .0
                .lock()
                .unwrap_or_else(|error| error.into_inner()),
        );
        let mut replies = Vec::new();
        for event in events {
            match event {
                Event::PtyWrite(bytes) => replies.push(bytes.into_bytes()),
                Event::ColorRequest(index, format) => {
                    let color = self.colors.index(index, self.term.colors());
                    replies.push(format(colors::rgb(color)).into_bytes());
                }
                Event::TextAreaSizeRequest(format) => {
                    replies.push(format(self.size).into_bytes());
                }
                Event::Title(title) => {
                    self.title = title.chars().take(1024).collect();
                    self.pending.title_changed = true;
                }
                Event::ResetTitle => {
                    self.title.clear();
                    self.pending.title_changed = true;
                }
                Event::Bell => {
                    self.bell = true;
                    self.pending.bell = true;
                }
                // OSC52 is disabled in Config. Ignore both directions defensively:
                // no remote clipboard read/write and no formatter invocation with local text.
                Event::ClipboardLoad(..) | Event::ClipboardStore(..) => {}
                _ => {}
            }
        }
        replies
    }

    pub fn frame(&mut self, force_full: bool) -> TerminalFrame {
        let selection = self.term.renderable_content().selection;
        let mut full = force_full || self.full || selection != self.selection;
        let damaged = if full {
            (0..self.term.screen_lines()).collect::<Vec<_>>()
        } else if self.dirty {
            match self.term.damage() {
                TermDamage::Full => {
                    full = true;
                    (0..self.term.screen_lines()).collect()
                }
                TermDamage::Partial(lines) => lines.map(|bounds| bounds.line).collect(),
            }
        } else {
            Vec::new()
        };
        let content = self.term.renderable_content();
        let offset = content.display_offset;
        let cursor_row = content.cursor.point.line.0 + offset as i32;
        let cursor = TerminalCursor {
            column: content.cursor.point.column.0 as u32,
            row: cursor_row,
            shape: match content.cursor.shape {
                CursorShape::Block => TerminalCursorShape::Block,
                CursorShape::Underline => TerminalCursorShape::Underline,
                CursorShape::Beam => TerminalCursorShape::Beam,
                CursorShape::HollowBlock => TerminalCursorShape::HollowBlock,
                CursorShape::Hidden => TerminalCursorShape::Hidden,
            },
            visible: content.cursor.shape != CursorShape::Hidden
                && (0..i32::from(self.size.num_lines)).contains(&cursor_row),
            blinking: self.term.cursor_style().blinking,
            color: self
                .colors
                .index(NamedColor::Cursor as usize, content.colors),
        };
        let rows = damaged
            .into_iter()
            .map(|row| self.row(row, offset, selection))
            .collect();
        let frame = TerminalFrame {
            full,
            columns: u32::from(self.size.num_cols),
            screen_rows: u32::from(self.size.num_lines),
            rows,
            cursor,
            display_offset: offset as u32,
            scrollback_lines: self.term.grid().history_size() as u32,
            title: self.title.clone(),
            bell: std::mem::take(&mut self.bell),
            alternate_screen: content.mode.contains(TermMode::ALT_SCREEN),
            bracketed_paste: content.mode.contains(TermMode::BRACKETED_PASTE),
            mouse_mode: content.mode.intersects(TermMode::MOUSE_MODE),
            closed: self.closed,
            exit_status: self.exit_status,
        };
        self.selection = selection;
        self.dirty = false;
        self.full = false;
        self.term.reset_damage();
        frame
    }

    fn row(&self, row: usize, offset: usize, selection: Option<SelectionRange>) -> TerminalRow {
        let mut text = String::new();
        let mut runs: Vec<TerminalRun> = Vec::new();
        for column in 0..self.term.columns() {
            let point = Point::new(Line(row as i32 - offset as i32), Column(column));
            let cell = &self.term.grid()[point];
            let start = text.len() as u32;
            if !cell
                .flags
                .intersects(Flags::WIDE_CHAR_SPACER | Flags::LEADING_WIDE_CHAR_SPACER)
            {
                // Alacritty preserves tab characters for copying; render one blank cell here.
                text.push(if cell.c.is_control() { ' ' } else { cell.c });
                if let Some(zerowidth) = cell.zerowidth() {
                    text.extend(zerowidth);
                }
            }
            let foreground = self.colors.resolve(cell.fg, self.term.colors());
            let background = self.colors.resolve(cell.bg, self.term.colors());
            let underline_color = self.colors.resolve(
                cell.underline_color().unwrap_or(cell.fg),
                self.term.colors(),
            );
            let selected = selection.is_some_and(|selection| {
                selection.contains(point)
                    || (cell.flags.contains(Flags::WIDE_CHAR)
                        && selection.contains(Point::new(point.line, point.column + 1)))
                    || (cell.flags.contains(Flags::WIDE_CHAR_SPACER)
                        && column > 0
                        && selection.contains(Point::new(point.line, point.column - 1)))
            });
            let flags = u32::from(cell.flags.bits());
            if let Some(run) = runs.last_mut()
                && run.foreground == foreground
                && run.background == background
                && run.underline_color == underline_color
                && run.flags == flags
                && run.selected == selected
            {
                run.columns += 1;
                run.text_end = text.len() as u32;
            } else {
                runs.push(TerminalRun {
                    column: column as u32,
                    columns: 1,
                    text_start: start,
                    text_end: text.len() as u32,
                    foreground,
                    background,
                    underline_color,
                    flags,
                    selected,
                });
            }
        }
        TerminalRow {
            row: row as u32,
            text,
            runs,
        }
    }
}
