package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import androidx.annotation.StringRes
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.editor.Command
import io.github.theaeltra.lacecode.host.HostPath

/**
 * A key combination. With [inEditor] the editor handles it by itself, so that the same keys keep working in text
 * fields, and it is only shown here.
 */
internal data class Shortcut(
    val key: String,
    val keyCode: Int,
    val ctrl: Boolean = false,
    val shift: Boolean = false,
    val alt: Boolean = false,
    val inEditor: Boolean = false,
) {
    val label = buildString {
        if (ctrl) append("Ctrl+")
        if (shift) append("Shift+")
        if (alt) append("Alt+")
        append(key)
    }

    fun matches(keyCode: Int, ctrl: Boolean, shift: Boolean, alt: Boolean) =
        !inEditor && this.keyCode == keyCode && this.ctrl == ctrl && this.shift == shift && this.alt == alt

    /** Whether both are the same keys. */
    fun isSame(other: Shortcut) =
        keyCode == other.keyCode && ctrl == other.ctrl && shift == other.shift && alt == other.alt
}

/**
 * Something the user can do. Menus, the palette, and shortcuts all run these. Ids are those of VS Code.
 *
 * Commands that act on the row selected in the explorer are left out of the palette with [isInPalette], because the
 * selection cannot be seen from there.
 */
internal class WorkbenchCommand(
    val id: String,
    @StringRes val title: Int,
    val shortcut: Shortcut? = null,
    val isEnabled: () -> Boolean = { true },
    val isInPalette: Boolean = true,
    /** Its shortcut is not passed on to the program in the terminal. */
    val worksInTerminal: Boolean = false,
    /** What [shortcut] is without the user's changes. */
    val usual: Shortcut? = shortcut,
    /** Whether the user chose or removed the shortcut. */
    val isOwn: Boolean = false,
    val run: () -> Unit,
) {
    fun with(chosen: Chosen?) = if (chosen == null) {
        this
    } else {
        WorkbenchCommand(
            id,
            title,
            chosen.shortcut,
            isEnabled,
            isInPalette,
            worksInTerminal,
            usual = shortcut,
            isOwn = true,
            run = run,
        )
    }
}

internal fun commands(workbench: Workbench): List<WorkbenchCommand> {
    val hasFile = { workbench.activeFile != null }
    val hasText = { workbench.activeFile?.text != null }
    val hasProject = { workbench.project != null }

    fun editors(action: Editors.() -> Unit) = { workbench.project?.editors?.action() ?: Unit }
    fun file(action: Editors.(OpenFile) -> Unit) = editors { active?.let { action(it) } }
    fun explorer(action: Explorer.() -> Unit): () -> Unit = {
        workbench.showSideBar(SideView.Explorer)
        workbench.project?.explorer?.action()
    }
    fun editor(id: String, @StringRes title: Int, command: Command, shortcut: Shortcut? = null) =
        WorkbenchCommand(id, title, shortcut?.copy(inEditor = true), hasText) { workbench.runInEditor(command) }
    val hasRepository = { workbench.project?.git?.repository != null }
    fun git(id: String, @StringRes title: Int, action: SourceControl.() -> Unit) =
        WorkbenchCommand(id, title, isEnabled = hasRepository) {
            workbench.showSideBar(SideView.SourceControl)
            workbench.project?.git?.action()
        }
    val hasSelection = { workbench.project?.explorer?.selectedItem() != null }
    fun selected(id: String, @StringRes title: Int, action: Explorer.(TreeRow.Item) -> Unit) =
        WorkbenchCommand(
            id,
            title,
            isEnabled = hasSelection,
            isInPalette = false,
            run = explorer { selectedItem()?.let { action(it) } },
        )

    fun chosen(id: String, @StringRes title: Int, action: Explorer.(List<HostPath>) -> Unit) =
        WorkbenchCommand(
            id,
            title,
            isEnabled = { workbench.project?.explorer?.targets().orEmpty().isNotEmpty() },
            isInPalette = false,
            run = explorer { action(targets()) },
        )

    return listOf(
        WorkbenchCommand(
            "workbench.action.showCommands",
            R.string.command_palette,
            Shortcut("P", KeyEvent.KEYCODE_P, ctrl = true, shift = true),
            worksInTerminal = true,
        ) { workbench.openQuick(">") },
        WorkbenchCommand(
            "workbench.action.quickOpen",
            R.string.go_to_file,
            Shortcut("P", KeyEvent.KEYCODE_P, ctrl = true),
            isEnabled = hasProject,
        ) { workbench.openQuick("") },
        WorkbenchCommand(
            "workbench.action.gotoLine",
            R.string.go_to_line,
            Shortcut("G", KeyEvent.KEYCODE_G, ctrl = true),
            isEnabled = hasText,
        ) { workbench.openQuick(":") },
        WorkbenchCommand(
            "workbench.action.gotoSymbol",
            R.string.go_to_symbol,
            Shortcut("O", KeyEvent.KEYCODE_O, ctrl = true, shift = true),
            isEnabled = hasText,
        ) { workbench.openQuick("@") },
        WorkbenchCommand(
            "workbench.action.navigateBack",
            R.string.go_back,
            Shortcut("-", KeyEvent.KEYCODE_MINUS, ctrl = true, alt = true),
            isEnabled = { workbench.project?.editors?.places?.canGoBack == true },
        ) { workbench.goBack() },
        WorkbenchCommand(
            "workbench.action.navigateForward",
            R.string.go_forward,
            Shortcut("-", KeyEvent.KEYCODE_MINUS, ctrl = true, shift = true),
            isEnabled = { workbench.project?.editors?.places?.canGoForward == true },
        ) { workbench.goForward() },
        WorkbenchCommand(
            "workbench.action.files.openFolder",
            R.string.open_folder,
            Shortcut("O", KeyEvent.KEYCODE_O, ctrl = true),
        ) { workbench.openBrowser() },
        WorkbenchCommand("lace.newProject", R.string.new_project) { workbench.newProject() },
        WorkbenchCommand("git.clone", R.string.clone_repository) { workbench.isCloneOpen = true },
        WorkbenchCommand("opensshremotes.openEmptyWindow", R.string.connect_to_server) {
            workbench.isServersOpen = true
        },
        WorkbenchCommand(
            "workbench.action.remote.close",
            R.string.close_server,
            isEnabled = { workbench.server != null },
        ) { workbench.servers.switchTo(null) },
        WorkbenchCommand("workbench.action.closeFolder", R.string.close_folder, isEnabled = hasProject) {
            workbench.closeFolder()
        },
        WorkbenchCommand(
            "workbench.action.files.save",
            R.string.save,
            Shortcut("S", KeyEvent.KEYCODE_S, ctrl = true),
            hasText,
            run = file { saveSoon(it) },
        ),
        WorkbenchCommand(
            "workbench.action.files.saveAll",
            R.string.save_all,
            isEnabled = hasFile,
            run = editors { saveAll() },
        ),
        WorkbenchCommand(
            "workbench.files.action.compareWithSaved",
            R.string.compare_with_saved,
            isEnabled = { workbench.activeFile?.let { it.isDirty && it.conflict != Conflict.Deleted } == true },
        ) { workbench.activeFile?.let(workbench::compare) },
        WorkbenchCommand(
            "workbench.action.closeActiveEditor",
            R.string.close_editor,
            Shortcut("W", KeyEvent.KEYCODE_W, ctrl = true),
            hasFile,
            run = file { close(it) },
        ),
        WorkbenchCommand(
            "workbench.action.closeUnmodifiedEditors",
            R.string.close_saved,
            isEnabled = hasFile,
            run = editors { closeSaved() },
        ),
        WorkbenchCommand(
            "workbench.action.nextEditor",
            R.string.next_editor,
            Shortcut("PageDown", KeyEvent.KEYCODE_PAGE_DOWN, ctrl = true),
            hasFile,
            run = editors { activateNext(1) },
        ),
        WorkbenchCommand(
            "workbench.action.previousEditor",
            R.string.previous_editor,
            Shortcut("PageUp", KeyEvent.KEYCODE_PAGE_UP, ctrl = true),
            hasFile,
            run = editors { activateNext(-1) },
        ),
        WorkbenchCommand(
            "workbench.action.toggleSidebarVisibility",
            R.string.toggle_side_bar,
            Shortcut("B", KeyEvent.KEYCODE_B, ctrl = true),
            hasProject,
        ) { workbench.toggleSideBar() },
        WorkbenchCommand(
            "workbench.view.explorer",
            R.string.show_explorer,
            Shortcut("E", KeyEvent.KEYCODE_E, ctrl = true, shift = true),
            hasProject,
        ) { workbench.showSideBar(SideView.Explorer) },
        WorkbenchCommand(
            "workbench.view.search",
            R.string.find_in_files,
            Shortcut("F", KeyEvent.KEYCODE_F, ctrl = true, shift = true),
            isEnabled = hasProject,
        ) { workbench.openSearch(isReplacing = false) },
        WorkbenchCommand(
            "workbench.action.replaceInFiles",
            R.string.replace_in_files,
            Shortcut("H", KeyEvent.KEYCODE_H, ctrl = true, shift = true),
            isEnabled = hasProject,
        ) { workbench.openSearch(isReplacing = true) },
        WorkbenchCommand(
            "workbench.view.scm",
            R.string.show_source_control,
            Shortcut("G", KeyEvent.KEYCODE_G, ctrl = true, shift = true),
            isEnabled = hasProject,
        ) { workbench.showSideBar(SideView.SourceControl) },
        WorkbenchCommand(
            "workbench.view.extensions",
            R.string.show_extensions,
            Shortcut("X", KeyEvent.KEYCODE_X, ctrl = true, shift = true),
            isEnabled = hasProject,
        ) { workbench.showSideBar(SideView.Extensions) },
        WorkbenchCommand("workbench.extensions.action.installVSIX", R.string.install_vsix) {
            workbench.transfers.system?.pickExtension()
        },
        git("git.commit", R.string.commit) { commit() },
        git("git.commitAmend", R.string.commit_amend) { commit(amend = true) },
        git("git.stageAll", R.string.stage_all) { stage(changes.filter { it.group == ChangeGroup.Changes }) },
        git("git.unstageAll", R.string.unstage_all) { unstage(changes.filter { it.group == ChangeGroup.Staged }) },
        git("git.sync", R.string.sync) { sync() },
        git("git.pull", R.string.pull) { pull() },
        git("git.push", R.string.push) { push() },
        git("git.fetch", R.string.fetch) { fetch() },
        git("git.checkout", R.string.switch_branch) { pickBranch() },
        WorkbenchCommand(
            "git.openChange",
            R.string.open_changes,
            isEnabled = { hasText() && workbench.project?.git?.repository != null },
        ) { workbench.reviewShown() },
        WorkbenchCommand(
            "git.init",
            R.string.initialize_repository,
            isEnabled = { workbench.project?.git?.let { it.isKnown && it.repository == null } == true },
        ) { workbench.project?.git?.initialize() },
        WorkbenchCommand("workbench.trust.manage", R.string.manage_trust, isEnabled = hasProject) {
            workbench.isTrustOpen = true
        },
        WorkbenchCommand(
            "undo",
            R.string.undo,
            Shortcut("Z", KeyEvent.KEYCODE_Z, ctrl = true, inEditor = true),
            { workbench.document?.canUndo == true },
        ) { workbench.runMenuItem(android.R.id.undo) },
        WorkbenchCommand(
            "redo",
            R.string.redo,
            Shortcut("Z", KeyEvent.KEYCODE_Z, ctrl = true, shift = true, inEditor = true),
            { workbench.document?.canRedo == true },
        ) { workbench.runMenuItem(android.R.id.redo) },
        WorkbenchCommand(
            "editor.action.selectAll",
            R.string.select_all,
            Shortcut("A", KeyEvent.KEYCODE_A, ctrl = true, inEditor = true),
            hasText,
        ) { workbench.runMenuItem(android.R.id.selectAll) },
        WorkbenchCommand(
            "editor.action.toggleWordWrap",
            R.string.toggle_word_wrap,
            Shortcut("Z", KeyEvent.KEYCODE_Z, alt = true),
        ) { workbench.toggleWrap() },
        WorkbenchCommand(
            "actions.find",
            R.string.find,
            Shortcut("F", KeyEvent.KEYCODE_F, ctrl = true),
            hasText,
        ) { workbench.openFind(isReplacing = false) },
        WorkbenchCommand(
            "editor.action.startFindReplaceAction",
            R.string.replace_in_file,
            Shortcut("H", KeyEvent.KEYCODE_H, ctrl = true),
            hasText,
        ) { workbench.openFind(isReplacing = true) },
        WorkbenchCommand(
            "markdown.showPreview",
            R.string.toggle_preview,
            Shortcut("V", KeyEvent.KEYCODE_V, ctrl = true, shift = true),
            isEnabled = { workbench.canPreview },
        ) { workbench.togglePreview() },
        WorkbenchCommand(
            "simpleBrowser.show",
            R.string.show_website,
            isEnabled = { workbench.canShowWeb },
        ) { workbench.openWeb() },
        WorkbenchCommand(
            "editor.action.nextMatchFindAction",
            R.string.find_next,
            Shortcut("F3", KeyEvent.KEYCODE_F3),
            hasText,
        ) { workbench.find.next() },
        WorkbenchCommand(
            "editor.action.previousMatchFindAction",
            R.string.find_previous,
            Shortcut("F3", KeyEvent.KEYCODE_F3, shift = true),
            hasText,
        ) { workbench.find.previous() },
        editor(
            "editor.action.commentLine",
            R.string.toggle_comment,
            Command.ToggleComment,
            Shortcut("/", KeyEvent.KEYCODE_SLASH, ctrl = true),
        ),
        editor(
            "editor.action.moveLinesUpAction",
            R.string.move_line_up,
            Command.MoveLinesUp,
            Shortcut("↑", KeyEvent.KEYCODE_DPAD_UP, alt = true),
        ),
        editor(
            "editor.action.moveLinesDownAction",
            R.string.move_line_down,
            Command.MoveLinesDown,
            Shortcut("↓", KeyEvent.KEYCODE_DPAD_DOWN, alt = true),
        ),
        editor(
            "editor.action.copyLinesUpAction",
            R.string.copy_line_up,
            Command.CopyLinesUp,
            Shortcut("↑", KeyEvent.KEYCODE_DPAD_UP, shift = true, alt = true),
        ),
        editor(
            "editor.action.copyLinesDownAction",
            R.string.copy_line_down,
            Command.CopyLinesDown,
            Shortcut("↓", KeyEvent.KEYCODE_DPAD_DOWN, shift = true, alt = true),
        ),
        editor(
            "editor.action.deleteLines",
            R.string.delete_line,
            Command.DeleteLines,
            Shortcut("K", KeyEvent.KEYCODE_K, ctrl = true, shift = true),
        ),
        editor(
            "editor.action.insertLineAfter",
            R.string.insert_line_below,
            Command.InsertLineBelow,
            Shortcut("Enter", KeyEvent.KEYCODE_ENTER, ctrl = true),
        ),
        editor(
            "editor.action.insertLineBefore",
            R.string.insert_line_above,
            Command.InsertLineAbove,
            Shortcut("Enter", KeyEvent.KEYCODE_ENTER, ctrl = true, shift = true),
        ),
        editor(
            "editor.action.indentLines",
            R.string.indent_line,
            Command.Indent,
            Shortcut("]", KeyEvent.KEYCODE_RIGHT_BRACKET, ctrl = true),
        ),
        editor(
            "editor.action.outdentLines",
            R.string.outdent_line,
            Command.Outdent,
            Shortcut("[", KeyEvent.KEYCODE_LEFT_BRACKET, ctrl = true),
        ),
        editor(
            "editor.action.addSelectionToNextFindMatch",
            R.string.add_next_occurrence,
            Command.AddNextOccurrence,
            Shortcut("D", KeyEvent.KEYCODE_D, ctrl = true),
        ),
        editor(
            "editor.action.selectHighlights",
            R.string.select_occurrences,
            Command.SelectOccurrences,
            Shortcut("L", KeyEvent.KEYCODE_L, ctrl = true, shift = true),
        ),
        editor(
            "editor.action.insertCursorAbove",
            R.string.add_cursor_above,
            Command.AddCursorAbove,
            Shortcut("↑", KeyEvent.KEYCODE_DPAD_UP, ctrl = true, alt = true),
        ),
        editor(
            "editor.action.insertCursorBelow",
            R.string.add_cursor_below,
            Command.AddCursorBelow,
            Shortcut("↓", KeyEvent.KEYCODE_DPAD_DOWN, ctrl = true, alt = true),
        ),
        editor(
            "editor.action.jumpToBracket",
            R.string.go_to_bracket,
            Command.GoToBracket,
            Shortcut("\\", KeyEvent.KEYCODE_BACKSLASH, ctrl = true, shift = true),
        ),
        editor(
            "editor.fold",
            R.string.fold,
            Command.Fold,
            Shortcut("[", KeyEvent.KEYCODE_LEFT_BRACKET, ctrl = true, shift = true),
        ),
        editor(
            "editor.unfold",
            R.string.unfold,
            Command.Unfold,
            Shortcut("]", KeyEvent.KEYCODE_RIGHT_BRACKET, ctrl = true, shift = true),
        ),
        editor("editor.foldAll", R.string.fold_all, Command.FoldAll),
        editor("editor.unfoldAll", R.string.unfold_all, Command.UnfoldAll),
        WorkbenchCommand("explorer.newFile", R.string.new_file, isEnabled = hasProject, run = explorer {
            startNew(NameKind.NewFile, targetFolder())
        }),
        WorkbenchCommand("explorer.newFolder", R.string.new_folder, isEnabled = hasProject, run = explorer {
            startNew(NameKind.NewFolder, targetFolder())
        }),
        WorkbenchCommand("explorer.upload", R.string.import_files, isEnabled = hasProject, run = explorer {
            workbench.transfers.importFiles(targetFolder())
        }),
        WorkbenchCommand("lace.importFolder", R.string.import_folder, isEnabled = hasProject, run = explorer {
            workbench.transfers.importFolder(targetFolder())
        }),
        WorkbenchCommand("lace.exportProject", R.string.export_project, isEnabled = hasProject, run = explorer {
            workbench.transfers.export(listOf(root))
        }),
        WorkbenchCommand("lace.shareFile", R.string.share_file, isEnabled = hasText) {
            workbench.activeFile?.let { workbench.transfers.share(listOf(it.path)) }
        },
        WorkbenchCommand(
            "workbench.files.action.refreshFilesExplorer",
            R.string.refresh_explorer,
            isEnabled = hasProject,
            run = explorer { refresh() },
        ),
        WorkbenchCommand(
            "workbench.files.action.collapseExplorerFolders",
            R.string.collapse_folders,
            isEnabled = hasProject,
            run = explorer { collapseAll() },
        ),
        WorkbenchCommand(
            "copyFilePath",
            R.string.copy_path,
            Shortcut("C", KeyEvent.KEYCODE_C, shift = true, alt = true),
            hasFile,
        ) { workbench.activeFile?.let { workbench.copyPath(it.path) } },
        WorkbenchCommand("copyRelativeFilePath", R.string.copy_relative_path, isEnabled = hasFile) {
            workbench.activeFile?.let { workbench.copyRelativePath(it.path) }
        },
        selected("renameFile", R.string.rename) { startRename(it.path, it.isFolder) },
        selected("lace.selectItems", R.string.select) { startMarking(it.path) },
        chosen("lace.moveTo", R.string.move_to) { workbench.moveTo(it) },
        chosen("lace.share", R.string.share) { workbench.transfers.share(it) },
        chosen("explorer.download", R.string.export) { workbench.transfers.export(it) },
        chosen("deleteFile", R.string.delete) { delete(it) },
        chosen("filesExplorer.cut", R.string.cut) { cut(it) },
        chosen("filesExplorer.copy", R.string.copy) { copy(it) },
        WorkbenchCommand(
            "filesExplorer.paste",
            R.string.paste,
            isEnabled = { workbench.project?.explorer?.clip != null },
            isInPalette = false,
            run = explorer { paste(targetFolder()) },
        ),
        selected("lace.duplicateFile", R.string.duplicate) { duplicate(it.path) },
        selected("lace.copySelectedPath", R.string.copy_path) { workbench.copyPath(it.path) },
        selected("lace.copySelectedRelativePath", R.string.copy_relative_path) { workbench.copyRelativePath(it.path) },
        WorkbenchCommand(
            "workbench.action.togglePanel",
            R.string.toggle_panel,
            Shortcut("J", KeyEvent.KEYCODE_J, ctrl = true),
            hasProject,
            worksInTerminal = true,
        ) { workbench.togglePanel() },
        WorkbenchCommand(
            "workbench.action.terminal.toggleTerminal",
            R.string.toggle_terminal,
            Shortcut("`", KeyEvent.KEYCODE_GRAVE, ctrl = true),
            hasProject,
            worksInTerminal = true,
        ) { workbench.toggleTerminal() },
        WorkbenchCommand(
            "workbench.action.terminal.new",
            R.string.new_terminal,
            Shortcut("`", KeyEvent.KEYCODE_GRAVE, ctrl = true, shift = true),
            hasProject,
            worksInTerminal = true,
        ) { workbench.project?.terminals?.openNew() },
        WorkbenchCommand("workbench.action.tasks.runTask", R.string.run_task, isEnabled = hasProject) {
            workbench.project?.tasks?.open()
        },
        WorkbenchCommand("workbench.action.tasks.reRunTask", R.string.run_last_task, isEnabled = hasProject) {
            workbench.project?.tasks?.runLast()
        },
        WorkbenchCommand(
            "workbench.action.tasks.build",
            R.string.run_build_task,
            Shortcut("B", KeyEvent.KEYCODE_B, ctrl = true, shift = true),
            isEnabled = hasProject,
        ) { workbench.project?.tasks?.runBuild() },
        WorkbenchCommand(
            "lace.agentPanel",
            R.string.toggle_agent_panel,
            Shortcut("I", KeyEvent.KEYCODE_I, ctrl = true, alt = true),
            isEnabled = hasProject,
            worksInTerminal = true,
        ) { workbench.toggleAgents() },
        WorkbenchCommand("lace.askAgent", R.string.ask_agent_about, isEnabled = hasFile) { workbench.askAgent() },
        WorkbenchCommand("lace.openAgent", R.string.open_agent, isEnabled = hasProject) { workbench.openAgent() },
        WorkbenchCommand("lace.chooseAgent", R.string.choose_agent) { workbench.isAgentOpen = true },
        WorkbenchCommand("lace.apiKeys", R.string.api_keys) { workbench.isKeysOpen = true },
        WorkbenchCommand("lace.skills", R.string.agent_skills) { workbench.openSkills() },
        WorkbenchCommand(
            "editor.action.triggerSuggest",
            R.string.trigger_suggest,
            Shortcut("Space", KeyEvent.KEYCODE_SPACE, ctrl = true),
            isEnabled = hasText,
        ) { workbench.suggestions.trigger() },
        WorkbenchCommand(
            "editor.action.revealDefinition",
            R.string.go_to_definition,
            Shortcut("F12", KeyEvent.KEYCODE_F12),
            isEnabled = hasText,
        ) { workbench.tools.goToDefinition() },
        WorkbenchCommand(
            "editor.action.goToReferences",
            R.string.go_to_references,
            Shortcut("F12", KeyEvent.KEYCODE_F12, shift = true),
            isEnabled = hasText,
        ) { workbench.tools.goToReferences() },
        WorkbenchCommand("editor.action.showHover", R.string.show_info, isEnabled = hasText) { workbench.tools.showInfo() },
        WorkbenchCommand(
            "editor.action.rename",
            R.string.rename_symbol,
            Shortcut("F2", KeyEvent.KEYCODE_F2),
            isEnabled = hasText,
        ) { workbench.tools.startRename() },
        WorkbenchCommand(
            "editor.action.formatDocument",
            R.string.format_document,
            Shortcut("F", KeyEvent.KEYCODE_F, shift = true, alt = true),
            isEnabled = hasText,
        ) { workbench.tools.format() },
        WorkbenchCommand(
            "editor.action.formatDocument.multiple",
            R.string.format_document_with,
            isEnabled = hasText,
        ) { workbench.tools.chooseFormatter() },
        WorkbenchCommand(
            "editor.action.quickFix",
            R.string.quick_fix,
            Shortcut(".", KeyEvent.KEYCODE_PERIOD, ctrl = true),
            isEnabled = hasText,
        ) { workbench.tools.showFixes() },
        WorkbenchCommand(
            "workbench.actions.view.problems",
            R.string.problems,
            Shortcut("M", KeyEvent.KEYCODE_M, ctrl = true, shift = true),
            isEnabled = hasProject,
        ) { workbench.tools.isProblemsOpen = true },
        WorkbenchCommand("editor.action.insertSnippet", R.string.insert_snippet, isEnabled = hasText) {
            workbench.isSnippetsOpen = true
        },
        WorkbenchCommand(
            "workbench.action.openSettings",
            R.string.settings,
            Shortcut(",", KeyEvent.KEYCODE_COMMA, ctrl = true),
        ) { workbench.openPage(Page.Settings) },
        WorkbenchCommand("workbench.action.openSettingsJson", R.string.open_settings_file) {
            workbench.openPage(Page.SettingsFile)
        },
        WorkbenchCommand("workbench.action.openGlobalKeybindings", R.string.keyboard_shortcuts) {
            workbench.openPage(Page.Shortcuts)
        },
        WorkbenchCommand(
            "lace.extensionActions",
            R.string.extension_actions,
            isEnabled = { workbench.project?.extensionHost != null && workbench.activeFile != null },
        ) { workbench.openExtensionMenu(isInExplorer = false) },
        WorkbenchCommand(
            "lace.extensionActionsForFile",
            R.string.extension_actions,
            isEnabled = { workbench.project?.extensionHost != null },
            isInPalette = false,
        ) { workbench.openExtensionMenu(isInExplorer = true) },
        WorkbenchCommand("lace.newExtension", R.string.new_extension, isEnabled = { workbench.isConnected }) {
            workbench.newExtension()
        },
        WorkbenchCommand(
            "workbench.action.restartExtensionHost",
            R.string.restart_extensions,
            isEnabled = { workbench.project?.servers?.guestServer != null },
        ) { workbench.project?.servers?.let { servers -> servers.guestServer?.let { servers.restart(it) } } },
        WorkbenchCommand("lace.linkExtension", R.string.link_extension, isEnabled = { workbench.isConnected }) {
            workbench.linkExtension()
        },
        WorkbenchCommand("lace.cloneExtension", R.string.clone_extension, isEnabled = { workbench.isConnected }) {
            workbench.isExtensionCloneOpen = true
        },
        WorkbenchCommand("workbench.action.selectTheme", R.string.color_theme) { workbench.themes.isOpen = true },
        WorkbenchCommand("workbench.action.selectIconTheme", R.string.file_icon_theme) {
            workbench.iconThemes.isOpen = true
        },
        WorkbenchCommand("lace.keyRow", R.string.key_row) { workbench.isKeyRowOpen = true },
        WorkbenchCommand("lace.showConnection", R.string.connection_and_log) { workbench.page = Page.Connection },
        WorkbenchCommand("lace.testEditor", R.string.test_editor) { workbench.page = Page.EditorTest },
        WorkbenchCommand("lace.about", R.string.about) { workbench.isAboutOpen = true },
    )
}
