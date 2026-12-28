package io.github.theaeltra.lacecode.editor

/** Texts of the test screen. All but [Large] are files in `assets/samples`. */
internal enum class EditorSample(val fileName: String) {
    Large("large.rs"),
    Rust("main.rs"),
    Kotlin("Main.kt"),
    TypeScript("app.ts"),
    Python("script.py"),
    Json("package.json"),
    Toml("Cargo.toml"),
    Markdown("notes.md"),
    Html("index.html"),
    Css("style.css"),
    Bash("build.sh"),
    Unicode("unicode.txt"),
}

internal const val LARGE_LINES = 20_000

/** A Rust file of exactly [lines] lines, always the same. */
internal fun largeRust(lines: Int = LARGE_LINES): String {
    val text = StringBuilder(lines * 40)
    var written = 0
    var item = 0
    while (written < lines) {
        val block = rustBlock(item++)
        for (line in block) {
            if (written == lines) break
            text.append(line).append('\n')
            written++
        }
    }
    return text.toString()
}

private fun rustBlock(item: Int) = listOf(
    "/// Item number $item, with a comment that is long enough to wrap on a phone screen.",
    "#[derive(Debug, Clone, Default)]",
    "pub struct Item$item<'a> {",
    "    name: &'a str,",
    "    values: Vec<u64>,",
    "    enabled: bool,",
    "}",
    "",
    "impl<'a> Item$item<'a> {",
    "    const LIMIT: usize = ${item * 7 + 1};",
    "",
    "    pub fn total(&self, factor: u64) -> Result<u64, String> {",
    "        if !self.enabled || self.values.len() > Self::LIMIT {",
    "            return Err(format!(\"item {} is off\\n\", self.name));",
    "        }",
    "        // Sum them up.",
    "        let sum = self.values.iter().map(|value| value * factor).sum::<u64>();",
    "        Ok(sum + 0x${item.toString(16)})",
    "    }",
    "}",
    "",
)
