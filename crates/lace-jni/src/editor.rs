//! `NativeEditor.kt`: open documents. Positions are UTF-16 offsets.

use std::collections::HashMap;
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};

use jni::errors::Result;
use jni::objects::{JByteArray, JIntArray, JLongArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jfloat, jint, jlong};
use jni::{Env, NativeMethod, native_method};
use lace_editor::{Document, Highlighter, Language, LineEnding, Motion, Style, Utf16Pos};

use crate::{failed, next_handle};

type Table<T> = LazyLock<Mutex<HashMap<jlong, Arc<Mutex<T>>>>>;

static DOCUMENTS: Table<Document> = LazyLock::new(Mutex::default);
/// Kept apart, because a highlighter only stops waiting once its document is
/// dropped.
static HIGHLIGHTERS: Table<Highlighter> = LazyLock::new(Mutex::default);

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Does nothing when the document is closed.
fn with<R: Default>(handle: jlong, action: impl FnOnce(&mut Document) -> R) -> R {
    let document = lock(&DOCUMENTS).get(&handle).cloned();
    document.map_or_else(R::default, |document| action(&mut lock(&document)))
}

fn count(value: jint) -> usize {
    usize::try_from(value).unwrap_or(0)
}

fn pos(value: jint) -> Utf16Pos {
    Utf16Pos(count(value))
}

fn int(value: usize) -> jint {
    jint::try_from(value).unwrap_or(jint::MAX)
}

/// The numbers are listed in `NativeEditor.kt`.
fn motion(code: jint, rows: jint) -> Result<Motion> {
    Ok(match code {
        0 => Motion::Left,
        1 => Motion::Right,
        2 => Motion::WordLeft,
        3 => Motion::WordRight,
        4 => Motion::LineStart,
        5 => Motion::LineEnd,
        6 => Motion::Up(count(rows)),
        7 => Motion::Down(count(rows)),
        8 => Motion::DocumentStart,
        9 => Motion::DocumentEnd,
        _ => return Err(failed(format!("unknown motion: {code}"))),
    })
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn styles() -> JString,
};

fn styles<'local>(env: &mut Env<'local>, _this: JObject<'local>) -> Result<JString<'local>> {
    let scopes: Vec<_> = Style::ALL.iter().map(|style| style.scope()).collect();
    env.new_string(scopes.join("\n"))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn open(content: jbyte[], file_name: JString, tab: jint) -> jlong,
};

fn open<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    content: JByteArray<'local>,
    file_name: JString<'local>,
    tab: jint,
) -> Result<jlong> {
    let content = env.convert_byte_array(&content)?;
    let language = Language::from_file_name(&file_name.try_to_string(env)?);
    let Ok((document, highlighter)) = Document::open(&content, language, count(tab).max(1)) else {
        return Ok(0);
    };
    let handle = next_handle();
    lock(&DOCUMENTS).insert(handle, Arc::new(Mutex::new(document)));
    if let Some(highlighter) = highlighter {
        lock(&HIGHLIGHTERS).insert(handle, Arc::new(Mutex::new(highlighter)));
    }
    Ok(handle)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn close(handle: jlong),
};

fn close<'local>(_env: &mut Env<'local>, _this: JObject<'local>, handle: jlong) -> Result<()> {
    let document = lock(&DOCUMENTS).remove(&handle);
    let highlighter = lock(&HIGHLIGHTERS).remove(&handle);
    drop((document, highlighter));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn highlight(handle: jlong) -> jboolean,
};

fn highlight<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<jboolean> {
    let highlighter = lock(&HIGHLIGHTERS).get(&handle).cloned();
    Ok(highlighter.is_some_and(|highlighter| lock(&highlighter).step()))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn state(handle: jlong, out: jlong[]),
};

fn state<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out: JLongArray<'local>,
) -> Result<()> {
    let values: Option<[jlong; 15]> = with(handle, |document| {
        document.refresh();
        let (anchor, head) = document.selection();
        let caret = document.locate(head);
        let composition = document.composition();
        let long = |value: usize| i64::try_from(value).unwrap_or(i64::MAX);
        Some([
            document.version().cast_signed(),
            document.epoch().cast_signed(),
            long(anchor.0),
            long(head.0),
            composition.map_or(-1, |(start, _)| long(start.0)),
            composition.map_or(-1, |(_, end)| long(end.0)),
            long(document.row_count()),
            long(document.width()),
            long(document.line_count()),
            long(caret.row),
            long(caret.x),
            document.is_saved().into(),
            document.can_undo().into(),
            document.can_redo().into(),
            (document.line_ending() == LineEnding::Crlf).into(),
        ])
    });
    match values {
        Some(values) => out.set_region(env, 0, &values),
        None => Ok(()),
    }
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn snapshot(handle: jlong, out: jlong[]) -> jbyte[],
};

/// Only the cheap copy is made under the lock, so typing goes on.
fn snapshot<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    out: JLongArray<'local>,
) -> Result<JByteArray<'local>> {
    let Some(snapshot) = with(handle, |document| Some(document.snapshot())) else {
        return Ok(JByteArray::null());
    };
    out.set_region(env, 0, &[snapshot.state().cast_signed()])?;
    env.byte_array_from_slice(&snapshot.to_bytes())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn mark_saved(handle: jlong, state: jlong),
};

fn mark_saved<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    state: jlong,
) -> Result<()> {
    with(handle, |document| {
        document.mark_saved(state.cast_unsigned())
    });
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn reload(handle: jlong, content: jbyte[], saved: jboolean) -> jboolean,
};

/// False when the content is not UTF-8.
fn reload<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    content: JByteArray<'local>,
    saved: jboolean,
) -> Result<jboolean> {
    let content = env.convert_byte_array(&content)?;
    Ok(with(handle, |document| {
        let replaced = document.replace_all(&content).is_ok();
        if replaced && saved {
            let state = document.snapshot().state();
            document.mark_saved(state);
        }
        replaced
    }))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn language_name(file_name: JString) -> JString,
};

/// Empty for plain text.
fn language_name<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    file_name: JString<'local>,
) -> Result<JString<'local>> {
    let language = Language::from_file_name(&file_name.try_to_string(env)?);
    env.new_string(language.map_or("", Language::name))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn rows(
        handle: jlong,
        first: jint,
        count: jint,
        from_cell: jint,
        to_cell: jint,
        text: JString[],
    ) -> jint[],
};

#[allow(clippy::too_many_arguments, reason = "One call per frame")]
fn rows<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    first: jint,
    rows: jint,
    from_cell: jint,
    to_cell: jint,
    text: JObjectArray<'local, JString<'local>>,
) -> Result<JIntArray<'local>> {
    let found = with(handle, |document| {
        let first = count(first).min(document.row_count().saturating_sub(1));
        Some(document.rows(first..first + count(rows), count(from_cell)..count(to_cell)))
    });
    let Some(found) = found else {
        return env.new_int_array(0);
    };
    let string = env.new_string(&found.text)?;
    text.set_element(env, 0, &string)?;
    let data = env.new_int_array(found.data.len())?;
    data.set_region(env, 0, &found.data)?;
    Ok(data)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn wrap(handle: jlong, columns: jint),
};

/// Zero columns turn wrapping off.
fn wrap<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    columns: jint,
) -> Result<()> {
    let columns = Some(count(columns)).filter(|&columns| columns > 0);
    with(handle, |document| document.set_wrap(columns));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn hit(handle: jlong, row: jint, x: jfloat) -> jint,
};

fn hit<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    row: jint,
    x: jfloat,
) -> Result<jint> {
    Ok(with(handle, |document| int(document.hit(count(row), x).0)))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn locate(handle: jlong, position: jint, out: jint[]),
};

fn locate<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    position: jint,
    out: JIntArray<'local>,
) -> Result<()> {
    let place = with(handle, |document| Some(document.locate(pos(position))));
    match place {
        Some(place) => out.set_region(env, 0, &[int(place.row), int(place.x)]),
        None => Ok(()),
    }
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn select(handle: jlong, anchor: jint, head: jint),
};

fn select<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    anchor: jint,
    head: jint,
) -> Result<()> {
    with(handle, |document| document.select(pos(anchor), pos(head)));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn select_word(handle: jlong, position: jint),
};

fn select_word<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    position: jint,
) -> Result<()> {
    with(handle, |document| document.select_word(pos(position)));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn select_line(handle: jlong, position: jint),
};

fn select_line<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    position: jint,
) -> Result<()> {
    with(handle, |document| document.select_line(pos(position)));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn move_cursor(handle: jlong, motion: jint, rows: jint, extend: jboolean),
};

fn move_cursor<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    code: jint,
    rows: jint,
    extend: jboolean,
) -> Result<()> {
    let motion = motion(code, rows)?;
    with(handle, |document| document.move_cursor(motion, extend));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn delete(handle: jlong, motion: jint),
};

fn delete<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    code: jint,
) -> Result<()> {
    let motion = motion(code, 1)?;
    with(handle, |document| document.delete(motion));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn run(handle: jlong, command: jint),
};

/// Commands without arguments. The numbers are listed in `NativeEditor.kt`.
fn run<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    command: jint,
) -> Result<()> {
    let action: fn(&mut Document) = match command {
        0 => Document::newline,
        1 => Document::tab,
        2 => |document| {
            document.undo();
        },
        3 => |document| {
            document.redo();
        },
        4 => Document::select_all,
        5 => Document::finish_composing,
        _ => return Err(failed(format!("unknown command: {command}"))),
    };
    with(handle, action);
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn insert(handle: jlong, text: JString),
};

fn insert<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
) -> Result<()> {
    let text = text.try_to_string(env)?;
    with(handle, |document| document.insert(&text));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn paste(handle: jlong, text: JString),
};

fn paste<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
) -> Result<()> {
    let text = text.try_to_string(env)?;
    with(handle, |document| document.paste(&text));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn selected_text(handle: jlong) -> JString,
};

fn selected_text<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<JString<'local>> {
    env.new_string(with(handle, |document| document.selected_text()))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn text_before(handle: jlong, length: jint) -> JString,
};

fn text_before<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    length: jint,
) -> Result<JString<'local>> {
    env.new_string(with(handle, |document| document.text_before(count(length))))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn text_after(handle: jlong, length: jint) -> JString,
};

fn text_after<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    length: jint,
) -> Result<JString<'local>> {
    env.new_string(with(handle, |document| document.text_after(count(length))))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn compose(handle: jlong, text: JString, new_cursor: jint),
};

fn compose<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
    new_cursor: jint,
) -> Result<()> {
    let text = text.try_to_string(env)?;
    with(handle, |document| document.compose(&text, new_cursor));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn commit(handle: jlong, text: JString, new_cursor: jint),
};

fn commit<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
    new_cursor: jint,
) -> Result<()> {
    let text = text.try_to_string(env)?;
    with(handle, |document| document.commit(&text, new_cursor));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn compose_region(handle: jlong, start: jint, end: jint),
};

fn compose_region<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    start: jint,
    end: jint,
) -> Result<()> {
    with(handle, |document| {
        document.compose_region(pos(start), pos(end))
    });
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn ime_select(handle: jlong, start: jint, end: jint),
};

fn ime_select<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    start: jint,
    end: jint,
) -> Result<()> {
    with(handle, |document| document.ime_select(pos(start), pos(end)));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn delete_surrounding(
        handle: jlong,
        before: jint,
        after: jint,
        code_points: jboolean,
    ),
};

fn delete_surrounding<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    before: jint,
    after: jint,
    code_points: jboolean,
) -> Result<()> {
    let (before, after) = (count(before), count(after));
    with(handle, |document| {
        if code_points {
            document.delete_surrounding_code_points(before, after);
        } else {
            document.delete_surrounding(before, after);
        }
    });
    Ok(())
}
