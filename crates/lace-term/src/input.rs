use alacritty_terminal::term::TermMode;

use crate::Terminal;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Modifiers {
    pub shift: bool,
    pub alt: bool,
    pub ctrl: bool,
}

impl Modifiers {
    /// The number that stands for them in key sequences.
    fn code(self) -> u8 {
        1 + self.shift as u8 + 2 * self.alt as u8 + 4 * self.ctrl as u8
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Key {
    Enter,
    Tab,
    Escape,
    Backspace,
    Insert,
    Delete,
    Up,
    Down,
    Right,
    Left,
    Home,
    End,
    PageUp,
    PageDown,
    /// F1 to F12.
    Function(u8),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Button {
    Left = 0,
    Middle = 1,
    Right = 2,
    /// The pointer moves with no button pressed.
    None = 3,
    WheelUp = 64,
    WheelDown = 65,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mouse {
    Press,
    Release,
    Move,
}

impl Terminal {
    /// The bytes a key sends. They depend on what the program asked for.
    pub fn key(&self, key: Key, modifiers: Modifiers) -> Vec<u8> {
        let Modifiers { shift, alt, ctrl } = modifiers;
        let code = modifiers.code();
        let escaped = |bytes: &[u8]| {
            let mut all = Vec::with_capacity(bytes.len() + 1);
            if alt {
                all.push(0x1b);
            }
            all.extend_from_slice(bytes);
            all
        };
        let letter = |letter: char, is_application: bool| {
            if code > 1 {
                format!("\x1b[1;{code}{letter}").into_bytes()
            } else if is_application {
                format!("\x1bO{letter}").into_bytes()
            } else {
                format!("\x1b[{letter}").into_bytes()
            }
        };
        let number = |number: u8| {
            if code > 1 {
                format!("\x1b[{number};{code}~").into_bytes()
            } else {
                format!("\x1b[{number}~").into_bytes()
            }
        };
        let is_application = self.mode(TermMode::APP_CURSOR);

        match key {
            // Agents take Alt+Enter as a new line in the prompt. Shift+Enter has no code of its own.
            Key::Enter if shift || alt => b"\x1b\r".to_vec(),
            Key::Enter if ctrl => b"\n".to_vec(),
            Key::Enter if self.mode(TermMode::LINE_FEED_NEW_LINE) => b"\r\n".to_vec(),
            Key::Enter => b"\r".to_vec(),
            Key::Tab if shift => b"\x1b[Z".to_vec(),
            Key::Tab => escaped(b"\t"),
            Key::Escape => escaped(b"\x1b"),
            Key::Backspace => escaped(if ctrl { b"\x08" } else { b"\x7f" }),
            Key::Up => letter('A', is_application),
            Key::Down => letter('B', is_application),
            Key::Right => letter('C', is_application),
            Key::Left => letter('D', is_application),
            Key::Home => letter('H', is_application),
            Key::End => letter('F', is_application),
            Key::Insert => number(2),
            Key::Delete => number(3),
            Key::PageUp => number(5),
            Key::PageDown => number(6),
            Key::Function(index @ 1..=4) => letter((b'P' + index - 1) as char, true),
            Key::Function(index @ 5..=12) => {
                number([15, 17, 18, 19, 20, 21, 23, 24][index as usize - 5])
            }
            Key::Function(_) => Vec::new(),
        }
    }

    /// The bytes for typed text. Ctrl and Alt apply to each of its letters.
    pub fn text(&self, text: &str, modifiers: Modifiers) -> Vec<u8> {
        let mut bytes = Vec::with_capacity(text.len());
        for letter in text.chars() {
            if modifiers.alt {
                bytes.push(0x1b);
            }
            match letter {
                '\n' => bytes.push(b'\r'),
                _ => match control(letter).filter(|_| modifiers.ctrl) {
                    Some(byte) => bytes.push(byte),
                    None => bytes.extend_from_slice(letter.encode_utf8(&mut [0; 4]).as_bytes()),
                },
            }
        }
        bytes
    }

    /// The bytes for pasted text. Control characters are left out, because they could end the paste
    /// and then run as commands.
    pub fn paste(&self, text: &str) -> Vec<u8> {
        let text = text.replace("\r\n", "\n");
        let plain = text.chars().filter_map(|letter| match letter {
            '\n' | '\r' => Some('\r'),
            '\t' => Some('\t'),
            letter if letter.is_control() => None,
            letter => Some(letter),
        });
        if self.has_bracketed_paste() {
            let mut all = String::from("\x1b[200~");
            all.extend(plain);
            all.push_str("\x1b[201~");
            all.into_bytes()
        } else {
            plain.collect::<String>().into_bytes()
        }
    }

    /// The bytes that tell the program about a touch, or nothing when it did not ask for them.
    pub fn mouse(
        &self,
        action: Mouse,
        button: Button,
        row: i32,
        column: usize,
        modifiers: Modifiers,
    ) -> Vec<u8> {
        let is_wanted = match action {
            Mouse::Move if button == Button::None => self.mode(TermMode::MOUSE_MOTION),
            Mouse::Move => self
                .term
                .mode()
                .intersects(TermMode::MOUSE_MOTION | TermMode::MOUSE_DRAG),
            _ => self.takes_mouse(),
        };
        if !is_wanted {
            return Vec::new();
        }

        let row = row.clamp(0, self.rows() as i32 - 1) as u32 + 1;
        let column = column.min(self.columns() - 1) as u32 + 1;
        let mut code = button as u32;
        if action == Mouse::Move {
            code += 32;
        }
        let held =
            4 * modifiers.shift as u32 + 8 * modifiers.alt as u32 + 16 * modifiers.ctrl as u32;

        if self.mode(TermMode::SGR_MOUSE) {
            let end = if action == Mouse::Release { 'm' } else { 'M' };
            return format!("\x1b[<{};{column};{row}{end}", code + held).into_bytes();
        }
        if action == Mouse::Release {
            code = Button::None as u32;
        }
        let limit = if self.mode(TermMode::UTF8_MOUSE) {
            2015
        } else {
            223
        };
        if row > limit || column > limit {
            return Vec::new();
        }
        let mut bytes = b"\x1b[M".to_vec();
        for value in [code + held, column, row] {
            let value = value + 32;
            if self.mode(TermMode::UTF8_MOUSE) {
                let letter = char::from_u32(value).unwrap_or(' ');
                bytes.extend_from_slice(letter.encode_utf8(&mut [0; 4]).as_bytes());
            } else {
                bytes.push(value as u8);
            }
        }
        bytes
    }

    /// The bytes for scrolling up by `lines`, or down when negative. Empty when the view itself has
    /// to scroll.
    pub fn wheel(&self, lines: i32, row: i32, column: usize) -> Vec<u8> {
        let one = if self.takes_mouse() {
            let button = if lines > 0 {
                Button::WheelUp
            } else {
                Button::WheelDown
            };
            self.mouse(Mouse::Press, button, row, column, Modifiers::default())
        } else if self.is_full_screen() && self.mode(TermMode::ALTERNATE_SCROLL) {
            let key = if lines > 0 { Key::Up } else { Key::Down };
            self.key(key, Modifiers::default())
        } else {
            return Vec::new();
        };
        one.repeat(lines.unsigned_abs().min(self.rows() as u32) as usize)
    }

    /// True when scrolling goes to the program instead of the history.
    pub fn takes_wheel(&self) -> bool {
        self.takes_mouse() || self.is_full_screen()
    }

    pub fn focus(&self, has_focus: bool) -> Vec<u8> {
        match self.mode(TermMode::FOCUS_IN_OUT) {
            true if has_focus => b"\x1b[I".to_vec(),
            true => b"\x1b[O".to_vec(),
            false => Vec::new(),
        }
    }
}

/// What Ctrl makes of a letter.
fn control(letter: char) -> Option<u8> {
    Some(match letter {
        'a'..='z' | 'A'..='Z' => letter as u8 & 0x1f,
        ' ' | '@' | '2' => 0x00,
        '[' | '3' => 0x1b,
        '\\' | '4' => 0x1c,
        ']' | '5' => 0x1d,
        '^' | '6' => 0x1e,
        '_' | '/' | '-' | '7' => 0x1f,
        '?' | '8' => 0x7f,
        _ => return None,
    })
}
