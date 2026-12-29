package io.github.theaeltra.lacecode.extension

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes a package with these files, by their full names in the archive. */
internal fun archive(file: File, vararg entries: Pair<String, String>): File {
    ZipOutputStream(file.outputStream()).use { zip ->
        for ((name, content) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(content.toByteArray())
            zip.closeEntry()
        }
    }
    return file
}

internal const val THEME = """{"type": "dark", "colors": {"editor.background": "#112233"}, "tokenColors": []}"""

internal fun manifest(version: String = "1.0.0", contributes: String = THEMES, more: String = "") =
    """{"publisher": "Night", "name": "owl", "version": "$version", "displayName": "Night Owl"$more,
        "contributes": $contributes}"""

internal const val THEMES =
    """{"themes": [{"label": "Night Owl", "uiTheme": "vs-dark", "path": "./themes/owl.json"}]}"""

internal const val ICONS =
    """{"iconThemes": [{"id": "owl-icons", "label": "Owl Icons", "path": "./icons/owl.json"}]}"""

/** A package that has only icons. */
internal fun owlIcons(file: File, version: String = "1.0.0") = archive(
    file,
    "extension/package.json" to manifest(version, ICONS),
    "extension/icons/owl.json" to """{"iconDefinitions": {"f": {"iconPath": "f.svg"}}, "file": "f"}""",
    "extension/icons/f.svg" to "<svg/>",
)

internal fun nightOwl(file: File, version: String = "1.0.0", theme: String = THEME) = archive(
    file,
    "extension.vsixmanifest" to "<xml/>",
    "extension/package.json" to manifest(version),
    "extension/themes/owl.json" to theme,
)

/** A package that has only a program. */
internal fun owlProgram(file: File) = archive(
    file,
    "extension/package.json" to manifest(contributes = "{}", more = """, "main": "./main.js""""),
    "extension/main.js" to "exports.activate = () => {}",
)

internal const val WORDS = """{
    "languages": [
        {"id": "owlish", "extensions": [".owl", ".d.owl"], "filenames": ["Nest"], "configuration": "./owl.json"}
    ],
    "snippets": [{"language": "owlish", "path": "./snippets/owl.json"}, {"path": "./snippets/broken.json"}]
}"""

/** A package with a language and its snippets. One of the files is broken. */
internal fun owlWords(file: File) = archive(
    file,
    "extension/package.json" to manifest(contributes = WORDS),
    "extension/owl.json" to """{"comments": {"lineComment": ";;"}, "autoClosingPairs": [["<", ">"]]}""",
    "extension/snippets/owl.json" to """{"Hoot": {"prefix": "hoot", "body": ["hoot($1)", "$0"]}}""",
    "extension/snippets/broken.json" to "{",
)
