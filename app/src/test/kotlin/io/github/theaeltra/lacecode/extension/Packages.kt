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

internal fun nightOwl(file: File, version: String = "1.0.0", theme: String = THEME) = archive(
    file,
    "extension.vsixmanifest" to "<xml/>",
    "extension/package.json" to manifest(version),
    "extension/themes/owl.json" to theme,
)
