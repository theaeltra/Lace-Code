use alacritty_terminal::term::color::Colors;
use alacritty_terminal::vte::ansi::{Color, NamedColor, Rgb};

pub(crate) const BACKGROUND: usize = NamedColor::Background as usize;
pub(crate) const CURSOR: usize = NamedColor::Cursor as usize;

/// The colors of the theme, as `0xRRGGBB`.
#[derive(Clone, Copy, Debug)]
pub struct Palette {
    /// The eight normal and the eight bright colors.
    pub ansi: [u32; 16],
    pub foreground: u32,
    pub background: u32,
    pub cursor: u32,
}

impl Palette {
    /// The color with a number as `alacritty_terminal` counts them. A program may have changed it.
    pub(crate) fn indexed(&self, changed: &Colors, index: usize) -> u32 {
        if let Some(color) = changed[index] {
            return number(color);
        }
        match index {
            0..16 => self.ansi[index],
            16..232 => {
                let index = index - 16;
                let level = |step: usize| if step == 0 { 0 } else { 55 + 40 * step as u32 };
                level(index / 36) << 16 | level(index / 6 % 6) << 8 | level(index % 6)
            }
            232..=255 => (8 + 10 * (index as u32 - 232)) * 0x01_01_01,
            BACKGROUND => self.background,
            CURSOR => self.cursor,
            _ => match index.checked_sub(NamedColor::DimBlack as usize) {
                Some(dim @ 0..8) => mix(self.ansi[dim], self.background),
                _ => self.foreground,
            },
        }
    }

    /// Bold text gets the bright variant of the eight normal colors, as in VS Code.
    pub(crate) fn resolve(&self, changed: &Colors, color: Color, is_bold: bool) -> u32 {
        match color {
            Color::Spec(color) => number(color),
            Color::Indexed(index) if is_bold && index < 8 => {
                self.indexed(changed, index as usize + 8)
            }
            Color::Indexed(index) => self.indexed(changed, index as usize),
            Color::Named(name) if is_bold && (name as usize) < 8 => {
                self.indexed(changed, name as usize + 8)
            }
            Color::Named(name) => self.indexed(changed, name as usize),
        }
    }
}

/// `color` faded into `background`.
pub(crate) fn mix(color: u32, background: u32) -> u32 {
    let part = |shift: u32| {
        let of = |color: u32| color >> shift & 0xff;
        ((of(color) * 3 + of(background) * 2) / 5) << shift
    };
    part(16) | part(8) | part(0)
}

fn number(color: Rgb) -> u32 {
    (color.r as u32) << 16 | (color.g as u32) << 8 | color.b as u32
}

pub(crate) fn rgb(color: u32) -> Rgb {
    Rgb {
        r: (color >> 16) as u8,
        g: (color >> 8) as u8,
        b: color as u8,
    }
}
