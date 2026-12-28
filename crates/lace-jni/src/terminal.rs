//! `NativeTerminal.kt`: the grids of open terminals. Rows and columns are cells, and row 0 is the top
//! of the view.

use std::collections::HashMap;
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};
use std::time::Instant;

use jni::errors::Result;
use jni::objects::{JByteArray, JIntArray, JLongArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jfloat, jint, jlong};
use jni::{Env, NativeMethod, native_method};
use lace_term::{Button, Key, Link, Modifiers, Mouse, Palette, Shape, Terminal, Unit};

use crate::{failed, next_handle};

static TERMINALS: LazyLock<Mutex<HashMap<jlong, Arc<Mutex<Terminal>>>>> =
    LazyLock::new(Mutex::default);

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Does nothing when the terminal is closed.
fn with<R: Default>(handle: jlong, action: impl FnOnce(&mut Terminal) -> R) -> R {
    let terminal = lock(&TERMINALS).get(&handle).cloned();
    terminal.map_or_else(R::default, |terminal| action(&mut lock(&terminal)))
}

fn count(value: jint) -> usize {
    usize::try_from(value).unwrap_or(0)
}

/// 16 colors, then the text, the background, and the cursor, as 0xRRGGBB.
fn palette_of<'local>(env: &mut Env<'local>, colors: &JIntArray<'local>) -> Result<Palette> {
    let mut values = [0; 19];
    colors.get_region(env, 0, &mut values)?;
    let values = values.map(|color| color as u32 & 0xff_ffff);
    let mut ansi = [0; 16];
    ansi.copy_from_slice(&values[..16]);
    Ok(Palette {
        ansi,
        foreground: values[16],
        background: values[17],
        cursor: values[18],
    })
}

fn modifiers_of(bits: jint) -> Modifiers {
    Modifiers {
        shift: bits & 1 != 0,
        alt: bits & 2 != 0,
        ctrl: bits & 4 != 0,
    }
}

/// The numbers are listed in `NativeTerminal.kt`.
fn key_of(code: jint) -> Result<Key> {
    const KEYS: [Key; 14] = [
        Key::Enter,
        Key::Tab,
        Key::Escape,
        Key::Backspace,
        Key::Insert,
        Key::Delete,
        Key::Up,
        Key::Down,
        Key::Right,
        Key::Left,
        Key::Home,
        Key::End,
        Key::PageUp,
        Key::PageDown,
    ];
    match count(code) {
        index @ 0..14 => Ok(KEYS[index]),
        index @ 14..26 => Ok(Key::Function(index as u8 - 13)),
        _ => Err(failed(format!("unknown key: {code}"))),
    }
}

/// The fields are listed in `TerminalScreen.kt`.
fn state_of(terminal: &Terminal) -> [jlong; 16] {
    let long = |value: usize| jlong::try_from(value).unwrap_or(jlong::MAX);
    let cursor = terminal.cursor();
    let selection = terminal.selection();
    let flags = [
        terminal.is_full_screen(),
        terminal.takes_mouse(),
        terminal.takes_wheel(),
        terminal.has_bracketed_paste(),
        cursor.blinks,
        selection.is_some(),
    ];
    let [start_row, start_column, end_row, end_column] =
        selection.unwrap_or_default().map(jlong::from);
    [
        terminal.version() as jlong,
        terminal.offset() as jlong,
        long(terminal.rows()),
        long(terminal.columns()),
        long(terminal.history()),
        long(terminal.scrolled()),
        (0..)
            .zip(flags)
            .map(|(bit, is_set)| jlong::from(is_set) << bit)
            .sum(),
        jlong::from(terminal.background()),
        jlong::from(cursor.row),
        long(cursor.column),
        long(cursor.width),
        match cursor.shape {
            Shape::Hidden => 0,
            Shape::Block => 1,
            Shape::Underline => 2,
            Shape::Bar => 3,
        },
        start_row,
        start_column,
        end_row,
        end_column,
    ]
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn open(rows: jint, columns: jint, palette: jint[]) -> jlong,
};

fn open<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    rows: jint,
    columns: jint,
    palette: JIntArray<'local>,
) -> Result<jlong> {
    let palette = palette_of(env, &palette)?;
    let terminal = Terminal::new(count(rows), count(columns), palette);
    let handle = next_handle();
    lock(&TERMINALS).insert(handle, Arc::new(Mutex::new(terminal)));
    Ok(handle)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn close(handle: jlong),
};

fn close<'local>(_env: &mut Env<'local>, _this: JObject<'local>, handle: jlong) -> Result<()> {
    lock(&TERMINALS).remove(&handle);
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn attached(handle: jlong, start: jlong, seen: jlong) -> jboolean,
};

fn attached<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    start: jlong,
    seen: jlong,
) -> Result<jboolean> {
    Ok(with(handle, |terminal| {
        terminal.attached(start.max(0) as u64, seen.max(0) as u64)
    }))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn feed(handle: jlong, output: jbyte[]),
};

fn feed<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    output: JByteArray<'local>,
) -> Result<()> {
    let output = env.convert_byte_array(&output)?;
    with(handle, |terminal| terminal.feed(&output));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn replies(handle: jlong) -> jbyte[],
};

fn replies<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<JByteArray<'local>> {
    let replies = with(handle, Terminal::take_replies);
    env.byte_array_from_slice(&replies)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn notices(handle: jlong, texts: JString[]) -> jboolean,
};

fn notices<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    texts: JObjectArray<'local, JString<'local>>,
) -> Result<jboolean> {
    let notices = with(handle, Terminal::take_notices);
    for (index, text) in [notices.title, notices.copied].into_iter().enumerate() {
        if let Some(text) = text {
            let text = env.new_string(text)?;
            texts.set_element(env, index, &text)?;
        }
    }
    Ok(notices.bell)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn release(handle: jlong) -> jlong,
};

fn release<'local>(_env: &mut Env<'local>, _this: JObject<'local>, handle: jlong) -> Result<jlong> {
    Ok(with(handle, |terminal| {
        let now = Instant::now();
        terminal.release(now);
        let wait = terminal.held_until()?.saturating_duration_since(now);
        Some(wait.as_millis() as jlong + 1)
    })
    .unwrap_or(-1))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn resize(handle: jlong, rows: jint, columns: jint, cell_width: jint, cell_height: jint),
};

fn resize<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    rows: jint,
    columns: jint,
    cell_width: jint,
    cell_height: jint,
) -> Result<()> {
    let short = |value: jint| u16::try_from(value).unwrap_or(0);
    with(handle, |terminal| {
        terminal.resize(
            count(rows),
            count(columns),
            (short(cell_width), short(cell_height)),
        );
    });
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn set_palette(handle: jlong, palette: jint[]),
};

fn set_palette<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    palette: JIntArray<'local>,
) -> Result<()> {
    let palette = palette_of(env, &palette)?;
    with(handle, |terminal| terminal.set_palette(palette));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn state(handle: jlong, out: jlong[]),
};

fn state<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out: JLongArray<'local>,
) -> Result<()> {
    let values = with(handle, |terminal| Some(state_of(terminal)));
    if let Some(values) = values {
        out.set_region(env, 0, &values)?;
    }
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn screen(handle: jlong, above: jboolean, shows_block: jboolean, text: JString[]) -> jint[],
};

fn screen<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    above: jboolean,
    shows_block: jboolean,
    text: JObjectArray<'local, JString<'local>>,
) -> Result<JIntArray<'local>> {
    let Some(screen) = with(handle, |terminal| Some(terminal.screen(above, shows_block))) else {
        return env.new_int_array(0);
    };
    let string = env.new_string(&screen.text)?;
    text.set_element(env, 0, &string)?;
    let data = env.new_int_array(screen.data.len())?;
    data.set_region(env, 0, &screen.data)?;
    Ok(data)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn scroll(handle: jlong, lines: jint),
};

fn scroll<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    lines: jint,
) -> Result<()> {
    with(handle, |terminal| terminal.scroll(lines));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn run(handle: jlong, command: jint),
};

fn run<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    command: jint,
) -> Result<()> {
    with(handle, |terminal| match command {
        0 => terminal.scroll_to_end(),
        1 => terminal.select_all(),
        _ => terminal.clear_selection(),
    });
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn select(handle: jlong, row: jint, x: jfloat, unit: jint),
};

fn select<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    row: jint,
    x: jfloat,
    unit: jint,
) -> Result<()> {
    let unit = match unit {
        0 => Unit::Letter,
        1 => Unit::Word,
        _ => Unit::Line,
    };
    with(handle, |terminal| terminal.select(row, x, unit));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn select_to(handle: jlong, row: jint, x: jfloat),
};

fn select_to<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    row: jint,
    x: jfloat,
) -> Result<()> {
    with(handle, |terminal| terminal.select_to(row, x));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn grab(handle: jlong, is_start: jboolean),
};

fn grab<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    is_start: jboolean,
) -> Result<()> {
    with(handle, |terminal| terminal.grab(is_start));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn selected_text(handle: jlong) -> JString,
};

fn selected_text<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<JString<'local>> {
    env.new_string(with(handle, |terminal| terminal.selected_text()))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn key(handle: jlong, code: jint, modifiers: jint) -> jbyte[],
};

fn key<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    code: jint,
    modifiers: jint,
) -> Result<JByteArray<'local>> {
    let key = key_of(code)?;
    let bytes = with(handle, |terminal| {
        terminal.key(key, modifiers_of(modifiers))
    });
    env.byte_array_from_slice(&bytes)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn text(handle: jlong, typed: JString, modifiers: jint) -> jbyte[],
};

fn text<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    typed: JString<'local>,
    modifiers: jint,
) -> Result<JByteArray<'local>> {
    let text = typed.try_to_string(env)?;
    let bytes = with(handle, |terminal| {
        terminal.text(&text, modifiers_of(modifiers))
    });
    env.byte_array_from_slice(&bytes)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn paste(handle: jlong, text: JString) -> jbyte[],
};

fn paste<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
) -> Result<JByteArray<'local>> {
    let text = text.try_to_string(env)?;
    let bytes = with(handle, |terminal| terminal.paste(&text));
    env.byte_array_from_slice(&bytes)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn mouse(handle: jlong, action: jint, button: jint, row: jint, column: jint, modifiers: jint) -> jbyte[],
};

#[allow(clippy::too_many_arguments, reason = "One call per touch")]
fn mouse<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    action: jint,
    button: jint,
    row: jint,
    column: jint,
    modifiers: jint,
) -> Result<JByteArray<'local>> {
    let action = match action {
        0 => Mouse::Press,
        1 => Mouse::Release,
        _ => Mouse::Move,
    };
    let button = match button {
        0 => Button::Left,
        1 => Button::Middle,
        2 => Button::Right,
        _ => Button::None,
    };
    let bytes = with(handle, |terminal| {
        terminal.mouse(action, button, row, count(column), modifiers_of(modifiers))
    });
    env.byte_array_from_slice(&bytes)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn wheel(handle: jlong, lines: jint, row: jint, column: jint) -> jbyte[],
};

fn wheel<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    lines: jint,
    row: jint,
    column: jint,
) -> Result<JByteArray<'local>> {
    let bytes = with(handle, |terminal| terminal.wheel(lines, row, count(column)));
    env.byte_array_from_slice(&bytes)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn focus(handle: jlong, has_focus: jboolean) -> jbyte[],
};

fn focus<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    has_focus: jboolean,
) -> Result<JByteArray<'local>> {
    let bytes = with(handle, |terminal| terminal.focus(has_focus));
    env.byte_array_from_slice(&bytes)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.terminal.NativeTerminal",
    extern fn link(handle: jlong, row: jint, column: jint) -> JString,
};

fn link<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    row: jint,
    column: jint,
) -> Result<JString<'local>> {
    let link = with(handle, |terminal| terminal.link(row, count(column)));
    env.new_string(match link {
        None => String::new(),
        Some(Link::Url(url)) => format!("url\n{url}"),
        Some(Link::File { path, line, column }) => {
            format!(
                "file\n{path}\n{}\n{}",
                line.unwrap_or(0),
                column.unwrap_or(0)
            )
        }
    })
}
