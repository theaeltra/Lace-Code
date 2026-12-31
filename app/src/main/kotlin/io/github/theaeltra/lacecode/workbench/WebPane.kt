package io.github.theaeltra.lacecode.workbench

import android.content.MutableContextWrapper
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.theme.LaceTheme

/** The user's website in the place of the editor. */
@Composable
internal fun WebPane(workbench: Workbench, web: WebPreview, modifier: Modifier = Modifier) {
    val colors = LaceTheme.colors
    val focus = LocalFocusManager.current
    var entered by remember(web.address) { mutableStateOf(TextFieldValue(web.address)) }
    fun go() {
        focus.clearFocus()
        web.open(entered.text)
    }

    Column(modifier.fillMaxWidth().background(colors["editor.background"])) {
        Row(
            modifier = Modifier.fillMaxWidth().background(colors["tab.activeBackground"]),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(Codicon.Close, R.string.close) { workbench.leaveReview() }
            IconAction(Codicon.ArrowLeft, R.string.website_back, enabled = web.canGoBack) { web.goBack() }
            QueryField(
                value = entered,
                label = R.string.website_address,
                onValueChange = { entered = it },
                onEnter = ::go,
                onKey = {
                    val isEnter = it.key == Key.Enter || it.key == Key.NumPadEnter
                    if (isEnter) go()
                    isEnter
                },
                modifier = Modifier.weight(1f),
            )
            IconAction(Codicon.Refresh, R.string.website_reload, enabled = web.address.isNotEmpty()) { web.reload() }
            IconAction(Codicon.Link, R.string.open_in_browser, enabled = web.address.isNotEmpty()) {
                web.openInBrowser()
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val page = web.view
            val failure = web.failure
            if (page != null) key(page) { Website(page) }
            when {
                failure != null -> PageNote(stringResource(R.string.website_failed, web.address, failure)) {
                    TextAction(R.string.try_again) { web.reload() }
                }
                page == null -> PageNote(stringResource(R.string.website_hint)) {
                    if (web.address.isNotEmpty()) TextAction(R.string.try_again) { web.reload() }
                }
            }
            if (web.isLoading) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = colors["textLink.foreground"],
                    trackColor = colors["editor.background"],
                )
            }
        }
    }
    web.dialog?.let { PageQuestion(web, it) }
}

/** The page outlives its place on the screen, and borrows the context of the activity for menus and selection. */
@Composable
private fun Website(page: WebView) {
    AndroidView(
        factory = { context ->
            FrameLayout(context).also { frame ->
                (page.context as? MutableContextWrapper)?.setBaseContext(context)
                (page.parent as? ViewGroup)?.removeView(page)
                val fill = ViewGroup.LayoutParams.MATCH_PARENT
                frame.addView(page, FrameLayout.LayoutParams(fill, fill))
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { frame ->
            if (page.parent === frame) {
                frame.removeView(page)
                (page.context as? MutableContextWrapper)?.setBaseContext(frame.context.applicationContext)
            }
        },
    )
}

@Composable
private fun PageNote(text: String, action: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LaceTheme.colors["editor.background"])
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = LaceTheme.colors["descriptionForeground"], textAlign = TextAlign.Center)
        action()
    }
}

@Composable
private fun PageQuestion(web: WebPreview, dialog: PageDialog) {
    var input by remember(dialog) { mutableStateOf(dialog.input.orEmpty()) }
    CardDialog(
        onDismissRequest = { web.answer(null) },
        confirmButton = { TextAction(R.string.ok) { web.answer(input) } },
        dismissButton = { if (dialog.isQuestion) TextAction(R.string.cancel) { web.answer(null) } },
        title = { Text(stringResource(R.string.website_says)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(dialog.text)
                if (dialog.input != null) {
                    CodeField(input, R.string.website_answer, maxLines = 3) { input = it }
                }
            }
        },
    )
}
