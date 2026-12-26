# Rust terminal API (phase 3, step 4a)

The terminal core uses `alacritty_terminal =0.26.0` without default features and
`russh =0.66.1`. It consumes SSH channel bytes directly and never creates a local
PTY, spawns a local shell, installs signal handlers or accesses the clipboard.
Alacritty's Unix modules still compile as part of its crate; see the Android
verification notes below. Android UI and foreground-service integration are implemented in step 4b; see the
[Android behavior and device checklist](../README.md).

## Opening and lifetime

Rust signatures exported through UniFFI 0.33.0:

```rust
// Connection methods:
async fn open_terminal(
    &self, cols: u16, rows: u16, cell_width_px: u16, cell_height_px: u16,
    term: Option<String>, initial_dir: Option<String>,
) -> Result<Arc<Terminal>, TerminalError>;

// Terminal methods:
async fn write(&self, bytes: Vec<u8>) -> Result<(), TerminalError>;
async fn key(&self, key: TerminalKey, modifiers: TerminalModifiers)
    -> Result<(), TerminalError>;
async fn paste(&self, text: String) -> Result<(), TerminalError>;
async fn resize(&self, cols: u16, rows: u16, cell_width_px: u16, cell_height_px: u16)
    -> Result<(), TerminalError>;
fn take_frame(&self, force_full: bool) -> TerminalFrame;
fn set_colors(&self, colors: TerminalColors) -> Result<(), TerminalError>;
fn set_history_limit(&self, lines: u32) -> Result<(), TerminalError>;
fn scroll(&self, lines: i32);
fn scroll_to_bottom(&self);
fn select_start(&self, col: u32, row: u32, kind: TerminalSelectionKind);
fn select_update(&self, col: u32, row: u32);
fn select_kind(&self, kind: TerminalSelectionKind);
fn selection_text(&self) -> Option<String>;
fn clear_selection(&self);
async fn next_update(&self) -> TerminalUpdate;
async fn close_channel(&self);
```

UniFFI maps these to camelCase Kotlin methods, `suspend` for async methods,
`UShort` dimensions, `UInt` colors/counts, `Int` scroll deltas, `ByteArray` bytes,
and `TerminalException` with variant classes. `term = null` chooses
`xterm-256color`. Columns must be 2..1000, rows 1..1000, cell sizes nonzero, and
each total pixel dimension at most 65535 (Alacritty's size-report callbacks use
16-bit products). Terminal types accept 1..64 ASCII alphanumerics, `-`, `_`.

Opening requests a new session channel, PTY and shell with acknowledged requests;
PTY/shell acknowledgement has a combined 20-second timeout. Each terminal has
its own parser, grid, input queue and lifetime. Several terminals and the existing
SFTP subsystem share the authenticated SSH transport. Keep the `Connection`
alive; its explicit `disconnect()` closes all channels.

Call `close_channel()` (Kotlin `closeChannel()`; the generated `close()` only frees the handle) before destroying the foreign handle when deterministic cleanup
matters. Close is idempotent and only closes this channel; dropping the final
handle also signals cleanup. Tasks retain terminal state, never the `Terminal`
object, so they cannot keep its foreign handle alive. Input can wait for remote
window credit, but close cancels blocked writes. EOF/close sending has a
five-second bound. SSH EOF is distinct from channel close: the reader continues
to collect the remote exit status. Missing status, disconnection, a signal exit,
or local close leaves `exit_status = None`; no status is invented.

Errors: `Closed`, `InvalidSize`, `InvalidTerm`, `InvalidDirectory`, `InvalidKey`, `InvalidColors`,
`InvalidHistory`, `InputTooLarge`, `Channel`, `Timeout`. These variants have no
payload fields and require no Kotlin `message` rename in `uniffi.toml`.

## Updates and frames

Use one render consumer and one `nextUpdate()` waiter per terminal. Await an
update, schedule a display frame, then call `takeFrame(false)` and replace the
returned rows in a Kotlin row cache. Updates coalesce; rendering need not run for
each SSH packet. `TerminalUpdate` contains independent `output`, `bell`,
`title_changed`, `closed` booleans and nullable `exit_status`. `output` includes
local visual changes such as scrolling/selection/colors. Cancelling a waiter
does not consume an update. After `closed`, render the last frame and stop
waiting: further waits return the retained closed status immediately.

`takeFrame(true)` requests a full snapshot, useful after attaching a new view.
The initial frame, resizing, color/history changes, selection changes and
Alacritty full damage also return a full snapshot. Other frames use Alacritty's
damaged visible rows, then reset its damage. With no visual change, `rows` is
empty. Each returned row replaces its entire width, including trailing blanks.
Metadata is always current:

- `full`, `columns`, `screen_rows`, `rows`;
- `cursor`: `column`, viewport `row`, `shape` (`Block`, `Underline`, `Beam`,
  `HollowBlock`, `Hidden`), `visible`, `blinking`, 24-bit RGB `color`;
- `display_offset` (lines above bottom), `scrollback_lines` (actual stored history);
- `title` (up to 1024 Unicode scalars), `bell`, `alternate_screen`,
  `bracketed_paste`, `mouse_mode`, `closed`, nullable `exit_status`.

Frame `bell` accumulates independently until a frame is taken; waiting for an
update does not clear it. A cursor can be outside the viewport while scrolled
back; use its `visible` flag. Mouse mode is reported for the later UI layer;
this step does not implement mouse-report generation. VTE synchronized output
is flushed at its parser deadline or on close, without a periodic polling task.

`TerminalRow { row, text, runs }` uses zero-based viewport rows. A run contains
`column`, `columns`, `text_start`, `text_end`, `foreground`, `background`,
`underline_color`, `flags`, `selected`. Text ranges are **UTF-8 byte offsets**,
end exclusive, not Kotlin UTF-16 indices: encode the row once to UTF-8 before
slicing/decoding run text. Place runs using their grid columns, not string length.
Wide-character runs carry the glyph at its first column; trailing and leading
wide spacers carry an empty text range but occupy a column. Combining scalars
stay with their base cell. Stored control characters such as tabs render as one
blank cell; selection copying uses the original grid text.

Adjacent cells with identical attributes are merged into runs. The stable flags
are copied from the pinned emulator, with this public layout:

| Bit value | Meaning |
| --- | --- |
| `0x0001` | Inverse |
| `0x0002` | Bold |
| `0x0004` | Italic |
| `0x0008` | Single underline |
| `0x0010` | Wrapped line |
| `0x0020` | Wide character |
| `0x0040` | Wide-character trailing spacer |
| `0x0080` | Dim |
| `0x0100` | Hidden |
| `0x0200` | Strikeout |
| `0x0400` | Leading wide-character spacer |
| `0x0800` | Double underline |
| `0x1000` | Curly underline |
| `0x2000` | Dotted underline |
| `0x4000` | Dashed underline |

Colors arrive resolved but unswapped and undimmed. Apply inverse, dim and hidden
when drawing, then the app's selection/cursor colors. Bold changes font weight;
it does not implicitly select a brighter ANSI color. Selection is a separate
boolean so Kotlin can use Material dynamic selection colors. Clear cached rows
when `full` changes the dimensions and replace all rows in that snapshot.

Android retains a `Picture` per decoded row to avoid recording unchanged text on
every cursor blink. Hardware `drawPicture` is supported since API 23 (minSdk is
33); see [Android's hardware drawing table](https://developer.android.com/develop/ui/views/graphics/hardware-accel#drawing-support).
The view clears its background once, then row pictures draw bounded background
rectangles before glyphs. Never record `drawColor` in a row: it fills the playback
canvas's current clip, so later blank rows erase earlier text. Picture width and
height are metadata, not a row clipping operation. Sources:
[Canvas drawColor/drawPicture](https://developer.android.com/reference/android/graphics/Canvas),
[Picture dimensions](https://developer.android.com/reference/android/graphics/Picture#getHeight()).
Open, surface attachment, color changes and completed resizes explicitly publish
full snapshots on the main thread; native damage notifications still drive the
single consumer for ordinary output and local scrolling.

## Colors, input and selection

Pass Material dynamic foreground/background/cursor colors via
`TerminalColors { foreground, background, cursor, ansi }`; every number is
`0xRRGGBB` and `ansi` must have sixteen entries. Call `setColors` after opening
and whenever the Android color scheme changes. Server OSC palette overrides
are resolved in Rust and take precedence until the server resets them.

Until configured, defaults are foreground/cursor `dddddd`, background `000000`
and this VGA-style ANSI palette, followed by the xterm 6x6x6 color cube and grey
ramp:

```text
000000 800000 008000 808000 000080 800080 008080 c0c0c0
808080 ff0000 00ff00 ffff00 0000ff ff00ff 00ffff ffffff
```

`TerminalKey` supports `Text { text }` (one case-resolved scalar), Escape, Tab,
Backspace, Enter, arrows, Home/End, PageUp/PageDown, Insert/Delete,
`Function { number: 1..12 }` and `Keypad { symbol }` (`0`..`9`, `.`, `,`, `*`,
`+`, `-`, `/`, `=`, `enter`). Modifiers are `shift`, `alt`, `control` booleans.
Cursor keys respect DECCKM; numeric keypad keys respect DECKPAM. Cursor/editing
and function-key modifiers use xterm parameters. Ctrl letters/symbols produce
ASCII control bytes; Alt prefixes text/basic keys with ESC. Text is already case
resolved by Kotlin; Shift is not applied a second time. Enter sends CR,
Backspace DEL (Ctrl-Backspace BS), and Shift-Tab sends the back-tab sequence.
Use `write` for raw/IME input. Successful input means queued to russh, not a
remote execution acknowledgement. Input requests are limited to 1 MiB and
always scroll to the bottom.

`paste` removes ESC to prevent injection of the bracketed-paste terminator,
converts LF and CRLF to CR, and adds bracketed-paste wrappers only when enabled.
Clipboard OSC52 is disabled in Alacritty and both clipboard event directions
are ignored defensively. A remote host can never read or replace the local
clipboard. DA, DSR/cursor reports, color and size queries are sent back over the
same SSH channel without scrolling the view.

History defaults to 10000 lines and can be set to 0..100000. Positive `scroll`
deltas move into history; negative move toward the live screen. Deltas are
clamped before Alacritty adds them, including `Int.MIN_VALUE`/`MAX_VALUE`.

Selection uses clamped visible cell coordinates and inclusive endpoints in
either direction. `Simple` selects cells, `Word` uses Alacritty semantic
boundaries, `Line` expands to logical lines. `selectionText` returns grid text
(including line-selection newline and combining characters), or null.
Scrolling maps visible coordinates into history. Remote grid mutations,
resizing or history changes can invalidate the drag anchor; start a new
selection to continue dragging if it was invalidated. `selectKind` re-expands the
current selection as another kind without moving its endpoints, and does nothing
without a selection. Selection highlighting
is included in damage frames; `clearSelection` also damages the old highlight.

## Sources and CI verification

Reviewed on 2026-12-08. Context7 has Alacritty/russh documentation but did not
have these exact indexed versions, so API details were checked in their
published crate source archives:

- [Alacritty 0.26.0 manifest](https://docs.rs/crate/alacritty_terminal/0.26.0/source/Cargo.toml),
  [Term/damage/config/rendering](https://docs.rs/crate/alacritty_terminal/0.26.0/source/src/term/mod.rs),
  [events](https://docs.rs/crate/alacritty_terminal/0.26.0/source/src/event.rs),
  [cells](https://docs.rs/crate/alacritty_terminal/0.26.0/source/src/term/cell.rs).
- [VTE 0.15.0 processor/synchronized output](https://docs.rs/crate/vte/0.15.0/source/src/ansi.rs).
- [russh 0.66.1 channels](https://docs.rs/crate/russh/0.66.1/source/src/channels/mod.rs):
  `split`, `request_pty`, `request_shell`, `window_change`, `data_bytes`,
  `wait`, `eof`, `close`, `ChannelMsg::{Success,Data,ExtendedData,Eof,ExitStatus,Close}`.
- [Xterm control sequences](https://invisible-island.net/xterm/ctlseqs/ctlseqs.html),
  patch 413 (2026-12-01), and
  [xterm keyboard encoder](https://github.com/ThomasDickey/xterm-snapshots/blob/master/input.c).
  Vela's GPL-3.0-or-later terminal reference in `crates/vela-app/src/terminal`
  supplied keyboard, palette and rendering patterns; its GPUI app is not a dependency.

`default-features = false` disables Alacritty serde, not its Unix modules.
The source support check found explicit Android handling in
[rustix-openpty 0.2.0](https://docs.rs/crate/rustix-openpty/0.2.0/source/src/lib.rs)
(including avoiding an ioctl optimization forbidden by Android seccomp),
[polling 3.8.0](https://docs.rs/crate/polling/3.8.0/source/src/lib.rs) (epoll),
[rustix 1.0.0](https://docs.rs/crate/rustix/1.0.0/source/build.rs), and
[signal-hook 0.4.3](https://docs.rs/crate/signal-hook/0.4.3/source/src/low_level/signal_details.rs)
(64-bit Android follows the normal signal-set implementation). These are the
manifest's baseline versions; CI's lockfile determines resolved transitive
versions. Neither this inspection nor not calling the local PTY API proves
Android linking: both `aarch64-linux-android` and `x86_64-linux-android` builds,
UniFFI generation, host Clippy/tests and the thirty SSH cases remain CI checks.

No local compiler, build, test, lint, formatter or dependency-resolution command
is permitted. The new dependency requires the orchestrator to capture and commit
`Cargo.lock` from CI's `cargo-lock` artifact before the locked jobs can pass.
