package io.github.theaeltra.lacecode.workbench

import android.icu.text.CompactDecimalFormat
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.agent.visibleProse
import io.github.theaeltra.lacecode.extension.Category
import io.github.theaeltra.lacecode.extension.Installed
import io.github.theaeltra.lacecode.extension.Offer
import io.github.theaeltra.lacecode.extension.Support
import io.github.theaeltra.lacecode.extension.isNewer
import io.github.theaeltra.lacecode.theme.LaceTheme

/** Finds, installs, and removes extensions. All their texts are written by strangers. */
@Composable
internal fun ExtensionsPane(workbench: Workbench, list: LazyListState, modifier: Modifier = Modifier) {
    val extensions = workbench.extensions
    LaunchedEffect(extensions) { extensions.onShown() }
    Column(modifier.fillMaxHeight().background(LaceTheme.colors["sideBar.background"])) {
        val page = extensions.page
        if (page != null) {
            BackHandler(onBack = extensions::closePage)
            Page(workbench, extensions, page)
        } else {
            Overview(workbench, extensions, list)
        }
        extensions.installing?.let { Progress(it, extensions::cancel) }
        workbench.programs.progress?.let { Line(visibleProse(it), Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
    }
}

@Composable
private fun ColumnScope.Overview(workbench: Workbench, extensions: Extensions, list: LazyListState) {
    var isMenuOpen by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.extensions).uppercase(),
            modifier = Modifier.weight(1f).padding(start = 16.dp),
            color = LaceTheme.colors["sideBarTitle.foreground"],
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
        IconAction(
            icon = Codicon.Refresh,
            label = R.string.check_updates,
            width = 40.dp,
            enabled = !extensions.isChecking && extensions.installed.isNotEmpty(),
            onClick = extensions::checkUpdates,
        )
        Box {
            IconAction(Codicon.More, R.string.more, width = 40.dp) { isMenuOpen = true }
            CommandMenu(
                workbench = workbench,
                isOpen = isMenuOpen,
                onClose = { isMenuOpen = false },
                groups = listOf(
                    listOf("workbench.extensions.action.installVSIX"),
                    listOf(
                        "lace.newExtension",
                        "lace.linkExtension",
                        "lace.cloneExtension",
                        "workbench.action.restartExtensionHost",
                    ),
                    listOf("workbench.action.selectTheme", "workbench.action.selectIconTheme"),
                ),
            )
        }
    }
    QueryField(
        value = extensions.query,
        label = R.string.search_extensions,
        onValueChange = extensions::onQuery,
        onEnter = { extensions.search() },
        onKey = { false },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    )
    Categories(extensions)
    val isBrowsing = extensions.query.text.isBlank()
    LazyColumn(
        modifier = Modifier.fillMaxWidth().weight(1f),
        state = list,
        contentPadding = PaddingValues(bottom = 48.dp),
    ) {
        if (isBrowsing && extensions.installed.isNotEmpty()) {
            section(R.string.installed_extensions)
            items(extensions.installed, key = { "installed ${it.id}" }) { InstalledRow(extensions, it) }
        }
        // Own ones, and those whose other parts were removed from the app.
        val others = workbench.programs.installed.filter { extensions.find(it.id) == null }
        if (isBrowsing && others.isNotEmpty()) {
            section(R.string.programs_in_termux)
            items(others, key = { "program ${it.id}" }) { ProgramRow(extensions, it) }
        }
        section(if (isBrowsing) R.string.popular_extensions else R.string.search_results)
        items(extensions.offers, key = { it.id }) { OfferRow(extensions, it) }
        item(key = "end") { ListEnd(extensions) }
    }
}

@Composable
private fun Categories(extensions: Extensions) = Row(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
    horizontalArrangement = Arrangement.spacedBy(4.dp),
) {
    for (category in Category.entries) {
        val isChosen = category == extensions.category
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .selectable(isChosen, role = Role.Tab) { extensions.choose(category) },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(
                    when (category) {
                        Category.Themes -> R.string.category_themes
                        Category.Snippets -> R.string.category_snippets
                        Category.All -> R.string.category_all
                    },
                ),
                color = LaceTheme.colors[if (isChosen) "textLink.foreground" else "descriptionForeground"],
                maxLines = 1,
            )
        }
    }
}

private fun LazyListScope.section(title: Int) = item(key = "title $title") {
    Text(
        text = stringResource(title).uppercase(),
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
        color = LaceTheme.colors["descriptionForeground"],
        fontSize = 11.sp,
    )
}

/** What the list ends with: more of it, or why there is nothing. */
@Composable
private fun ListEnd(extensions: Extensions) {
    val problem = extensions.problem
    when {
        extensions.isSearching -> Loading()
        problem != null -> Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(problem.text(), color = LaceTheme.colors["errorForeground"])
            TextAction(R.string.try_again) {
                if (extensions.offers.isEmpty()) extensions.search() else extensions.loadMore()
            }
        }
        extensions.hasMore -> TextAction(R.string.show_more, onClick = extensions::loadMore)
        extensions.offers.isEmpty() -> Hint(R.string.no_extensions_found)
    }
}

@Composable
private fun InstalledRow(extensions: Extensions, extension: Installed) = ExtensionRow(
    title = extension.manifest.title,
    detail = "${extension.manifest.publisher} · ${extension.manifest.version}",
    description = extension.manifest.description,
    remark = if (extension.id in extensions.updates) R.string.has_update else null,
) { extensions.open(extension) }

@Composable
private fun ProgramRow(extensions: Extensions, program: Program) = ExtensionRow(
    title = program.manifest.title,
    detail = "${program.manifest.publisher} · ${program.manifest.version}",
    description = program.manifest.description,
    remark = null,
) { extensions.open(program) }

@Composable
private fun OfferRow(extensions: Extensions, offer: Offer) = ExtensionRow(
    title = offer.title,
    detail = "${offer.publisher} · ${downloads(offer)}",
    description = offer.description,
    remark = when {
        offer.id in extensions.updates -> R.string.has_update
        extensions.find(offer.id) != null -> R.string.is_installed
        else -> null
    },
) { extensions.open(offer) }

@Composable
private fun downloads(offer: Offer): String {
    val locale = LocalConfiguration.current.locales[0]
    val count = remember(offer.downloads, locale) {
        CompactDecimalFormat.getInstance(locale, CompactDecimalFormat.CompactStyle.SHORT).format(offer.downloads)
    }
    return stringResource(R.string.download_count, count)
}

@Composable
private fun ExtensionRow(title: String, detail: String, description: String, remark: Int?, onClick: () -> Unit) {
    val colors = LaceTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = visibleProse(title),
                modifier = Modifier.weight(1f),
                color = colors["foreground"],
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (remark != null) Text(stringResource(remark), color = colors["textLink.foreground"], fontSize = 12.sp)
        }
        if (description.isNotBlank()) Line(visibleProse(description))
        Line(visibleProse(detail))
    }
}

@Composable
private fun Line(text: String, modifier: Modifier = Modifier) = Text(
    text = text,
    modifier = modifier,
    color = LaceTheme.colors["descriptionForeground"],
    fontSize = 12.sp,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
)

@Composable
private fun ColumnScope.Page(workbench: Workbench, extensions: Extensions, page: ExtensionPage) {
    val colors = LaceTheme.colors
    val installed = extensions.find(page.id)
    val details = page.details
    val offer = details?.offer ?: page.offer
    val program = workbench.programs.find(page.id)
    val manifest = Extensions.manifestOf(page, installed) ?: program?.manifest
    val title = visibleProse(offer?.title ?: manifest?.title ?: page.id)
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconAction(Codicon.ArrowLeft, R.string.back, width = 48.dp, onClick = extensions::closePage)
        Text(
            text = title,
            modifier = Modifier.weight(1f).padding(end = 16.dp),
            color = colors["foreground"],
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, bottom = 48.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val description = offer?.description ?: manifest?.description.orEmpty()
        if (description.isNotBlank()) Text(visibleProse(description), color = colors["foreground"])
        if (offer?.isDeprecated == true) {
            Text(stringResource(R.string.extension_is_deprecated), color = colors["editorWarning.foreground"])
        }
        manifest?.let { Text(stringResource(supportOf(it.support)), color = colors["descriptionForeground"]) }

        val isBusy = extensions.installing != null
        val hasUpdate = installed != null && offer != null && isNewer(offer.version, installed.manifest.version)
        // Only what is known to work can be installed, so the details come first.
        if (offer != null && (installed == null || hasUpdate)) {
            PanelButton(
                label = if (installed == null) R.string.install else R.string.update,
                enabled = !isBusy && (hasUpdate || details?.manifest?.let { it.isUsable || it.hasCode } == true),
            ) { extensions.install(offer) }
        }
        if (installed != null) {
            if (installed.manifest.themes.isNotEmpty()) {
                PanelButton(R.string.choose_theme) { workbench.themes.isOpen = true }
            }
            if (installed.manifest.iconThemes.isNotEmpty()) {
                PanelButton(R.string.choose_icon_theme) { workbench.iconThemes.isOpen = true }
            }
        }
        if (program != null || installed?.manifest?.hasCode == true) ProgramPart(workbench, program, offer.takeIf { !isBusy })
        if (installed != null || program != null) {
            TextAction(R.string.remove, enabled = !isBusy) { extensions.remove(page.id) }
        }
        page.problem?.let {
            Text(it.text(), color = colors["errorForeground"])
            TextAction(R.string.try_again) { extensions.retry(page) }
        }
        if (offer != null && installed == null && details == null && page.problem == null) Loading()

        Fact(R.string.publisher, offer?.publisher ?: manifest?.publisher.orEmpty())
        (installed?.manifest ?: program?.manifest)?.let { Fact(R.string.installed_version, it.version) }
        program?.let { Fact(R.string.folder, it.entry.folder.display(workbench.state.home)) }
        offer?.let {
            Fact(R.string.latest_version, it.version)
            Fact(R.string.downloads, downloads(it))
        }
        (details?.license ?: manifest?.license)?.let { Fact(R.string.license, it) }
        details?.size?.let { Fact(R.string.size, Formatter.formatShortFileSize(LocalContext.current, it)) }
        val labels = (installed?.manifest ?: manifest)?.themes.orEmpty()
            .map { visibleProse(it.label) }
        if (labels.isNotEmpty()) Fact(R.string.color_theme, labels.joinToString())
        val iconLabels = (installed?.manifest ?: manifest)?.iconThemes.orEmpty().map { visibleProse(it.label) }
        if (iconLabels.isNotEmpty()) Fact(R.string.file_icon_theme, iconLabels.joinToString())
        val parts = installed?.manifest ?: manifest
        val languages = parts?.languages.orEmpty().filter { it.configuration != null }.map { it.id } +
            parts?.snippets.orEmpty().mapNotNull { it.language }
        if (languages.isNotEmpty()) Fact(R.string.languages, languages.distinct().joinToString())
        val address = details?.page?.takeIf { it.startsWith("https://") }
        if (address != null) {
            Text(visibleProse(address), color = colors["descriptionForeground"], fontSize = 12.sp)
            TextAction(R.string.open_in_browser) { workbench.transfers.system?.openLink(address) }
        }
    }
}

/** Whether the program runs, and why not. */
@Composable
private fun ProgramPart(workbench: Workbench, program: Program?, offer: Offer?) {
    val colors = LaceTheme.colors
    if (program == null) {
        Text(stringResource(R.string.program_is_missing), color = colors["editorWarning.foreground"])
        if (offer != null) PanelButton(R.string.install_again) { workbench.extensions.install(offer) }
        return
    }
    val isOn = program.id in workbench.programs.wanted
    val host = workbench.project?.extensionHost
    val report = host?.reports?.get(program.id)
    Fact(
        R.string.program,
        stringResource(
            when {
                !isOn -> R.string.program_off
                host == null || !workbench.runsPrograms -> R.string.program_needs_project
                host.isMissing -> R.string.program_needs_node
                report == null -> R.string.program_starting
                report.state == ProgramState.Waiting -> R.string.program_waiting
                report.state == ProgramState.Starting -> R.string.program_starting
                report.state == ProgramState.Active -> R.string.program_running
                else -> R.string.program_failed
            },
        ),
    )
    if (isOn) report?.error?.let { Text(visibleProse(it), color = colors["errorForeground"]) }
    if (isOn) {
        TextAction(R.string.turn_off) { workbench.programs.turnOff(program.id) }
        report?.output?.let { name -> TextAction(R.string.show_output) { host.showOutput(name) } }
        if (report?.state == ProgramState.Failed) TextAction(R.string.try_again) { host.retry(program.id) }
        if (host?.isMissing == true && workbench.server == null) {
            TextAction(R.string.install_in_terminal) { workbench.installNode() }
        }
    } else {
        PanelButton(R.string.turn_on) { workbench.programs.asking = program }
    }
}

private fun supportOf(support: Support) = when (support) {
    Support.Works -> R.string.extension_works
    Support.Partly -> R.string.extension_works_partly
    Support.Program -> R.string.extension_has_program
    Support.None -> R.string.extension_does_not_work
}

@Composable
private fun Fact(label: Int, value: String) {
    if (value.isBlank()) return
    Column {
        Text(stringResource(label), color = LaceTheme.colors["descriptionForeground"], fontSize = 12.sp)
        Text(visibleProse(value), color = LaceTheme.colors["foreground"])
    }
}

@Composable
private fun Progress(progress: Installing, onCancel: () -> Unit) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(LaceTheme.colors["editorWidget.background"])
            .heightIn(min = 48.dp)
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val sizes = listOfNotNull(progress.bytes, progress.size).joinToString(" / ") {
            Formatter.formatShortFileSize(context, it)
        }
        Text(
            text = stringResource(R.string.installing_extension, visibleProse(progress.title), sizes),
            modifier = Modifier.weight(1f),
            color = LaceTheme.colors["foreground"],
            fontSize = 12.sp,
        )
        if (progress.canCancel) TextAction(R.string.cancel, onClick = onCancel)
    }
}
