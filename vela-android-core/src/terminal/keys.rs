// Xterm mappings, following Vela's terminal/keys.rs (GPL-3.0-or-later).
// https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h2-PC-Style-Function-Keys
use alacritty_terminal::term::TermMode;

use super::{TerminalError, TerminalKey, TerminalModifiers};

pub(super) fn encode(
    key: TerminalKey,
    modifiers: TerminalModifiers,
    mode: TermMode,
) -> Result<Vec<u8>, TerminalError> {
    let parameter = 1
        + u8::from(modifiers.shift)
        + 2 * u8::from(modifiers.alt)
        + 4 * u8::from(modifiers.control);
    let modified = parameter != 1;
    let final_byte = match &key {
        TerminalKey::Up => Some('A'),
        TerminalKey::Down => Some('B'),
        TerminalKey::Right => Some('C'),
        TerminalKey::Left => Some('D'),
        TerminalKey::Home => Some('H'),
        TerminalKey::End => Some('F'),
        TerminalKey::Function { number: 1 } => Some('P'),
        TerminalKey::Function { number: 2 } => Some('Q'),
        TerminalKey::Function { number: 3 } => Some('R'),
        TerminalKey::Function { number: 4 } => Some('S'),
        _ => None,
    };
    if let Some(final_byte) = final_byte {
        let sequence = if modified {
            format!("\x1b[1;{parameter}{final_byte}")
        } else if matches!(key, TerminalKey::Function { .. }) || mode.contains(TermMode::APP_CURSOR)
        {
            format!("\x1bO{final_byte}")
        } else {
            format!("\x1b[{final_byte}")
        };
        return Ok(sequence.into_bytes());
    }
    let tilde = match key {
        TerminalKey::Insert => Some(2),
        TerminalKey::Delete => Some(3),
        TerminalKey::PageUp => Some(5),
        TerminalKey::PageDown => Some(6),
        TerminalKey::Function { number: 5 } => Some(15),
        TerminalKey::Function { number: 6 } => Some(17),
        TerminalKey::Function { number: 7 } => Some(18),
        TerminalKey::Function { number: 8 } => Some(19),
        TerminalKey::Function { number: 9 } => Some(20),
        TerminalKey::Function { number: 10 } => Some(21),
        TerminalKey::Function { number: 11 } => Some(23),
        TerminalKey::Function { number: 12 } => Some(24),
        _ => None,
    };
    if let Some(number) = tilde {
        let sequence = if modified {
            format!("\x1b[{number};{parameter}~")
        } else {
            format!("\x1b[{number}~")
        };
        return Ok(sequence.into_bytes());
    }
    let mut bytes = match key {
        TerminalKey::Text { text } => {
            if text.chars().count() != 1 {
                return Err(TerminalError::InvalidKey);
            }
            if modifiers.control {
                let byte = match text.as_bytes() {
                    [b' ' | b'@' | b'`' | b'2'] => 0,
                    [letter @ (b'a'..=b'z' | b'A'..=b'Z')] => letter.to_ascii_uppercase() - b'@',
                    [b'[' | b'{' | b'3'] => 27,
                    [b'\\' | b'|' | b'4'] => 28,
                    [b']' | b'}' | b'5'] => 29,
                    [b'^' | b'~' | b'6'] => 30,
                    [b'_' | b'-' | b'7' | b'/'] => 31,
                    [b'?' | b'8'] => 127,
                    _ => return Err(TerminalError::InvalidKey),
                };
                vec![byte]
            } else {
                // Text is already case/IME resolved by Kotlin; Shift only modifies special keys.
                text.into_bytes()
            }
        }
        TerminalKey::Escape => vec![27],
        TerminalKey::Tab if modifiers.shift => b"\x1b[Z".to_vec(),
        TerminalKey::Tab => vec![9],
        TerminalKey::Backspace => vec![if modifiers.control { 8 } else { 127 }],
        TerminalKey::Enter => vec![13],
        TerminalKey::Keypad { symbol } => {
            let code = match symbol.as_str() {
                _ if symbol.len() == 1 && symbol.as_bytes()[0].is_ascii_digit() => {
                    b'p' + symbol.as_bytes()[0] - b'0'
                }
                "." => b'n',
                "," => b'l',
                "*" => b'j',
                "+" => b'k',
                "-" => b'm',
                "/" => b'o',
                "=" => b'X',
                "enter" => b'M',
                _ => return Err(TerminalError::InvalidKey),
            };
            if mode.contains(TermMode::APP_KEYPAD) {
                return Ok(if modified {
                    format!("\x1bO{parameter}{}", char::from(code)).into_bytes()
                } else {
                    vec![27, b'O', code]
                });
            }
            if symbol == "enter" {
                vec![13]
            } else {
                symbol.into_bytes()
            }
        }
        _ => return Err(TerminalError::InvalidKey),
    };
    if modifiers.alt {
        bytes.insert(0, 27);
    }
    Ok(bytes)
}

pub(super) fn paste(text: &str, bracketed: bool) -> Vec<u8> {
    // Strip ESC even without brackets. In bracketed mode it must never terminate the wrapper.
    let text = text
        .replace('\x1b', "")
        .replace("\r\n", "\r")
        .replace('\n', "\r");
    if bracketed {
        format!("\x1b[200~{text}\x1b[201~").into_bytes()
    } else {
        text.into_bytes()
    }
}
