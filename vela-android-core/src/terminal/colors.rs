use alacritty_terminal::term::color::{COUNT, Colors};
use alacritty_terminal::vte::ansi::{Color, NamedColor, Rgb};

use super::{TerminalColors, TerminalError};

impl Default for TerminalColors {
    fn default() -> Self {
        Self {
            foreground: 0xdddddd,
            background: 0x000000,
            cursor: 0xdddddd,
            // VGA-style ANSI palette; indices 16..255 use xterm's cube and grey ramp.
            ansi: vec![
                0x000000, 0x800000, 0x008000, 0x808000, 0x000080, 0x800080, 0x008080, 0xc0c0c0,
                0x808080, 0xff0000, 0x00ff00, 0xffff00, 0x0000ff, 0xff00ff, 0x00ffff, 0xffffff,
            ],
        }
    }
}

impl TerminalColors {
    pub(super) fn validate(&self) -> Result<(), TerminalError> {
        if self.ansi.len() != 16
            || [self.foreground, self.background, self.cursor]
                .iter()
                .chain(self.ansi.iter())
                .any(|value| *value > 0xffffff)
        {
            Err(TerminalError::InvalidColors)
        } else {
            Ok(())
        }
    }

    pub(super) fn index(&self, index: usize, overrides: &Colors) -> u32 {
        if index < COUNT
            && let Some(rgb) = overrides[index]
        {
            return rgb_value(rgb);
        }
        match index {
            0..=15 => self.ansi[index],
            16..=231 => {
                let index = (index - 16) as u32;
                let component = |n| if n == 0 { 0 } else { 55 + 40 * n };
                (component(index / 36) << 16)
                    | (component(index / 6 % 6) << 8)
                    | component(index % 6)
            }
            232..=255 => (8 + 10 * (index as u32 - 232)) * 0x010101,
            257 => self.background,
            258 => self.cursor,
            259..=266 => self.ansi[index - 259],
            _ => self.foreground,
        }
    }

    pub(super) fn resolve(&self, color: Color, overrides: &Colors) -> u32 {
        match color {
            Color::Named(NamedColor::BrightForeground | NamedColor::DimForeground) => {
                self.index(NamedColor::Foreground as usize, overrides)
            }
            Color::Named(name) => self.index(name as usize, overrides),
            Color::Indexed(index) => self.index(usize::from(index), overrides),
            Color::Spec(rgb) => rgb_value(rgb),
        }
    }
}

fn rgb_value(rgb: Rgb) -> u32 {
    u32::from_be_bytes([0, rgb.r, rgb.g, rgb.b])
}

pub(super) fn rgb(value: u32) -> Rgb {
    let [_, r, g, b] = value.to_be_bytes();
    Rgb { r, g, b }
}
