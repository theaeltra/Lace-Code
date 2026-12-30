package io.github.theaeltra.lacecode.workbench

import android.content.res.AssetManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The parts of the app that others made, and the file with the license of each. */
internal val LICENSES = listOf(
    "Agent skills: pstack" to "AgentSkills.txt",
    "Android libraries" to "AndroidLibraries.txt",
    "Codicons" to "Codicons.txt",
    "JetBrains Mono" to "JetBrainsMono.txt",
    "Rust packages" to "RustPackages.txt",
    "Visual Studio Code: API names" to "VSCodeApiNames.txt",
    "Visual Studio Code: snippets" to "VSCodeSnippets.txt",
    "Visual Studio Code: themes" to "VSCodeThemes.txt",
)

@Composable
internal fun LicensesScreen(workbench: Workbench) {
    val colors = LaceTheme.colors
    val assets = LocalContext.current.assets
    var shown by rememberSaveable { mutableStateOf<String?>(null) }
    val back: () -> Unit = { if (shown != null) shown = null else workbench.leavePage() }
    BackHandler(onBack = back)
    PageFrame(workbench, R.string.licenses, onBack = back) {
        val file = shown
        if (file == null) {
            LazyColumn(Modifier.fillMaxSize()) {
                items(LICENSES) { (name, text) ->
                    Text(
                        text = name,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { shown = text }
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        color = colors["foreground"],
                    )
                }
            }
        } else {
            val parts by produceState(emptyList<String>(), file) {
                value = withContext(Dispatchers.IO) { assets.paragraphs(file) }
            }
            SelectionContainer {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
                    items(parts) {
                        Text(
                            text = it,
                            modifier = Modifier.padding(bottom = 12.dp),
                            color = colors["foreground"],
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                }
            }
        }
    }
}

private fun AssetManager.paragraphs(file: String): List<String> = try {
    open("licenses/$file").bufferedReader().use { it.readText() }
        .trimStart('\uFEFF')
        .split(Regex("\n\\s*\n"))
        .filter(String::isNotBlank)
} catch (error: IOException) {
    listOf(error.message.orEmpty())
}
