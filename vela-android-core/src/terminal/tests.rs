use std::time::Duration;

use alacritty_terminal::term::cell::Flags;
use alacritty_terminal::term::color::Colors;
use alacritty_terminal::vte::ansi::{Color, NamedColor, Rgb};

use super::*;

fn size() -> WindowSize {
    WindowSize {
        num_cols: 12,
        num_lines: 4,
        cell_width: 8,
        cell_height: 16,
    }
}

fn terminal() -> Terminal {
    let (commands, _) = mpsc::channel(16);
    let (shutdown, _) = watch::channel(false);
    Terminal {
        shared: Arc::new(Shared {
            model: Mutex::new(Model::new(size())),
            update: Notify::new(),
            finished: Notify::new(),
        }),
        commands,
        shutdown,
    }
}

fn feed(terminal: &Terminal, bytes: &[u8]) -> Vec<Vec<u8>> {
    terminal.shared.change(|model| model.feed(bytes))
}

#[test]
fn cursor_keys_use_current_mode_and_xterm_modifier_parameters() {
    for (key, final_byte) in [
        (TerminalKey::Up, 'A'),
        (TerminalKey::Down, 'B'),
        (TerminalKey::Right, 'C'),
        (TerminalKey::Left, 'D'),
        (TerminalKey::Home, 'H'),
        (TerminalKey::End, 'F'),
    ] {
        for mode in [TermMode::empty(), TermMode::APP_CURSOR] {
            for bits in 0..8 {
                let modifiers = TerminalModifiers {
                    shift: bits & 1 != 0,
                    alt: bits & 2 != 0,
                    control: bits & 4 != 0,
                };
                let expected = if bits != 0 {
                    format!("\x1b[1;{}{final_byte}", bits + 1)
                } else if mode.contains(TermMode::APP_CURSOR) {
                    format!("\x1bO{final_byte}")
                } else {
                    format!("\x1b[{final_byte}")
                };
                assert_eq!(
                    keys::encode(key.clone(), modifiers, mode).unwrap(),
                    expected.as_bytes()
                );
            }
        }
    }
}

#[test]
fn function_and_editing_keys_have_normal_and_modified_sequences() {
    let sequences = [
        "OP", "OQ", "OR", "OS", "[15~", "[17~", "[18~", "[19~", "[20~", "[21~", "[23~", "[24~",
    ];
    for (index, sequence) in sequences.iter().enumerate() {
        let key = TerminalKey::Function {
            number: index as u8 + 1,
        };
        assert_eq!(
            keys::encode(key.clone(), TerminalModifiers::default(), TermMode::empty()).unwrap(),
            format!("\x1b{sequence}").as_bytes()
        );
        let expected = if index < 4 {
            format!("\x1b[1;5{}", char::from(b'P' + index as u8))
        } else {
            format!("\x1b{};5~", sequence.trim_end_matches('~'))
        };
        assert_eq!(
            keys::encode(
                key,
                TerminalModifiers {
                    control: true,
                    ..TerminalModifiers::default()
                },
                TermMode::empty(),
            )
            .unwrap(),
            expected.as_bytes()
        );
    }
    for (key, number) in [
        (TerminalKey::Insert, 2),
        (TerminalKey::Delete, 3),
        (TerminalKey::PageUp, 5),
        (TerminalKey::PageDown, 6),
    ] {
        assert_eq!(
            keys::encode(
                key,
                TerminalModifiers {
                    alt: true,
                    ..TerminalModifiers::default()
                },
                TermMode::APP_CURSOR,
            )
            .unwrap(),
            format!("\x1b[{number};3~").as_bytes()
        );
    }
}

#[test]
fn control_alt_basic_and_application_keypad_keys() {
    for (text, byte) in [
        ("a", 1),
        ("Z", 26),
        ("@", 0),
        (" ", 0),
        ("[", 27),
        ("\\", 28),
        ("]", 29),
        ("^", 30),
        ("_", 31),
        ("?", 127),
    ] {
        assert_eq!(
            keys::encode(
                TerminalKey::Text { text: text.into() },
                TerminalModifiers {
                    alt: true,
                    control: true,
                    ..TerminalModifiers::default()
                },
                TermMode::empty(),
            )
            .unwrap(),
            [27, byte]
        );
    }
    for (key, modifiers, expected) in [
        (TerminalKey::Escape, TerminalModifiers::default(), "\x1b"),
        (TerminalKey::Enter, TerminalModifiers::default(), "\r"),
        (TerminalKey::Tab, TerminalModifiers::default(), "\t"),
        (TerminalKey::Backspace, TerminalModifiers::default(), "\x7f"),
        (
            TerminalKey::Tab,
            TerminalModifiers {
                shift: true,
                ..TerminalModifiers::default()
            },
            "\x1b[Z",
        ),
        (
            TerminalKey::Backspace,
            TerminalModifiers {
                control: true,
                ..TerminalModifiers::default()
            },
            "\x08",
        ),
    ] {
        assert_eq!(
            keys::encode(key, modifiers, TermMode::empty()).unwrap(),
            expected.as_bytes()
        );
    }
    for (symbol, code, plain) in [
        ("0", 'p', "0"),
        ("9", 'y', "9"),
        (".", 'n', "."),
        ("+", 'k', "+"),
        ("enter", 'M', "\r"),
    ] {
        let key = TerminalKey::Keypad {
            symbol: symbol.into(),
        };
        assert_eq!(
            keys::encode(
                key.clone(),
                TerminalModifiers::default(),
                TermMode::APP_KEYPAD,
            )
            .unwrap(),
            format!("\x1bO{code}").as_bytes()
        );
        assert_eq!(
            keys::encode(key, TerminalModifiers::default(), TermMode::empty()).unwrap(),
            plain.as_bytes()
        );
    }
    assert!(matches!(
        keys::encode(
            TerminalKey::Function { number: 13 },
            TerminalModifiers::default(),
            TermMode::empty(),
        ),
        Err(TerminalError::InvalidKey)
    ));
}

#[test]
fn paste_strips_escape_normalizes_newlines_and_honors_bracket_mode() {
    let input = "a\nb\r\nc\r\x1b[201~d";
    assert_eq!(keys::paste(input, false), b"a\rb\rc\r[201~d");
    assert_eq!(
        keys::paste(input, true),
        b"\x1b[200~a\rb\rc\r[201~d\x1b[201~"
    );
    let mut model = Model::new(size());
    model.feed(b"\x1b[?2004h");
    assert!(model.frame(false).bracketed_paste);
    model.feed(b"\x1b[?2004l");
    assert!(!model.frame(false).bracketed_paste);
}

#[test]
fn damage_returns_only_changed_rows_and_forced_frames_are_complete() {
    let mut model = Model::new(size());
    let first = model.frame(false);
    assert!(first.full);
    assert_eq!(first.rows.len(), 4);
    assert!(model.frame(false).rows.is_empty());
    model.feed(b"\x1b[2;4Habc");
    let frame = model.frame(false);
    assert!(!frame.full);
    assert!(frame.rows.len() <= 2);
    assert!(
        frame
            .rows
            .iter()
            .any(|row| row.row == 1 && row.text.starts_with("   abc"))
    );
    assert_eq!(frame.cursor.column, 6);
    assert_eq!(frame.cursor.row, 1);
    assert!(model.frame(false).rows.is_empty());
    let full = model.frame(true);
    assert!(full.full);
    assert_eq!(full.rows.len(), 4);
    let mut resized = size();
    resized.num_cols = 20;
    model.resize(resized);
    assert!(model.frame(false).full);
}

#[test]
fn wide_and_combining_characters_keep_grid_and_utf8_positions() {
    let mut model = Model::new(size());
    model.feed("A界e\u{301}".as_bytes());
    let frame = model.frame(false);
    let row = &frame.rows[0];
    assert!(row.text.starts_with("A界e\u{301}"));
    let wide = row
        .runs
        .iter()
        .find(|run| run.flags & u32::from(Flags::WIDE_CHAR.bits()) != 0)
        .unwrap();
    assert_eq!(wide.column, 1);
    assert_eq!(wide.text_start, 1);
    assert_eq!(wide.text_end, 4);
    let spacer = row
        .runs
        .iter()
        .find(|run| run.flags & u32::from(Flags::WIDE_CHAR_SPACER.bits()) != 0)
        .unwrap();
    assert_eq!(spacer.column, 2);
    assert_eq!(spacer.text_start, spacer.text_end);
    assert_eq!(row.runs.iter().map(|run| run.columns).sum::<u32>(), 12);
}

#[test]
fn resolves_ansi_cube_grey_truecolor_and_remote_overrides() {
    let palette = TerminalColors::default();
    let mut overrides = Colors::default();
    for (color, expected) in [
        (Color::Named(NamedColor::Red), 0x800000),
        (Color::Indexed(202), 0xff5f00),
        (Color::Indexed(232), 0x080808),
        (Color::Indexed(255), 0xeeeeee),
        (Color::Spec(Rgb { r: 1, g: 2, b: 3 }), 0x010203),
    ] {
        assert_eq!(palette.resolve(color, &overrides), expected);
    }
    overrides[1] = Some(Rgb { r: 4, g: 5, b: 6 });
    assert_eq!(palette.resolve(Color::Indexed(1), &overrides), 0x040506);
    let terminal = terminal();
    terminal.take_frame(false);
    let colors = TerminalColors {
        foreground: 0x112233,
        background: 0x445566,
        cursor: 0x778899,
        ..TerminalColors::default()
    };
    terminal.set_colors(colors).unwrap();
    let frame = terminal.take_frame(false);
    assert!(frame.full);
    assert_eq!(frame.cursor.color, 0x778899);
    assert_eq!(frame.rows[0].runs[0].foreground, 0x112233);
    assert_eq!(frame.rows[0].runs[0].background, 0x445566);
    feed(&terminal, b"\x1b[38;5;202;48;2;1;2;3;1;3;4;7;9mX");
    let frame = terminal.take_frame(false);
    let run = &frame.rows[0].runs[0];
    assert_eq!(run.foreground, 0xff5f00);
    assert_eq!(run.background, 0x010203);
    let expected =
        Flags::BOLD | Flags::ITALIC | Flags::UNDERLINE | Flags::INVERSE | Flags::STRIKEOUT;
    assert_eq!(
        run.flags & u32::from(expected.bits()),
        u32::from(expected.bits())
    );
}

#[test]
fn selection_supports_word_line_reverse_ranges_and_highlight_damage() {
    let terminal = terminal();
    feed(&terminal, b"hello world");
    terminal.take_frame(false);
    terminal.select_start(1, 0, TerminalSelectionKind::Word);
    assert_eq!(terminal.selection_text().as_deref(), Some("hello"));
    let frame = terminal.take_frame(false);
    assert!(frame.full);
    assert!(frame.rows[0].runs[0].selected);
    terminal.select_start(0, 0, TerminalSelectionKind::Simple);
    terminal.select_update(4, 0);
    assert_eq!(terminal.selection_text().as_deref(), Some("hello"));
    terminal.select_start(4, 0, TerminalSelectionKind::Simple);
    terminal.select_update(0, 0);
    assert_eq!(terminal.selection_text().as_deref(), Some("hello"));
    terminal.select_start(3, 0, TerminalSelectionKind::Line);
    assert_eq!(terminal.selection_text().as_deref(), Some("hello world\n"));
    terminal.clear_selection();
    assert!(terminal.selection_text().is_none());
    assert!(terminal.take_frame(false).full);
}

#[test]
fn selection_kind_changes_in_place_and_keeps_the_drag_anchor() {
    let terminal = terminal();
    terminal.select_kind(TerminalSelectionKind::Line);
    assert!(terminal.selection_text().is_none());
    feed(&terminal, b"one two\r\nsix");
    terminal.select_start(1, 0, TerminalSelectionKind::Word);
    terminal.take_frame(false);
    terminal.select_kind(TerminalSelectionKind::Line);
    assert_eq!(terminal.selection_text().as_deref(), Some("one two\n"));
    assert!(terminal.take_frame(false).full);
    terminal.select_update(1, 1);
    assert_eq!(terminal.selection_text().as_deref(), Some("one two\nsix\n"));
    terminal.select_kind(TerminalSelectionKind::Word);
    assert_eq!(terminal.selection_text().as_deref(), Some("one two\nsix"));
}

#[test]
fn scrollback_is_bounded_and_extreme_scroll_deltas_are_safe() {
    let terminal = terminal();
    terminal.set_history_limit(3).unwrap();
    for line in 0..20 {
        feed(&terminal, format!("{line}\r\n").as_bytes());
    }
    assert_eq!(terminal.take_frame(false).scrollback_lines, 3);
    terminal.scroll(i32::MAX);
    terminal.scroll(i32::MAX);
    let frame = terminal.take_frame(false);
    assert!(frame.full);
    assert_eq!(frame.display_offset, 3);
    terminal.scroll(i32::MIN);
    assert_eq!(terminal.take_frame(false).display_offset, 0);
    terminal.scroll(2);
    terminal.scroll_to_bottom();
    assert_eq!(terminal.take_frame(false).display_offset, 0);
    terminal.set_history_limit(0).unwrap();
    assert_eq!(terminal.take_frame(false).scrollback_lines, 0);
    assert!(matches!(
        terminal.set_history_limit(100_001),
        Err(TerminalError::InvalidHistory)
    ));
}

#[test]
fn protocol_replies_use_configured_colors_and_never_access_clipboard() {
    let terminal = terminal();
    let replies = feed(&terminal, b"\x1b[6n\x1b[c\x1b]10;?\x07\x1b[18t");
    assert!(replies.iter().any(|reply| reply == b"\x1b[1;1R"));
    assert!(replies.iter().any(|reply| reply.starts_with(b"\x1b[?")));
    assert!(replies.iter().any(|reply| reply == b"\x1b[8;4;12t"));
    assert!(
        replies
            .iter()
            .any(|reply| String::from_utf8_lossy(reply).contains("rgb:dddd/dddd/dddd"))
    );
    assert!(feed(&terminal, b"\x1b]52;c;?\x07\x1b]52;c;aGVsbG8=\x07").is_empty());
}

#[tokio::test]
async fn updates_coalesce_title_bell_output_and_preserve_exit_status() {
    let terminal = terminal();
    terminal.next_update().await;
    feed(&terminal, b"\x1b]2;server title\x07hello\x07");
    feed(&terminal, b" world");
    let update = terminal.next_update().await;
    assert!(update.output && update.bell && update.title_changed && !update.closed);
    let frame = terminal.take_frame(false);
    assert_eq!(frame.title, "server title");
    assert!(frame.bell);
    assert!(!terminal.take_frame(false).bell);
    assert!(
        tokio::time::timeout(Duration::from_millis(1), terminal.next_update())
            .await
            .is_err()
    );
    feed(&terminal, b"after cancelled waiter");
    assert!(terminal.next_update().await.output);
    terminal.shared.change(|model| model.exit_status = Some(3));
    terminal.shared.finish();
    let update = terminal.next_update().await;
    assert!(update.closed);
    assert_eq!(update.exit_status, Some(3));
    assert!(terminal.next_update().await.closed);
}

#[test]
fn synchronized_output_can_be_flushed_on_timeout_or_close() {
    let mut model = Model::new(size());
    model.feed(b"\x1b[?2026hbuffered");
    assert!(model.sync_deadline().is_some());
    model.flush_sync();
    assert!(model.sync_deadline().is_none());
    assert!(model.frame(false).rows[0].text.starts_with("buffered"));
}

#[test]
fn modes_cursor_and_tabs_are_ready_for_rendering() {
    let mut model = Model::new(size());
    model.feed(b"a\tb\x1b[?1h\x1b=\x1b[?1000h\x1b[5 q");
    let frame = model.frame(false);
    assert!(frame.rows[0].text.starts_with("a       b"));
    assert!(frame.mouse_mode);
    assert_eq!(frame.cursor.shape, TerminalCursorShape::Beam);
    assert!(frame.cursor.blinking && frame.cursor.visible);
    assert!(
        model
            .term
            .mode()
            .contains(TermMode::APP_CURSOR | TermMode::APP_KEYPAD)
    );
    model.feed(b"\x1b[?25l\x1b[?1049h");
    let frame = model.frame(false);
    assert!(!frame.cursor.visible);
    assert!(frame.alternate_screen);
    model.feed(b"\x1b[?1049l");
    assert!(!model.frame(false).alternate_screen);
}

#[test]
fn rejects_invalid_dimensions_colors_and_terminal_types() {
    let mut invalid = size();
    invalid.num_cols = 1;
    assert!(matches!(
        validate_size(invalid),
        Err(TerminalError::InvalidSize)
    ));
    invalid = size();
    invalid.cell_width = u16::MAX;
    assert!(matches!(
        validate_size(invalid),
        Err(TerminalError::InvalidSize)
    ));
    assert!(validate_size(size()).is_ok());
    assert!(validate_term("xterm-256color").is_ok());
    for term in ["", "xterm\nINJECT", "xterm\0", "../../xterm"] {
        assert!(matches!(
            validate_term(term),
            Err(TerminalError::InvalidTerm)
        ));
    }
    let mut colors = TerminalColors::default();
    colors.ansi.pop();
    assert!(matches!(
        colors.validate(),
        Err(TerminalError::InvalidColors)
    ));
    colors.ansi.push(0x1000000);
    assert!(matches!(
        colors.validate(),
        Err(TerminalError::InvalidColors)
    ));
}

#[test]
fn shell_quote_escapes_special_characters_and_preserves_unicode() {
    assert_eq!(shell_quote(""), "''");
    assert_eq!(shell_quote("/home/user"), "'/home/user'");
    assert_eq!(
        shell_quote("/my folder/café 日本語"),
        "'/my folder/café 日本語'"
    );
    assert_eq!(
        shell_quote("it's!\\here\"ok"),
        "'it'\\''s'\\!''\\\\'here\"ok'"
    );
}

#[test]
fn validates_initial_directory_and_builds_start_command() {
    for valid in ["/", "/home/user", "/var/log/my app", "/tmp/it's!\\café"] {
        let command = start_command(valid).unwrap();
        assert_eq!(
            command,
            format!(
                "exec /bin/sh -c 'export COLORTERM=truecolor; cd -- \"$1\" 2>/dev/null; exec \"${{SHELL:-/bin/sh}}\" -l' sh {}",
                shell_quote(valid),
            )
        );
    }
    for invalid in [
        "",
        "relative",
        "./sub",
        "/home/../etc",
        "/..",
        "/tmp/a\nb",
        "/tmp/a\rb",
        "/tmp/a\0b",
    ] {
        assert!(matches!(
            start_command(invalid),
            Err(TerminalError::InvalidDirectory)
        ));
    }
}

#[tokio::test]
async fn dropping_last_handle_signals_channel_cleanup() {
    let mut terminal = terminal();
    let (shutdown, mut receiver) = watch::channel(false);
    terminal.shutdown = shutdown;
    drop(terminal);
    receiver.changed().await.unwrap();
    assert!(*receiver.borrow());
}
