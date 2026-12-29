//! `NativeEditor.kt`: open documents. Positions are UTF-16 offsets.

use std::collections::HashMap;
use std::ops::Range;
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};

use jni::errors::Result;
use jni::objects::{JByteArray, JIntArray, JLongArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jfloat, jint, jlong};
use jni::{Env, NativeMethod, native_method};
use lace_editor::{
    Comment, Diff, Document, Highlighter, Language, LineEnding, Motion, Point, Problem, Severity,
    Step, Style, TextChange, TextChanges, Utf16Pos,
};
use lace_find::Query;
use serde_json::{Value, json};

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
    let values: Option<[jlong; 24]> = with(handle, |document| {
        document.refresh();
        let (anchor, head) = document.selection();
        let caret = document.locate(head);
        let composition = document.composition();
        let (line, column) = document.cursor_place();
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
            long(document.indent_width()),
            long(document.cursor_count()),
            long(document.match_count()),
            document.match_index().map_or(-1, long),
            long(line),
            long(column),
            document.symbol_at_cursor().map_or(-1, long),
            document.outline_revision().cast_signed(),
            jlong::from(document.is_in_snippet()),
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
        6 => Document::outdent,
        7 => Document::indent_lines,
        8 => |document| document.move_lines(false),
        9 => |document| document.move_lines(true),
        10 => |document| document.copy_lines(false),
        11 => |document| document.copy_lines(true),
        12 => Document::delete_lines,
        13 => |document| document.insert_line(false),
        14 => |document| document.insert_line(true),
        15 => Document::toggle_comment,
        16 => Document::go_to_bracket,
        17 => |document| document.add_cursor_vertical(false),
        18 => |document| document.add_cursor_vertical(true),
        19 => Document::select_next_occurrence,
        20 => Document::select_all_occurrences,
        21 => |document| {
            document.single_cursor();
        },
        22 => Document::fold_at_cursor,
        23 => Document::unfold_at_cursor,
        24 => Document::fold_all,
        25 => Document::unfold_all,
        26 => |document| {
            document.find(Step::Here);
        },
        27 => |document| {
            document.find(Step::Next);
        },
        28 => |document| {
            document.find(Step::Previous);
        },
        29 => |document| {
            document.show_matches(None);
        },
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

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn add_cursor(handle: jlong, position: jint),
};

fn add_cursor<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    position: jint,
) -> Result<()> {
    with(handle, |document| document.add_cursor(pos(position)));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn toggle_fold(handle: jlong, line: jint),
};

fn toggle_fold<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    line: jint,
) -> Result<()> {
    with(handle, |document| document.toggle_fold(count(line)));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn position_of(handle: jlong, line: jint, column: jint) -> jint,
};

fn position_of<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    line: jint,
    column: jint,
) -> Result<jint> {
    Ok(with(handle, |document| {
        int(document.position_of(count(line), count(column)).0)
    }))
}

/// The bits are listed in `NativeEditor.kt`.
fn query(text: &str, options: jint) -> std::result::Result<Query, String> {
    Query::new(text, options & 1 != 0, options & 2 != 0, options & 4 != 0)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn search(handle: jlong, text: JString, options: jint) -> JString,
};

/// Marks the matches unless the text changes meanwhile. Returns what is wrong
/// with a regular expression, or null.
fn search<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
    options: jint,
) -> Result<JString<'local>> {
    let query = match query(&text.try_to_string(env)?, options) {
        Ok(query) => query,
        Err(message) => {
            with(handle, |document| document.show_matches(None));
            return env.new_string(message);
        }
    };
    if let Some(snapshot) = with(handle, |document| Some(document.snapshot())) {
        let found = snapshot.find(&query);
        with(handle, |document| document.show_matches(Some(found)));
    }
    Ok(JString::null())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn show_changes(handle: jlong, base: jbyte[]),
};

/// Marks the lines that differ from `base`, unless the text changes meanwhile.
/// Without a readable base there are no marks.
fn show_changes<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    base: JByteArray<'local>,
) -> Result<()> {
    let base = match base.is_null() {
        true => None,
        false => Some(env.convert_byte_array(&base)?),
    };
    let snapshot = with(handle, |document| Some(document.snapshot()));
    let found = snapshot
        .zip(base)
        .and_then(|(snapshot, base)| snapshot.compare_lines(&base).ok());
    with(handle, |document| document.show_changes(found));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn replace(
        handle: jlong,
        text: JString,
        options: jint,
        replacement: JString,
        all: jboolean,
    ) -> jint,
};

/// Returns how many matches were replaced when replacing all.
#[allow(clippy::too_many_arguments, reason = "One call per command")]
fn replace<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
    options: jint,
    replacement: JString<'local>,
    all: jboolean,
) -> Result<jint> {
    let replacement = replacement.try_to_string(env)?;
    let Ok(query) = query(&text.try_to_string(env)?, options) else {
        return Ok(0);
    };
    Ok(with(handle, |document| {
        if all {
            int(document.replace_matches(&query, &replacement))
        } else {
            document.replace(&query, &replacement);
            0
        }
    }))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn list_matches(
        handle: jlong,
        text: JString,
        options: jint,
        replacement: JString,
    ) -> JString,
};

/// Returns JSON with the version of the text and its matches, in the form of
/// `find.text`.
fn list_matches<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
    options: jint,
    replacement: JString<'local>,
) -> Result<JString<'local>> {
    let replacement = replacement.try_to_string(env)?;
    let query = query(&text.try_to_string(env)?, options).ok();
    let snapshot = with(handle, |document| Some(document.snapshot()));
    let (version, matches) = query
        .zip(snapshot)
        .map(|(query, snapshot)| snapshot.list(&query, &replacement))
        .unwrap_or_default();
    let listed = serde_json::json!({ "version": version, "matches": matches });
    env.new_string(listed.to_string())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn set_options(
        handle: jlong,
        tab: jint,
        spaces: jboolean,
        detect: jboolean,
        auto_close: jboolean,
    ),
};

fn set_options<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    tab: jint,
    spaces: jboolean,
    detect: jboolean,
    auto_close: jboolean,
) -> Result<()> {
    with(handle, |document| {
        document.set_options(count(tab), spaces, detect, auto_close);
    });
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn set_syntax(handle: jlong, syntax: JString),
};

/// Takes JSON with `line`, `block` (its start and end), and `pairs`. What is
/// missing stays as Lace knows it.
fn set_syntax<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    syntax: JString<'local>,
) -> Result<()> {
    let syntax: Value = serde_json::from_str(&syntax.try_to_string(env)?).unwrap_or_default();
    let line = syntax["line"].as_str();
    let block = syntax["block"][0].as_str().zip(syntax["block"][1].as_str());
    let comment = match (line, block) {
        (Some(line), _) => Some(Comment::Line(line.into())),
        (None, Some((open, close))) => Some(Comment::Block(open.into(), close.into())),
        (None, None) => None,
    };
    let pairs = syntax["pairs"].as_array().map(|pairs| {
        pairs
            .iter()
            .filter_map(|pair| {
                let mut pair = pair.as_str()?.chars();
                pair.next().zip(pair.next())
            })
            .collect()
    });
    with(handle, |document| document.set_syntax(comment, pairs));
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn insert_snippet(handle: jlong, body: JString, prefix: jint, variables: JString),
};

/// Replaces the `prefix` characters before the cursor. The variables are a
/// JSON object with their values.
fn insert_snippet<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    body: JString<'local>,
    prefix: jint,
    variables: JString<'local>,
) -> Result<()> {
    let body = body.try_to_string(env)?;
    let variables: Value = serde_json::from_str(&variables.try_to_string(env)?).unwrap_or_default();
    with(handle, |document| {
        document.insert_snippet(&body, count(prefix), &|name| {
            variables[name].as_str().map(String::from)
        });
    });
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn take_changes(handle: jlong) -> JString,
};

/// What happened since the last call, for a language server: JSON with the
/// version and either `text` or `changes`. Empty when the document is closed.
fn take_changes<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<JString<'local>> {
    let taken = with(handle, |document| {
        Some((document.take_changes(), document.version()))
    });
    let told = match taken {
        None => String::new(),
        Some((TextChanges::All(text), version)) => {
            json!({ "version": version, "text": text }).to_string()
        }
        Some((TextChanges::Some(changes), version)) => {
            let changes: Vec<_> = changes
                .iter()
                .map(|change| {
                    json!({
                        "range": {
                            "start": point_json(change.range.start),
                            "end": point_json(change.range.end),
                        },
                        "text": change.text,
                    })
                })
                .collect();
            json!({ "version": version, "changes": changes }).to_string()
        }
    };
    env.new_string(told)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn is_in_quotes(handle: jlong) -> jboolean,
};

fn is_in_quotes<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<jboolean> {
    Ok(with(handle, |document| document.is_in_quotes()))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn forget_changes(handle: jlong),
};

fn forget_changes<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<()> {
    with(handle, |document| document.forget_changes());
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn set_problems(handle: jlong, version: jlong, problems: jint[]) -> jboolean,
};

/// Five numbers for each: start line and column, end line and column, all from
/// 0 and in UTF-16, and the severity.
fn set_problems<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    version: jlong,
    problems: JIntArray<'local>,
) -> Result<jboolean> {
    let mut numbers = vec![0; problems.len(env)?];
    problems.get_region(env, 0, &mut numbers)?;
    let problems: Vec<_> = numbers
        .as_chunks::<5>()
        .0
        .iter()
        .enumerate()
        .map(|(index, numbers)| Problem {
            range: point(numbers[0], numbers[1])..point(numbers[2], numbers[3]),
            severity: match numbers[4] {
                0 => Severity::Error,
                1 => Severity::Warning,
                2 => Severity::Information,
                3 => Severity::Hint,
                _ => Severity::Unused,
            },
            index,
        })
        .collect();
    Ok(with(handle, |document| {
        document.set_problems(version.cast_unsigned(), &problems)
    }))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn problems(handle: jlong) -> jint[],
};

/// Where the problems are now, five numbers for each: its number in the last
/// `set_problems`, start line and column, end line and column.
fn problems<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<JIntArray<'local>> {
    let numbers: Vec<jint> = with(handle, |document| {
        let problems = document.problems();
        problems
            .iter()
            .flat_map(|problem| {
                let Range { start, end } = problem.range;
                [
                    problem.index,
                    start.line,
                    start.character,
                    end.line,
                    end.character,
                ]
            })
            .map(int)
            .collect()
    });
    let array = env.new_int_array(numbers.len())?;
    array.set_region(env, 0, &numbers)?;
    Ok(array)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn apply_edits(handle: jlong, version: jlong, edits: JString) -> jboolean,
};

/// The edits are a JSON array of LSP text edits.
fn apply_edits<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    version: jlong,
    edits: JString<'local>,
) -> Result<jboolean> {
    let edits = text_edits(&edits.try_to_string(env)?);
    Ok(with(handle, |document| {
        document.apply_edits(version.cast_unsigned(), &edits)
    }))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn complete(
        handle: jlong,
        start: jint,
        end: jint,
        text: JString,
        is_snippet: jboolean,
        edits: JString,
        variables: JString,
    ),
};

#[expect(clippy::too_many_arguments, reason = "the call from Kotlin")]
fn complete<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    start: jint,
    end: jint,
    text: JString<'local>,
    is_snippet: jboolean,
    edits: JString<'local>,
    variables: JString<'local>,
) -> Result<()> {
    let text = text.try_to_string(env)?;
    let edits = text_edits(&edits.try_to_string(env)?);
    let variables: Value = serde_json::from_str(&variables.try_to_string(env)?).unwrap_or_default();
    with(handle, |document| {
        document.complete(pos(start)..pos(end), &text, is_snippet, &edits, &|name| {
            variables[name].as_str().map(String::from)
        });
    });
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn point_of(handle: jlong, position: jint) -> jlong,
};

/// The line in the upper half and the UTF-16 column in the lower one, from 0.
fn point_of<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    position: jint,
) -> Result<jlong> {
    let point = with(handle, |document| Some(document.point_of(pos(position)))).unwrap_or_default();
    Ok(jlong::from(int(point.line)) << 32 | jlong::from(int(point.character)))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn at_point(handle: jlong, line: jint, character: jint) -> jint,
};

fn at_point<'local>(
    _env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    line: jint,
    character: jint,
) -> Result<jint> {
    Ok(with(handle, |document| {
        int(document.at_point(point(line, character)).0)
    }))
}

fn point(line: jint, character: jint) -> Point {
    Point {
        line: count(line),
        character: count(character),
    }
}

fn point_json(point: Point) -> Value {
    json!({ "line": point.line, "character": point.character })
}

/// Reads LSP text edits. Those without a range are left out.
fn text_edits(text: &str) -> Vec<TextChange> {
    let edits: Vec<Value> = serde_json::from_str(text).unwrap_or_default();
    let point = |value: &Value| {
        let number = |name| {
            let number = value[name].as_u64()?;
            Some(usize::try_from(number).unwrap_or(usize::MAX))
        };
        Some(Point {
            line: number("line")?,
            character: number("character")?,
        })
    };
    edits
        .iter()
        .filter_map(|edit| {
            let range = &edit["range"];
            Some(TextChange {
                range: point(&range["start"])?..point(&range["end"])?,
                text: edit["newText"].as_str()?.into(),
            })
        })
        .collect()
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn symbols(handle: jlong) -> JString,
};

/// Returns a JSON array in the order of the text. Places are those of the
/// names, from 1. The kinds are the numbers of `SymbolKind`.
fn symbols<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> Result<JString<'local>> {
    let listed: Vec<serde_json::Value> = with(handle, |document| {
        let symbols = document.symbols().iter();
        symbols
            .map(|symbol| {
                let (line, column) = document.line_and_column(symbol.at);
                serde_json::json!({
                    "name": symbol.name,
                    "kind": symbol.kind as usize,
                    "depth": symbol.depth,
                    "line": line,
                    "column": column,
                })
            })
            .collect()
    });
    env.new_string(serde_json::Value::from(listed).to_string())
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn replace_matches(
        handle: jlong,
        text: JString,
        options: jint,
        replacement: JString,
        version: jlong,
        only: jint[],
    ) -> jboolean,
};

/// Changes nothing and returns false when the text is no longer in `version`.
#[allow(clippy::too_many_arguments, reason = "One call per command")]
fn replace_matches<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
    options: jint,
    replacement: JString<'local>,
    version: jlong,
    only: JIntArray<'local>,
) -> Result<jboolean> {
    let replacement = replacement.try_to_string(env)?;
    let mut numbers = vec![0; only.len(env)?];
    only.get_region(env, 0, &mut numbers)?;
    let only: Vec<_> = numbers.into_iter().map(|number| number as u32).collect();
    let Ok(query) = query(&text.try_to_string(env)?, options) else {
        return Ok(false);
    };
    Ok(with(handle, |document| {
        let is_current = document.version() == version as u64;
        if is_current {
            document.replace_listed(&query, &replacement, &only);
        }
        is_current
    }))
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn diff(
        old: jbyte[],
        new: jbyte[],
        file_name: JString,
        tab: jint,
        text: JString[],
    ) -> jint[],
};

/// Returns the numbers of `Diff` and puts its text into `text`. The result is
/// empty when one of the texts is not UTF-8.
fn diff<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    old: JByteArray<'local>,
    new: JByteArray<'local>,
    file_name: JString<'local>,
    tab: jint,
    text: JObjectArray<'local, JString<'local>>,
) -> Result<JIntArray<'local>> {
    let old = env.convert_byte_array(&old)?;
    let new = env.convert_byte_array(&new)?;
    let language = Language::from_file_name(&file_name.try_to_string(env)?);
    let Ok(diff) = Diff::new(&old, &new, language, count(tab).max(1)) else {
        return env.new_int_array(0);
    };
    let string = env.new_string(&diff.text)?;
    text.set_element(env, 0, &string)?;
    let data = env.new_int_array(diff.data.len())?;
    data.set_region(env, 0, &diff.data)?;
    Ok(data)
}

const _: NativeMethod = native_method! {
    java_type = "io.github.theaeltra.lacecode.editor.NativeEditor",
    extern fn take_lines(
        handle: jlong,
        version: jlong,
        first: jint,
        end: jint,
        source: jbyte[],
        source_first: jint,
        source_end: jint,
    ) -> jboolean,
};

/// Changes nothing and returns false when the text is no longer in `version`.
#[allow(clippy::too_many_arguments, reason = "One call per command")]
fn take_lines<'local>(
    env: &mut Env<'local>,
    _this: JObject<'local>,
    handle: jlong,
    version: jlong,
    first: jint,
    end: jint,
    source: JByteArray<'local>,
    source_first: jint,
    source_end: jint,
) -> Result<jboolean> {
    let source = env.convert_byte_array(&source)?;
    Ok(with(handle, |document| {
        let from = count(source_first)..count(source_end);
        document.version() == version as u64
            && document
                .take_lines(count(first)..count(end), &source, from)
                .is_ok()
    }))
}
